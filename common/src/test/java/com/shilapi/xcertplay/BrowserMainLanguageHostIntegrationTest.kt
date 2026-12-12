package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Exercise the product host's actual pause/save and recreation path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, shadows = [HostConnectionSettingsRefreshTest.Bootstrap::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserMainLanguageHostIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<CarPlayHostActivity>? = null
    private val originalFlags = app.applicationInfo.flags
    private val host: CarPlayHostActivity get() = requireNotNull(controller).get()
    private fun pageOrNull(): BrowserMainSettingsMenu? = ReflectionHelpers.getField(host, "browserMainPage")
    private fun page(): BrowserMainSettingsMenu = requireNotNull(pageOrNull())

    @Before fun setup() {
        grantBrowserSettingsReceiverPermission()
        // Suppress background update scheduling on every recreated host.
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        AppLocale.save(app, AppLocale.SYSTEM)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveExistingWifiCredentials(app, "Fixture LAN", "fixture-password")
        BrowserExistingWifiSettings.saveSecurity(app, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveManualHotspotSsid(app, "Fixture local")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "local-fixture-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
    }
    @After fun cleanup() {
        try {
            controller?.let { c -> compose.runOnUiThread {
                if (!c.get().isDestroyed) {
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
                }
            } }
        } finally {
            try {
                AppLocale.save(app, AppLocale.SYSTEM)
            } finally {
                try { CarPlayBackgroundSession.clear() } finally { app.applicationInfo.flags = originalFlags }
            }
        }
    }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun start() {
        controller = Robolectric.buildActivity(CarPlayHostActivity::class.java,
            Intent().putExtra(CarPlaySettingsNavigation.MAIN, true))
        host.scheduleOpenUpdateCheck = {}
        requireNotNull(controller).setup().visible()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { host.window.decorView.hasWindowFocus() && count("network-ssid") == 1 && count("browser_language_action") == 1 }
    }
    private data class Credentials(val lanName: String, val lanPassword: String, val lanSecurity: ManualHotspotSecurity,
        val localName: String, val localPassword: String, val localSecurity: ManualHotspotSecurity)
    private fun credentials() = Credentials(AirPlayPersistence.loadExistingWifiSsid(app),
        AirPlayPersistence.loadExistingWifiPassphrase(app), BrowserExistingWifiSettings.loadSecurity(app),
        AirPlayPersistence.loadManualHotspotSsid(app), AirPlayPersistence.loadManualHotspotPassphrase(app),
        AirPlayPersistence.loadManualHotspotSecurity(app))
    private fun openLanguageDialog() {
        compose.onNodeWithTag("browser_language_action").performClick()
        await { count("browser-language-dialog") == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await {
            val nodes = compose.onAllNodes(hasTestTag("browser-language-apply")).fetchSemanticsNodes()
            decor.hasWindowFocus() && nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
    }
    private fun verifyLanguageRecreation(valid: Boolean) {
        start()
        val previous = host
        val before = credentials()
        val input = if (valid) "Changed test network" else ""
        compose.onNodeWithTag("network-ssid").performTextReplacement(input)
        await { page().draft.externalSsid == input && (page().draft.validationError() == null) == valid }
        val beforeDraft = page().draft.copy()
        // Language UI itself does not prematurely flush the pending edit.
        assertTrue("Both credential sets must remain unchanged before language confirmation", before == credentials())
        openLanguageDialog()
        val option = compose.onNodeWithTag("browser-language-option:${AppLocale.JAPANESE}")
        option.performScrollTo().performClick()
        await { option.fetchSemanticsNode().config[SemanticsProperties.Selected] }
        assertTrue("Opening the picker must not save either credential set", before == credentials())
        compose.onNodeWithTag("browser-language-apply").performClick()
        await { AppLocale.preference(app) == AppLocale.JAPANESE && previous.isDestroyed && host !== previous }
        val after = credentials()
        if (valid) {
            assertTrue("The host's onPause must save only the valid pending edit",
                after.lanName == input && after.lanPassword == before.lanPassword && after.lanSecurity == before.lanSecurity &&
                    after.localName == before.localName && after.localPassword == before.localPassword && after.localSecurity == before.localSecurity)
        } else {
            assertTrue("The host must not persist invalid pending edits", before == after)
        }
        // The product Activity restores the retained draft itself from saved state.
        await { host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) }
        await { pageOrNull()?.draft?.externalSsid == input }
        assertTrue("The complete draft must be retained by the product host", page().draft == beforeDraft)
        assertTrue("Retained draft validity must be unchanged", (page().draft.validationError() == null) == valid)
    }
    @Test fun validDraftIsSavedByProductHostOnLanguageRecreation() = verifyLanguageRecreation(true)
    @Test fun invalidDraftIsRetainedButNotSavedByProductHostOnLanguageRecreation() = verifyLanguageRecreation(false)
}
