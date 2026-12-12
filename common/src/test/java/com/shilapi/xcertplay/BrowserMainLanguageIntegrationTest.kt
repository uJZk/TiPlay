package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.content.res.Configuration
import android.view.View
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Main page owns the language picker; activity/system locale behavior remains AppLocale's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserMainLanguageIntegrationTest {
    class LanguageTestActivity : ComponentActivity() {
        var recreationRequests = 0
        override fun recreate() { recreationRequests++; super.recreate() }
    }
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<LanguageTestActivity>? = null
    private val activity: LanguageTestActivity get() = requireNotNull(controller).get()
    private lateinit var page: BrowserMainSettingsMenu
    private val scheduler = BrowserEditTestScheduler()
    private var changes = 0

    @Before fun setup() {
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        AppLocale.save(app, AppLocale.SYSTEM)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveExistingWifiCredentials(app, "Fixture network", "fixture-password")
        BrowserExistingWifiSettings.saveSecurity(app, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveManualHotspotSsid(app, "Fixture local")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "local-fixture-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            if (::page.isInitialized) page.dispose()
            controller?.let { c ->
                if (!c.get().isDestroyed) {
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
                }
            }
        }
        AppLocale.save(app, AppLocale.SYSTEM)
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); condition()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun open(setupOnly: Boolean = false,
        confirmFactory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null) {
        controller = Robolectric.buildActivity(LanguageTestActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        val factory = confirmFactory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            setupOnly = setupOnly, settingsChanged = { changes++ }, editScheduler = scheduler,
            languageConfirmProcessorFactory = factory)
        compose.runOnUiThread {
            activity.setContentView(page.view)
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
        if (!setupOnly) await { count("browser_language_action") == 1 }
    }
    private fun dialog() {
        compose.onNodeWithTag("browser_language_action").performClick()
        await { count("browser-language-dialog") == 1 }
        val window = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window)
        val decor = window.decorView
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
    private fun option(code: String) {
        val tag = "browser-language-option:$code"
        await { count(tag) == 1 }
        compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().performClick()
        await { compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Selected] }
    }
    private fun cancel() {
        compose.onNodeWithTag("browser-language-cancel").performClick()
        await { count("browser-language-dialog") == 0 }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
    }

    private class HoldFirstConfirmation {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await(); handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }
    @Test fun delayedConfirmationCannotCrossCancelAndReopen() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            cancel()
            dialog(); option(AppLocale.ARABIC)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { AppLocale.preference(app) == AppLocale.ARABIC }
            gate.release.complete(Unit)
            await { gate.processed.get() >= 2 }
            assertEquals(AppLocale.ARABIC, AppLocale.preference(app))
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun delayedConfirmationCannotCrossPageHideAndShow() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE }
            await { count("browser-language-dialog") == 0 }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            dialog(); option(AppLocale.ARABIC)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { AppLocale.preference(app) == AppLocale.ARABIC }
        } finally { gate.release.complete(Unit) }
    }
    private fun externalLocaleChangeClosesStaleDialog(onSelect: Boolean) {
        open(); dialog(); option(AppLocale.JAPANESE)
        // External change is observed at the user's next real dialog action;
        // no Activity lifecycle or window transition is simulated here.
        AppLocale.save(app, AppLocale.ARABIC)
        if (onSelect) {
            val tag = "browser-language-option:${AppLocale.SPANISH}"
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        } else {
            compose.onNodeWithTag("browser-language-apply").performClick()
        }
        await { count("browser-language-dialog") == 0 }
        assertEquals(AppLocale.ARABIC, AppLocale.preference(app))
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        dialog()
        val selected = "browser-language-option:${AppLocale.ARABIC}"
        await { count(selected) == 1 }
        assertTrue(compose.onNodeWithTag(selected).fetchSemanticsNode().config[SemanticsProperties.Selected])
        cancel()
    }
    @Test fun staleDialogClosesWhenUserSelectsAfterExternalLocaleChange() = externalLocaleChangeClosesStaleDialog(true)
    @Test fun staleDialogClosesWhenUserConfirmsAfterExternalLocaleChange() = externalLocaleChangeClosesStaleDialog(false)
    @Test fun externalLocaleChangeWhileConfirmationIsPendingIsNotOverwritten() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            AppLocale.save(app, AppLocale.ARABIC)
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.ARABIC, AppLocale.preference(app))
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun destroyedPageRejectsDelayedConfirmation() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { page.dispose() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun destroyedActivityRejectsDelayedConfirmation() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().stop().destroy() }
            assertTrue(activity.isDestroyed)
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun configurationRecreationRejectsOldConfirmationAndNewPageWorks() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            val previous = activity
            val changed = Configuration(previous.resources.configuration).apply { fontScale = 1.25f }
            compose.runOnUiThread { requireNotNull(controller).configurationChange(changed) }
            await { previous.isDestroyed && activity !== previous }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            compose.runOnUiThread {
                page.dispose()
                page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
                    settingsChanged = { changes++ }, editScheduler = scheduler, languageConfirmProcessorFactory = gate::create)
                activity.setContentView(page.view)
                requireNotNull(controller).visible()
            }
            // A recreated controller has a fresh decor; attach its real window
            // before delivering focus through Robolectric's ViewRootImpl path.
            await { activity.window.decorView.isAttachedToWindow }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() && count("browser_language_action") == 1 }
            dialog(); option(AppLocale.ARABIC)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { AppLocale.preference(app) == AppLocale.ARABIC }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun systemBackDismissesWithoutSaving() {
        open(); dialog(); option(AppLocale.JAPANESE)
        val window = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window)
        compose.runOnUiThread {
            window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        }
        await { count("browser-language-dialog") == 0 }
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
    }
    @Test fun dialogWindowLossRejectsOldConfirmation() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
            compose.runOnUiThread {
                val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(false)
            }
            await { count("browser-language-dialog") == 0 }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            dialog(); option(AppLocale.ARABIC)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { AppLocale.preference(app) == AppLocale.ARABIC }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun pausedActivityRejectsOldConfirmation() {
        val gate = HoldFirstConfirmation()
        open(confirmFactory = gate::create)
        try {
            dialog(); option(AppLocale.JAPANESE)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause() }
            // Paused hosts may expose no Compose roots; inspect the real
            // dialog window instead of querying a nonexistent semantics tree.
            await { ShadowDialog.getShownDialogs().none { it.isShowing } }
            compose.runOnUiThread {
                requireNotNull(controller).resume()
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() && count("browser_language_action") == 1 }
            assertEquals(0, count("browser-language-dialog"))
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
            dialog(); option(AppLocale.ARABIC)
            compose.onNodeWithTag("browser-language-apply").performClick()
            await { AppLocale.preference(app) == AppLocale.ARABIC }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun allNineChoicesAreSelectableAndCancelDoesNotSave() {
        open()
        dialog()
        assertEquals(9, AppLocale.ALL.size)
        for (language in AppLocale.ALL) {
            option(language)
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(activity))
        }
        cancel()
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(activity))
        assertEquals(0, changes)
    }
    @Test fun applySavesSelectedLanguageOnAndroid12() {
        open(); dialog(); option(AppLocale.JAPANESE)
        val previous = activity
        compose.onNodeWithTag("browser-language-apply").performClick()
        await { AppLocale.preference(app) == AppLocale.JAPANESE && previous.recreationRequests == 1 &&
            previous.isDestroyed && activity !== previous }
        assertEquals(0, changes)
    }
    @Test @Config(sdk = [33]) fun applyUsesPlatformApplicationLocaleOnAndroid13() {
        open(); dialog(); option(AppLocale.ARABIC)
        compose.onNodeWithTag("browser-language-apply").performClick()
        await { AppLocale.preference(app) == AppLocale.ARABIC }
        assertEquals("ar", app.getSystemService(android.app.LocaleManager::class.java).applicationLocales[0].language)
        assertEquals("Android 13 delegates relaunch to LocaleManager", 0, activity.recreationRequests)
        assertEquals(0, changes)
    }
    @Test @Config(sdk = [33])
    fun unsupportedPlatformLocaleDefaultsToSystemButCancelPreservesExternalChoice() {
        val manager = app.getSystemService(android.app.LocaleManager::class.java)
        manager.applicationLocales = android.os.LocaleList.forLanguageTags("fr")
        assertEquals("fr", AppLocale.preference(app))
        open(); dialog()
        val system = "browser-language-option:${AppLocale.SYSTEM}"
        await { count(system) == 1 }
        assertTrue(compose.onNodeWithTag(system).fetchSemanticsNode().config[SemanticsProperties.Selected])
        cancel()
        assertEquals("fr", AppLocale.preference(app))
        assertEquals("fr", manager.applicationLocales[0].language)
        assertEquals(0, activity.recreationRequests)
        dialog()
        await { count(system) == 1 }
        assertTrue(compose.onNodeWithTag(system).fetchSemanticsNode().config[SemanticsProperties.Selected])
        // No radio selection: Apply commits the picker's displayed system default.
        compose.onNodeWithTag("browser-language-apply").performClick()
        await { manager.applicationLocales.isEmpty }
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
        assertEquals(0, activity.recreationRequests)
        assertEquals(0, changes)
    }
    @Test fun sameLanguageConfirmationAndCancelDoNotCommitNetworkDraft() {
        open()
        val before = listOf(AirPlayPersistence.loadExistingWifiSsid(app), AirPlayPersistence.loadExistingWifiPassphrase(app),
            AirPlayPersistence.loadManualHotspotSsid(app), AirPlayPersistence.loadManualHotspotPassphrase(app))
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("temporary draft")
        await { page.draft.externalSsid == "temporary draft" && page.draft.validationError() == null }
        dialog(); option(AppLocale.SYSTEM)
        compose.onNodeWithTag("browser-language-apply").performClick()
        await { count("browser-language-dialog") == 0 }
        assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
        assertEquals(0, activity.recreationRequests)
        assertEquals(0, changes)
        assertTrue(page.draft.externalSsid == "temporary draft")
        assertTrue("Language selection must not save either network credential set", before == listOf(
            AirPlayPersistence.loadExistingWifiSsid(app), AirPlayPersistence.loadExistingWifiPassphrase(app),
            AirPlayPersistence.loadManualHotspotSsid(app), AirPlayPersistence.loadManualHotspotPassphrase(app)))
        // A valid pending edit still saves on its pre-existing debounce schedule.
        compose.runOnUiThread { scheduler.advance(401) }
        assertEquals(1, changes)
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun rtlNarrowLargeFontCanReachEveryLanguageAndBothActions() {
        val original = Configuration(app.resources.configuration)
        val metrics = app.resources.displayMetrics
        val originalScaledDensity = metrics.scaledDensity
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(original).apply { fontScale = 1.5f }, metrics)
        metrics.scaledDensity = metrics.density * 1.5f
        try {
            open()
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            assertEquals(1.5f, activity.resources.configuration.fontScale, 0.001f)
            dialog()
            val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
            await { decor.width > 0 && decor.height > 0 }
            assertTrue("Fixture must use a narrow viewport", decor.width / metrics.density <= 330f)
            assertTrue("Fixture must use a short viewport", decor.height / metrics.density <= 490f)
            for (language in AppLocale.ALL) {
                val item = compose.onNodeWithTag("browser-language-option:$language")
                item.performScrollTo().assertIsDisplayed().assertIsEnabled()
                item.performClick()
                await { item.fetchSemanticsNode().config[SemanticsProperties.Selected] }
            }
            val root = compose.onNodeWithTag("browser-language-dialog").fetchSemanticsNode().boundsInWindow
            for (tag in listOf("browser-language-apply", "browser-language-cancel")) {
                val node = compose.onNodeWithTag(tag)
                node.assertIsDisplayed().assertIsEnabled()
                val bounds = node.fetchSemanticsNode().boundsInWindow
                assertTrue("Dialog action must fit in the window", bounds.width > 0f && bounds.height > 0f &&
                    bounds.left >= root.left && bounds.right <= root.right && bounds.top >= root.top && bounds.bottom <= root.bottom)
            }
            cancel()
            assertEquals(AppLocale.SYSTEM, AppLocale.preference(app))
        } finally {
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(original, metrics)
            metrics.scaledDensity = originalScaledDensity
        }
    }
    @Test fun setupOnlyOmitsLanguageAction() {
        open(setupOnly = true)
        assertEquals(0, count("browser_language_action"))
    }
}
