package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Looper
import android.os.Build
import android.provider.Settings
import android.view.View
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.location.BrowserLocationSettings
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseNearbyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val actionTag = "onboarding-nearby-action"
    private val resultTag = "nearby-permission-result"
    private val connect = Manifest.permission.BLUETOOTH_CONNECT
    private val nearbyWifi = Manifest.permission.NEARBY_WIFI_DEVICES

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
        BrowserLocationSettings.setDisabled(app, false)
        shadowOf(app).denyPermissions(connect)
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).denyPermissions(nearbyWifi)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserLocationSettings.setDisabled(app, false)
        app.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", false).commit()
    }

    private fun open(configure: (FirstUseActivity) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            configure(it.get())
        }.setup()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && count(actionTag) == 1 }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun nearbyPermissions() = BrowserPermissionStatus.runtimeGroups(app)
        .single { it.label == R.string.nearby_devices }.permissions

    private fun revealAndClick() {
        clickRow("nearby_permission_row", actionTag)
    }

    private fun clickRow(rowTag: String, action: String) {
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>(rowTag))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        compose.onNodeWithTag(action).assertIsDisplayed().performClick()
    }

    private fun completeRequest(granted: Set<String>, restoreFocus: Boolean = true) {
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        compose.runOnUiThread {
            request.requestedPermissions.forEach {
                if (it in granted) shadowOf(app).grantPermissions(it) else shadowOf(app).denyPermissions(it)
            }
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
                request.requestedPermissions.map {
                    if (it in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                }.toIntArray())
            if (restoreFocus) requireNotNull(controller).windowFocusChanged(true)
        }
    }

    private fun assertResultBelow(expected: String) {
        await { count(resultTag) == 1 }
        val button = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
        val result = compose.onNodeWithTag(resultTag).fetchSemanticsNode()
        val text = compose.onNodeWithText(expected).fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertTrue(text.boundsInWindow.top >= button.boundsInWindow.bottom)
    }

    @Test fun partialResultIsReadFromSystemAndShownBelowNearbyAction() {
        assertEquals(listOf(connect, nearbyWifi), nearbyPermissions())
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(nearbyPermissions().toSet(), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeRequest(setOf(connect))
        assertResultBelow(activity.getString(R.string.onboarding_nearby_incomplete))
        assertEquals(0, count("location-permission-result"))
        assertEquals(0, count("notification-permission-error"))
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.nearby_devices))
        assertTrue(app.getSharedPreferences("tiplay_permission_requests", 0).getBoolean(connect, false))
        assertTrue(app.getSharedPreferences("tiplay_permission_requests", 0).getBoolean(nearbyWifi, false))
    }

    @Test fun completeGrantRemovesNearbyFromMissing() {
        open()
        revealAndClick()
        completeRequest(nearbyPermissions().toSet())
        assertResultBelow(activity.getString(R.string.hotspot_permission_granted))
        assertFalse(BrowserPermissionStatus.missingLabels(activity).contains(R.string.nearby_devices))
    }

    @Test @Config(sdk = [31, 32, 33])
    fun wirelessNearbyRequestUsesActualPlatformPermissionGroup() {
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val expected = mutableSetOf(connect)
        if (Build.VERSION.SDK_INT >= 33) expected += Manifest.permission.NEARBY_WIFI_DEVICES
        assertEquals(expected, nearbyPermissions().toSet())
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(expected, shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeRequest(expected)
        assertResultBelow(activity.getString(R.string.hotspot_permission_granted))
    }

    @Test fun resultWaitsForWindowFocus() {
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
        completeRequest(setOf(connect), restoreFocus = false)
        assertEquals(0, count(resultTag))
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        assertResultBelow(activity.getString(R.string.onboarding_nearby_incomplete))
    }

    @Test fun primaryBatchDoesNotAttributeResultToNearbyOrLocation() {
        val other = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }
            .filterNot { it in nearbyPermissions() }.distinct()
        shadowOf(app).grantPermissions(*other.toTypedArray())
        open()
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        completeRequest(setOf(connect))
        assertEquals(0, count(resultTag))
        assertEquals(0, count("location-permission-result"))
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.nearby_devices))
    }

    @Test fun locationResultIsNotAttributedToNearbyOrNotification() {
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        shadowOf(app).denyPermissions(coarse, fine)
        open()
        clickRow("location_permission_row", "onboarding-location-action")
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(coarse, fine), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeRequest(setOf(coarse))
        await { count("location-permission-result") == 1 }
        assertEquals(0, count(resultTag))
        assertEquals(0, count("notification-permission-error"))
    }

    @Test fun notificationResultIsNotAttributedToNearbyOrLocation() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        open()
        clickRow("notification_permission_row", "onboarding-notification-action")
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(Manifest.permission.POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeRequest(setOf(Manifest.permission.POST_NOTIFICATIONS))
        assertEquals(0, count(resultTag))
        assertEquals(0, count("location-permission-result"))
    }

    @Test fun unavailableSettingsReportsAtNearbyAndRetryDoesNotPretendGrant() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(connect, true).putBoolean(nearbyWifi, true).commit()
        val attempts = CopyOnWriteArrayList<String?>()
        var fail = true
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (fail) throw ActivityNotFoundException()
        } }
        revealAndClick()
        await { attempts.size == 2 && count(resultTag) == 1 }
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        assertResultBelow(activity.getString(R.string.settings_system_settings_unavailable))
        fail = false
        revealAndClick()
        await { attempts.size == 3 && count(resultTag) == 0 }
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.nearby_devices))
    }

    @Test fun settingsReturnReportsOnlyActualPermissionChange() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(connect, true).putBoolean(nearbyWifi, true).commit()
        val attempts = CopyOnWriteArrayList<String?>()
        open { host -> host.openPermissionSettings = { attempts += it.action } }
        revealAndClick()
        await { attempts.size == 1 }
        compose.runOnUiThread { requireNotNull(controller).pause().resume().windowFocusChanged(true) }
        assertEquals(0, count(resultTag))
        revealAndClick()
        await { attempts.size == 2 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).grantPermissions(connect)
            requireNotNull(controller).resume().windowFocusChanged(true)
        }
        assertResultBelow(activity.getString(R.string.onboarding_nearby_incomplete))
    }

    private class HeldAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val held = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = withContext(NonCancellable) {
                    if (!entered.isCompleted) { entered.complete(Unit); release.await() }
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(held))
        }
    }

    @Test fun actionHeldAcrossDynamicGroupChangeCannotRequestOldPermissions() {
        val held = HeldAction()
        open { it.nearbyProcessorFactory = held::create }
        try {
            revealAndClick()
            await { held.entered.isCompleted }
            compose.runOnUiThread {
                BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
                ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
            }
            assertEquals(listOf(connect), nearbyPermissions())
            held.release.complete(Unit)
            await { held.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            revealAndClick()
            await { shadowOf(activity).lastRequestedPermission != null }
            assertEquals(setOf(connect), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        } finally { held.release.complete(Unit) }
    }

    @Test fun resultFromChangedDynamicGroupDoesNotAppearUnderNearby() {
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread {
            BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        completeRequest(setOf(connect))
        assertEquals(0, count(resultTag))
    }
    @Test fun changedNearbyGroupDoesNotClaimOldSettingsResult() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(connect, true).putBoolean(nearbyWifi, true).commit()
        val attempts = CopyOnWriteArrayList<String?>()
        open { host -> host.openPermissionSettings = { attempts += it.action } }
        revealAndClick()
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
            shadowOf(app).grantPermissions(connect)
            requireNotNull(controller).resume().windowFocusChanged(true)
        }
        assertEquals(listOf(connect), nearbyPermissions())
        assertEquals(0, count(resultTag))
    }

}
