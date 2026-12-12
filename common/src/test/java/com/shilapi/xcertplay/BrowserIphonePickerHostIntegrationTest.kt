package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.ApplicationInfo
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [HostConnectionSettingsRefreshTest.Bootstrap::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserIphonePickerHostIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun resumedProductHostSelectsSyntheticPairedDevice() {
        val app = RuntimeEnvironment.getApplication()
        val originalFlags = app.applicationInfo.flags
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        val host = controller.get()
        val adapter = host.getSystemService(BluetoothManager::class.java).adapter
        val oldEnabled = adapter.isEnabled
        val oldDevices = adapter.bondedDevices.toSet()
        val syntheticAddress = "02:00:00:00:00:71"
        val phone = adapter.getRemoteDevice(syntheticAddress)
        try {
            grantBrowserSettingsReceiverPermission()
            app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
            AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
            BrowserCarPlaySettings.setDisabled(app, false)
            BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
            AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
            AirPlayPersistence.saveManualHotspotSsid(app, "Synthetic hotspot")
            AirPlayPersistence.saveManualHotspotPassphrase(app, "synthetic-password")
            AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
            host.scheduleOpenUpdateCheck = {}
            shadowOf(phone).setName("Synthetic phone")
            shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
            shadowOf(adapter).setEnabled(true)
            shadowOf(adapter).setBondedDevices(setOf(phone))
            controller.setup().visible()
            compose.runOnUiThread { controller.windowFocusChanged(true) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                host.window.decorView.hasWindowFocus() && compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("iphone_choose_action").performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size == 1
            }
            val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
            compose.runOnUiThread {
                controller.windowFocusChanged(false)
                val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
            val option = SemanticsMatcher("one ephemeral phone option") { node ->
                node.config.contains(SemanticsProperties.TestTag) && node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                decor.hasWindowFocus() && compose.onAllNodes(option).fetchSemanticsNodes().size == 1
            }
            compose.onNode(option).performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                DiPlayPreferences.phoneAddress(app) == syntheticAddress
            }
            assertFalse(adapter.isDiscovering)
        } finally {
            try {
                if (!host.isDestroyed) compose.runOnUiThread {
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) controller.pause()
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) controller.stop()
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) controller.destroy()
                }
            } finally {
                try {
                    shadowOf(adapter).setBondedDevices(oldDevices)
                    shadowOf(adapter).setEnabled(oldEnabled)
                } finally {
                    try { CarPlayBackgroundSession.clear() } finally { app.applicationInfo.flags = originalFlags }
                }
            }
        }
    }
}
