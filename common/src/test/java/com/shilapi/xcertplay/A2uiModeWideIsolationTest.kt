package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.ViewGroup
import android.widget.TextView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Isolates wide-window idling from the complete page's layout acceptance test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w1000dp-h700dp")
class A2uiModeWideIsolationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private var page: BrowserMainSettingsMenu? = null
    private var mode: A2uiCarPlayModeView? = null

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Phone hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "password1")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        AirPlayReceiverService.publish("stopped")
    }

    @After fun cleanup() {
        // A failed idling probe must still release its Activity and collectors.
        compose.runOnUiThread {
            page?.dispose()
            mode?.dispose()
            activity.setContentView(TextView(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun standaloneModeRendersAtWideWidth() {
        val surface = A2uiCarPlayModeView(activity, read = { BrowserCarPlaySettings.Mode.WIRELESS }, choose = {})
        mode = surface
        activity.setContentView(surface.view)
        await { compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1 }
    }

    @Test fun completeMainPageRendersModeAndOtherRealControls() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        val boot = activity.getString(R.string.settings_browser_boot_connect)
        await {
            compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(boot)).fetchSemanticsNodes().size == 1
        }
    }

    @Test @Config(qualifiers = "en-w999dp-h700dp")
    fun completeMainPageImmediatelyBelowWideThreshold() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        val boot = activity.getString(R.string.settings_browser_boot_connect)
        await {
            compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(boot)).fetchSemanticsNodes().size == 1
        }
    }

    private fun remove(view: android.view.View) {
        (view.parent as ViewGroup).removeView(view)
    }

    @Test fun wideMainWithStatusAndBootButWithoutModeAndNetworkSurfaces() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        remove(ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode").view)
        remove(ReflectionHelpers.getField<A2uiNetworkSourceView>(settings, "networkSource").view)
        remove(ReflectionHelpers.getField<A2uiComposeNetworkFields>(settings, "localFieldsSurface").view)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        val boot = activity.getString(R.string.settings_browser_boot_connect)
        await {
            settings.status.view.isAttachedToWindow &&
                compose.onAllNodes(hasText(boot)).fetchSemanticsNodes().size == 1
        }
    }

    @Test fun wideMainWithNetworkFieldsButWithoutSourceSurface() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        remove(ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode").view)
        remove(settings.status.view)
        remove(ReflectionHelpers.getField<A2uiBooleanSettingView>(settings, "bootControl").view)
        remove(ReflectionHelpers.getField<A2uiNetworkSourceView>(settings, "networkSource").view)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        await { compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 }
    }

    @Test fun wideMainWithSourceButWithoutNetworkFieldsSurface() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        remove(ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode").view)
        remove(settings.status.view)
        remove(ReflectionHelpers.getField<A2uiBooleanSettingView>(settings, "bootControl").view)
        remove(ReflectionHelpers.getField<A2uiComposeNetworkFields>(settings, "localFieldsSurface").view)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        await {
            compose.onAllNodes(hasTestTag("network-source-LOCAL")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-source-LAN")).fetchSemanticsNodes().size == 1
        }
    }

    @Test fun wideMainWithNetworkSurfacesButWithoutModeStatusAndBoot() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        remove(ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode").view)
        remove(settings.status.view)
        remove(ReflectionHelpers.getField<A2uiBooleanSettingView>(settings, "bootControl").view)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        await {
            compose.onAllNodes(hasTestTag("network-source-LOCAL")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-source-LAN")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1
        }
    }

    @Test fun completeWidePageWithoutWeightedColumnBaselinePassRendersRealControls() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        val network = ReflectionHelpers.getField<LinearLayout>(settings, "network")
        val columns = network.parent as LinearLayout
        assertEquals(LinearLayout.HORIZONTAL, columns.orientation)
        assertFalse("Weighted Compose columns must not receive a baseline measurement", columns.isBaselineAligned)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        val boot = activity.getString(R.string.settings_browser_boot_connect)
        await {
            compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(boot)).fetchSemanticsNodes().size == 1
        }
        val width = activity.resources.displayMetrics.widthPixels
        val height = activity.resources.displayMetrics.heightPixels
        settings.view.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
        settings.view.layout(0, 0, width, height)
        val mode = ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode").view
        val bootView = ReflectionHelpers.getField<A2uiBooleanSettingView>(settings, "bootControl").view
        await { compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes().size == 1 }
        val phone = requireNotNull(settings.view.findViewWithTag<android.view.View>("iphone_action_host"))
        for (control in listOf(mode, bootView, phone)) {
            var y = 0
            var current: android.view.View = control
            while (current !== settings.view) {
                y += current.top
                current = current.parent as android.view.View
            }
            assertTrue("Core control is below the fold", y + control.height <= height)
        }
        val scroll = settings.view as android.widget.ScrollView
        for (tag in listOf("network-ssid", "network-password")) {
            val location = IntArray(2)
            scroll.getLocationInWindow(location)
            val before = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            assertTrue(before.height > 0)
            val delta = kotlin.math.ceil(before.bottom - (location[1] + scroll.height)).toInt().coerceAtLeast(0)
            compose.runOnUiThread { scroll.scrollBy(0, delta) }
            val after = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            assertTrue("Network input cannot be reached by scrolling", after.bottom <= location[1] + scroll.height)
            assertTrue("Network input is clipped above viewport", after.top >= location[1])
        }
    }

    @Test fun fullMainPageWithoutModeSurfaceRendersItsOtherRealControls() {
        val settings = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = settings
        val modeSurface = ReflectionHelpers.getField<A2uiCarPlayModeView>(settings, "connectionMode")
        // Remove before attachment so that this diagnostic excludes only this processor.
        (modeSurface.view.parent as ViewGroup).removeView(modeSurface.view)
        activity.setContentView(settings.view)
        ReflectionHelpers.getField<BrowserSettingsStatusWatch?>(settings, "statusWatch")?.close()
        val boot = activity.getString(R.string.settings_browser_boot_connect)
        await {
            compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(boot)).fetchSemanticsNodes().size == 1
        }
    }
}
