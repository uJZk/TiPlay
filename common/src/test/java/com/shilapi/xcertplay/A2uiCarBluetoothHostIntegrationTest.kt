package com.shilapi.xcertplay

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** The real resumed phone/browser host dispatches through the real A2UI Dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [HostConnectionSettingsRefreshTest.Bootstrap::class])
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiCarBluetoothHostIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun pairedCarSelectionFromResumedHostUsesHostSelection() {
        grantBrowserSettingsReceiverPermission()
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        val host = controller.get()
        host.scheduleOpenUpdateCheck = {}
        AirPlayPersistence.saveRunMode(host, CarPlayRunMode.PHONE_BROWSER)
        BrowserCarPlaySettings.setDisabled(host, false)
        BrowserCarPlayAudioSettings.saveDisabled(host, false)
        CarBluetoothPreference.save(host, null, null)
        val adapter = host.getSystemService(BluetoothManager::class.java).adapter
        val enabled = adapter.isEnabled
        val bonded = adapter.bondedDevices.toSet()
        val syntheticAddress = listOf("02", "00", "00", "00", "00", "73").joinToString(":")
        val car = adapter.getRemoteDevice(syntheticAddress)
        shadowOf(adapter).setEnabled(true)
        shadowOf(car).setName("Synthetic car")
        shadowOf(car).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(car))
        mockConstruction(CarBluetoothSelection::class.java).use { selections ->
            controller.setup().visible()
            try {
                compose.runOnUiThread { controller.windowFocusChanged(true) }
                val label = host.getString(R.string.settings_car_bluetooth_choose) + " · " +
                    host.getString(R.string.settings_car_bluetooth_none)
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    host.window.decorView.hasWindowFocus() &&
                        compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithText(label).performClick()
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size == 1
                }
                val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
                compose.runOnUiThread {
                    controller.windowFocusChanged(false)
                    val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                    Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
                }
                val option = SemanticsMatcher("one synthetic car choice") { node ->
                    node.config.contains(SemanticsProperties.TestTag) &&
                        node.config[SemanticsProperties.TestTag].startsWith("car-bluetooth-picker-option:")
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    decor.hasWindowFocus() && compose.onAllNodes(option).fetchSemanticsNodes().size == 1
                }
                assertNotNull(compose.onNode(option).fetchSemanticsNode())
                compose.onNode(option).performClick()
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    selections.constructed().size == 1
                }
                assertEquals(1, selections.constructed().size)
                verify(selections.constructed().single()).select(syntheticAddress)
                assertFalse(adapter.isDiscovering)
            } finally {
                compose.runOnUiThread { controller.pause().stop().destroy() }
                shadowOf(adapter).setBondedDevices(bonded)
                shadowOf(adapter).setEnabled(enabled)
            }
        }
    }
}
