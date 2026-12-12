package com.shilapi.xcertplay

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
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

/** Synthetic permission states exercise the actual two product buttons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserSharedPermissionFeedbackTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var page: BrowserMainSettingsMenu
    private var bluetoothWasGranted = false
    private var permissionLaunch: (Array<String>, BrowserPermissionOrigin) -> RuntimePermissionLaunch =
        { _, _ -> RuntimePermissionLaunch.FAILED }

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        bluetoothWasGranted = app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_browser_network",
            "tiplay_browser_audio", "tiplay_car_bluetooth", "tiplay_permission_requests")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlayAudioSettings.saveDisabled(app, false)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(app, "Synthetic hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "synthetic-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
        CarBluetoothPreference.save(app, null, null)
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        shadowOf(activity).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            tryRequestPermissions = { permissions, origin -> permissionLaunch(permissions, origin) })
        compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
        await { activity.hasWindowFocus() && count("iphone_choose_action") == 1 }
    }

    @After fun cleanup() {
        try {
            compose.runOnUiThread { page.dispose(); controller.pause().stop().destroy() }
        } finally {
            val app = RuntimeEnvironment.getApplication()
            if (bluetoothWasGranted) shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            else shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }

    @Test fun effectivePermissionStatusBelongsToTheCorrectButtonAfterFocusReturns() {
        val carLabel = activity.getString(R.string.settings_car_bluetooth_choose) + " · " +
            activity.getString(R.string.settings_car_bluetooth_none)
        await { compose.onAllNodes(hasText(carLabel)).fetchSemanticsNodes().size == 1 }
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            page.reportPermissionState(BrowserPermissionOrigin.CAR_BLUETOOTH)
        }
        assertEquals(0, count("local-action-feedback"))
        assertEquals(0, count("iphone-action-feedback"))
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await { count("local-action-feedback") == 1 }
        val car = compose.onNodeWithText(carLabel).fetchSemanticsNode()
        val carResult = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue(carResult.boundsInWindow.top >= car.boundsInWindow.bottom)
        assertEquals(0, count("iphone-action-feedback"))

        compose.runOnUiThread { page.reportPermissionState(BrowserPermissionOrigin.IPHONE_BLUETOOTH) }
        await { count("iphone-action-feedback") == 1 }
        val iphone = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
        val iphoneResult = compose.onNodeWithTag("iphone-action-feedback").fetchSemanticsNode()
        assertTrue(iphoneResult.boundsInWindow.top >= iphone.boundsInWindow.bottom)
    }

    @Test fun permissionLaunchFailureAppearsBelowCarBluetoothButton() {
        val carLabel = activity.getString(R.string.settings_car_bluetooth_choose) + " · " +
            activity.getString(R.string.settings_car_bluetooth_none)
        compose.runOnUiThread { shadowOf(activity).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT) }
        await { compose.onAllNodes(hasText(carLabel)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(carLabel).performClick()
        val message = activity.getString(R.string.first_use_permission_launch_failed)
        await { count("local-action-feedback") == 1 && compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
        val action = compose.onNodeWithText(carLabel).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= action.boundsInWindow.bottom)
        assertEquals(0, count("iphone-action-feedback"))
    }

    @Test fun permissionLaunchFailureAppearsBelowIphoneButton() {
        compose.runOnUiThread { shadowOf(activity).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT) }
        compose.onNodeWithTag("iphone_choose_action").performClick()
        val message = activity.getString(R.string.first_use_permission_launch_failed)
        await { count("iphone-action-feedback") == 1 && compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
        val action = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("iphone-action-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= action.boundsInWindow.bottom)
        assertEquals(0, count("local-action-feedback"))
    }

    @Test fun failedIphoneLaunchDoesNotRollBackAnotherHistoryWriter() {
        val permission = Manifest.permission.BLUETOOTH_CONNECT
        val history = activity.getSharedPreferences("tiplay_permission_requests", 0)
        val present = history.contains(permission)
        val previous = history.getBoolean(permission, false)
        try {
            permissionLaunch = { _, origin ->
                assertEquals(BrowserPermissionOrigin.IPHONE_BLUETOOTH, origin)
                history.edit().putBoolean(permission, true).commit()
                RuntimePermissionLaunch.FAILED
            }
            compose.runOnUiThread { shadowOf(activity).denyPermissions(permission) }
            compose.onNodeWithTag("iphone_choose_action").performClick()
            val message = activity.getString(R.string.first_use_permission_launch_failed)
            await { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
            assertTrue("A failed launch must not undo another writer", history.getBoolean(permission, false))
        } finally {
            history.edit().apply {
                if (present) putBoolean(permission, previous) else remove(permission)
            }.commit()
        }
    }
}
