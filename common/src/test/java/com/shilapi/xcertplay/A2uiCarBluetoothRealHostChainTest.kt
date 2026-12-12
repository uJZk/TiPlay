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
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/**
 * Real A2UI -> host selection -> in-process preference readback -> session notification.
 * A test owner and fake platform request isolate the session; this does not prove disk
 * flush, survival of a process restart, or an actual Android Bluetooth connection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [HostConnectionSettingsRefreshTest.Bootstrap::class])
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiCarBluetoothRealHostChainTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun repeatedSelectionPersistsAndNotifiesAnActiveSessionTwice() {
        grantBrowserSettingsReceiverPermission()
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        val host = controller.get()
        host.scheduleOpenUpdateCheck = {}
        AirPlayPersistence.saveRunMode(host, CarPlayRunMode.PHONE_BROWSER)
        BrowserCarPlaySettings.setDisabled(host, false)
        BrowserCarPlayAudioSettings.saveDisabled(host, false)
        // Set the test's initial state without producing a selection notification.
        host.getSharedPreferences("tiplay_car_bluetooth", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        val adapter = host.getSystemService(BluetoothManager::class.java).adapter
        val enabled = adapter.isEnabled
        val bonded = adapter.bondedDevices.toSet()
        val address = listOf("02", "00", "00", "00", "00", "73").joinToString(":")
        val car = adapter.getRemoteDevice(address)
        shadowOf(adapter).setEnabled(true)
        shadowOf(car).setName("Synthetic car")
        shadowOf(car).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(car))

        val sessions = ReflectionHelpers.getField<CarBluetoothSessionController>(CarBluetoothConnection, "sessions")
        val originalRequest = ReflectionHelpers.getField<(String?, Boolean) -> CarBluetoothConnection.Attempt>(sessions, "request")
        val calls = Collections.synchronizedList(mutableListOf<Pair<String?, Boolean>>())
        val fakeRequest: (String?, Boolean) -> CarBluetoothConnection.Attempt = { device, connect ->
            calls.add(device to connect)
            if (device != null && connect) CarBluetoothConnection.Attempt.REQUESTED else CarBluetoothConnection.Attempt.NONE
        }
        val owner = Any()
        val stateFields = listOf("owner", "selected", "last", "acceptedConnect", "confirmationDeadline", "compensation")
        val permissionRecovery = ReflectionHelpers.getField<CarBluetoothPermissionRecovery>(CarBluetoothConnection, "permissionRecovery")
        var originalState: Map<String, Any?>? = null
        var originalApplication: android.content.Context? = null
        var originalPermissionReady = false
        var requestInstalled = false
        var setupCompleted = false
        try {
            controller.setup().visible()
            setupCompleted = true
            compose.runOnUiThread {
                controller.windowFocusChanged(true)
                synchronized(CarBluetoothConnection) {
                    originalState = stateFields.associateWith { ReflectionHelpers.getField<Any?>(sessions, it) }
                    originalApplication = ReflectionHelpers.getField(CarBluetoothConnection, "application")
                    originalPermissionReady = ReflectionHelpers.getField(permissionRecovery, "ready")
                    ReflectionHelpers.setField(sessions, "request", fakeRequest)
                    requestInstalled = true
                    CarBluetoothConnection.sessionActive(host, owner)
                }
            }
            val option = SemanticsMatcher("one synthetic car choice") { node ->
                node.config.contains(SemanticsProperties.TestTag) &&
                    node.config[SemanticsProperties.TestTag].startsWith("car-bluetooth-picker-option:")
            }
            fun connects(): Int = synchronized(calls) { calls.count { it.first == address && it.second } }
            fun waitFor(label: String) = compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                host.window.decorView.hasWindowFocus() && compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
            }
            fun choose(label: String, previousConnects: Int) {
                waitFor(label)
                val previousDialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
                compose.onNodeWithText(label).performClick()
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size == 1 &&
                        ShadowDialog.getShownDialogs().count { it.isShowing && it !in previousDialogs } == 1
                }
                val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previousDialogs }.window).decorView
                compose.runOnUiThread {
                    controller.windowFocusChanged(false)
                    val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                    Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    decor.hasWindowFocus() && compose.onAllNodes(option).fetchSemanticsNodes().size == 1
                }
                assertSame("The test's active session must still own notifications", owner,
                    ReflectionHelpers.getField<Any?>(sessions, "owner"))
                assertEquals("No other event may advance the counter before the gesture", previousConnects, connects())
                compose.onNode(option).performClick()
            }

            val prefix = host.getString(R.string.settings_car_bluetooth_choose) + " · "
            val emptyLabel = prefix + host.getString(R.string.settings_car_bluetooth_none)
            val selectedLabel = prefix + "Synthetic car"
            waitFor(emptyLabel)
            assertEquals("No connect before the first gesture", 0, connects())
            choose(emptyLabel, 0)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                CarBluetoothPreference.address(host) == address &&
                    CarBluetoothPreference.name(host) == "Synthetic car" && connects() == 1 &&
                    compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(CarBluetoothConnection.Attempt.REQUESTED, CarBluetoothConnection.attempt)
            assertSame(owner, ReflectionHelpers.getField<Any?>(sessions, "owner"))
            compose.runOnUiThread { controller.windowFocusChanged(true) }
            waitFor(selectedLabel)
            assertEquals("No additional request before retry gesture", 1, connects())
            choose(selectedLabel, 1)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                connects() == 2 && compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(address, CarBluetoothPreference.address(host))
            assertEquals("Synthetic car", CarBluetoothPreference.name(host))
            assertEquals(CarBluetoothConnection.Attempt.REQUESTED, CarBluetoothConnection.attempt)
            assertSame(owner, ReflectionHelpers.getField<Any?>(sessions, "owner"))
            assertFalse(adapter.isDiscovering)
        } finally {
            compose.runOnUiThread {
                if (setupCompleted) controller.pause().stop().destroy()
                if (requestInstalled) {
                    synchronized(CarBluetoothConnection) {
                        CarBluetoothConnection.sessionEnded(host, owner)
                        ReflectionHelpers.setField(sessions, "request", originalRequest)
                        originalState?.forEach { (name, value) -> ReflectionHelpers.setField(sessions, name, value) }
                        ReflectionHelpers.setField(CarBluetoothConnection, "application", originalApplication)
                        ReflectionHelpers.setField(permissionRecovery, "ready", originalPermissionReady)
                    }
                }
            }
            host.getSharedPreferences("tiplay_car_bluetooth", android.content.Context.MODE_PRIVATE)
                .edit().clear().commit()
            shadowOf(adapter).setBondedDevices(bonded)
            shadowOf(adapter).setEnabled(enabled)
        }
    }
}
