package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Looper
import android.view.View
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.location.BrowserLocationSettings
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
class A2uiFirstUsePrimaryFeedbackTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val microphone = Manifest.permission.RECORD_AUDIO
    private val nearby = Manifest.permission.BLUETOOTH_CONNECT
    private val actionTag = "onboarding-primary-action"
    private val resultTag = "onboarding-primary-error"

    @Before fun setup() {
        AppLocale.save(app, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        BrowserLocationSettings.setDisabled(app, false)
        val permissions = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }.distinct()
        shadowOf(app).grantPermissions(*permissions.toTypedArray())
        shadowOf(app).denyPermissions(microphone, nearby)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserLocationSettings.setDisabled(app, false)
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

    private fun clickPrimary() {
        compose.onNodeWithTag(actionTag).assertIsDisplayed().performClick()
    }

    private fun completeBatch(granted: Set<String>, restoreFocus: Boolean = true) {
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
        assertTrue(result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(1, compose.onAllNodes(hasText(expected) and hasAnyAncestor(hasTestTag(resultTag)),
            useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun partialBatchUsesActualSystemStateAndDoesNotAttributeToRows() {
        open()
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(microphone, nearby),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeBatch(setOf(microphone))
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_missing, 1))
        assertEquals(0, count("location-permission-result"))
        assertEquals(0, count("nearby-permission-result"))
        assertEquals(0, count("notification-permission-error"))
    }

    @Test fun completeBatchReportsRuntimeReadyBelowTheNewFinishAction() {
        open()
        clickPrimary()
        completeBatch(setOf(microphone, nearby))
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_ready))
        assertEquals(1, compose.onAllNodes(hasTestTag(actionTag) and
            hasText(activity.getString(R.string.onboarding_finish))).fetchSemanticsNodes().size)
    }

    @Test fun batchResultWaitsForFocusAndIsDiscardedIfPermissionStateChanges() {
        open()
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
        completeBatch(setOf(microphone), restoreFocus = false)
        assertEquals(0, count(resultTag))
        compose.runOnUiThread {
            shadowOf(app).grantPermissions(nearby)
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
            requireNotNull(controller).windowFocusChanged(true)
        }
        assertEquals(0, count(resultTag))
    }

    @Test fun batchResultAppearsWhenWindowFocusReturns() {
        open()
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
        completeBatch(setOf(microphone), restoreFocus = false)
        assertEquals(0, count(resultTag))
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_missing, 1))
    }

    @Test fun cancelledBatchIsReportedWithoutPretendingItSucceeded() {
        open()
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        compose.runOnUiThread {
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(request.requestCode, emptyArray(), intArrayOf())
        }
        assertResultBelow(activity.getString(R.string.first_use_permission_canceled))
    }

    @Test fun unrelatedRefreshDoesNotInventABatchResult() {
        open()
        compose.runOnUiThread {
            shadowOf(app).grantPermissions(microphone)
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        assertEquals(0, count(resultTag))
    }

    @Test fun nearbyRowResultIsNotAttributedToThePrimaryAction() {
        shadowOf(app).grantPermissions(microphone)
        open()
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("nearby_permission_row"))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        compose.onNodeWithTag("onboarding-nearby-action").assertIsDisplayed().performClick()
        completeBatch(setOf(nearby))
        await { count("nearby-permission-result") == 1 }
        assertEquals(0, count(resultTag))
    }

    @Test fun microphoneGrantIsReportedBelowItsOwnButtonOnly() {
        open()
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("microphone_permission_row"))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        val buttonTag = "onboarding-microphone-action"
        val feedbackTag = "microphone-permission-result"
        compose.onNodeWithTag(buttonTag).assertIsDisplayed().performClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(microphone), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeBatch(setOf(microphone))
        await { count(feedbackTag) == 1 }
        val button = compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
        val result = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(R.string.hotspot_permission_granted)) and
            hasAnyAncestor(hasTestTag(feedbackTag)), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, count(resultTag))
        assertEquals(0, count("nearby-permission-result"))
    }

    @Test fun settingsReturnReportsOnlyAnActualPermissionChange() {
        shadowOf(app).grantPermissions(nearby)
        app.getSharedPreferences("tiplay_permission_requests", 0).edit().putBoolean(microphone, true).commit()
        val opened = AtomicInteger()
        open { it.openPermissionSettings = { opened.incrementAndGet(); Unit } }
        clickPrimary()
        await { opened.get() == 1 }
        compose.runOnUiThread { requireNotNull(controller).pause().resume().windowFocusChanged(true) }
        assertEquals(0, count(resultTag))
        clickPrimary()
        await { opened.get() == 2 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).grantPermissions(microphone)
            requireNotNull(controller).resume().windowFocusChanged(true)
        }
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_ready))
    }

    @Test fun launcherFailureRestoresHistoryAndRetryStillRequestsTheSystem() {
        val launches = AtomicInteger()
        val history = app.getSharedPreferences("tiplay_permission_requests", 0)
        history.edit().putBoolean(microphone, false).commit()
        open { host ->
            val original = host.launchRuntimePermissions
            host.launchRuntimePermissions = { permissions ->
                if (launches.incrementAndGet() == 1) throw IllegalStateException("private launch detail")
                original(permissions)
            }
        }
        clickPrimary()
        await { launches.get() == 1 }
        assertResultBelow(activity.getString(R.string.settings_logs_action_failed))
        assertTrue(history.contains(microphone))
        assertFalse(history.getBoolean(microphone, true))
        assertFalse(history.contains(nearby))
        assertFalse(compose.onAllNodes(hasText("private launch detail"), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty())
        clickPrimary()
        await { launches.get() == 2 && shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(microphone, nearby),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
    }

    @Test fun synchronousCallbackBeforeLauncherThrowsKeepsResultAndHistory() {
        open { host ->
            val original = host.launchRuntimePermissions
            host.launchRuntimePermissions = { permissions ->
                original(permissions)
                val request = shadowOf(host).lastRequestedPermission
                permissions.forEach { shadowOf(app).grantPermissions(it) }
                @Suppress("DEPRECATION")
                host.onRequestPermissionsResult(request.requestCode, permissions,
                    IntArray(permissions.size) { PackageManager.PERMISSION_GRANTED })
                throw IllegalStateException("after a delivered result")
            }
        }
        clickPrimary()
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_ready))
        val history = app.getSharedPreferences("tiplay_permission_requests", 0)
        assertTrue(history.getBoolean(microphone, false))
        assertTrue(history.getBoolean(nearby, false))
        assertEquals(0, compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed)) and
            hasAnyAncestor(hasTestTag(resultTag)), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun aSecondAcceptedClickCannotRelaunchThePendingBatch() {
        val dispatches = AtomicInteger()
        val launches = AtomicInteger()
        val settingsOpens = AtomicInteger()
        open { host ->
            val original = host.launchRuntimePermissions
            host.launchRuntimePermissions = { permissions -> launches.incrementAndGet(); original(permissions) }
            host.primaryDispatchObserved = { dispatches.incrementAndGet() }
            host.openPermissionSettings = { settingsOpens.incrementAndGet(); Unit }
        }
        clickPrimary()
        await { launches.get() == 1 && shadowOf(activity).lastRequestedPermission != null }
        // A user can click again after the recorded request history refreshes but
        // before Android has delivered the outstanding permission result.
        compose.runOnUiThread { ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh") }
        clickPrimary()
        await { dispatches.get() == 2 }
        assertEquals(1, launches.get())
        assertEquals(0, settingsOpens.get())
        completeBatch(setOf(microphone, nearby))
        assertResultBelow(activity.getString(R.string.onboarding_primary_runtime_ready))
    }

    @Test fun localNetworkHistoryRestoresItsExactPriorPresenceAndValue() {
        val prefs = app.getSharedPreferences("tiplay_browser_link", 0)
        val key = "local_network_requested"
        val originallyPresent = prefs.contains(key)
        val originalValue = prefs.getBoolean(key, false)
        try {
            prefs.edit().remove(key).commit()
            val absent = LocalNetworkPermission.requestedHistory(app)
            LocalNetworkPermission.markRequested(app)
            LocalNetworkPermission.restoreRequestedHistory(app, absent)
            assertFalse(prefs.contains(key))
            prefs.edit().putBoolean(key, false).commit()
            val storedFalse = LocalNetworkPermission.requestedHistory(app)
            LocalNetworkPermission.markRequested(app)
            LocalNetworkPermission.restoreRequestedHistory(app, storedFalse)
            assertTrue(prefs.contains(key))
            assertFalse(prefs.getBoolean(key, true))
            prefs.edit().putBoolean(key, true).commit()
            val storedTrue = LocalNetworkPermission.requestedHistory(app)
            LocalNetworkPermission.markRequested(app)
            LocalNetworkPermission.restoreRequestedHistory(app, storedTrue)
            assertTrue(prefs.getBoolean(key, false))
        } finally {
            prefs.edit().apply {
                if (originallyPresent) putBoolean(key, originalValue) else remove(key)
            }.commit()
        }
    }

    @Test fun settingsLaunchFailureStaysBelowThePrimaryButton() {
        shadowOf(app).grantPermissions(nearby)
        app.getSharedPreferences("tiplay_permission_requests", 0).edit().putBoolean(microphone, true).commit()
        open { it.openPermissionSettings = { throw ActivityNotFoundException() } }
        clickPrimary()
        assertResultBelow(activity.getString(R.string.settings_system_settings_unavailable))
    }
    @Test fun microphoneRequestBlocksBatchAndReportsBusyUnderTheBatchButton() {
        open()
        val row = activity.window.decorView.findViewWithTag<View>("microphone_permission_row")
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        await { count("onboarding-microphone-action") == 1 }
        compose.onNodeWithTag("onboarding-microphone-action").performClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(setOf(microphone), request.requestedPermissions.toSet())
        clickPrimary()
        assertResultBelow(activity.getString(R.string.first_use_permission_busy))
        assertEquals(setOf(microphone), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        val history = app.getSharedPreferences("tiplay_permission_requests", 0)
        assertTrue(history.getBoolean(microphone, false))
        assertFalse("busy batch must not write another row's request history", history.contains(nearby))
    }

    @Test fun mismatchingSystemResultEndsRequestAndShowsFailureBelowItsButton() {
        val settings = AtomicInteger()
        open { host -> host.openPermissionSettings = { settings.incrementAndGet() } }
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        compose.runOnUiThread {
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(request.requestCode,
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), intArrayOf(PackageManager.PERMISSION_DENIED))
            requireNotNull(controller).windowFocusChanged(true)
        }
        assertResultBelow(activity.getString(R.string.settings_logs_action_failed))
        clickPrimary()
        await { settings.get() == 1 }
    }

    @Test fun launcherFailureAfterFocusLossIsQueuedUntilFocusReturns() {
        open { host -> host.launchRuntimePermissions = {
            requireNotNull(controller).windowFocusChanged(false)
            throw IllegalStateException("launch failed after focus loss")
        } }
        clickPrimary()
        await { !activity.hasWindowFocus() }
        assertEquals(0, count(resultTag))
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        assertResultBelow(activity.getString(R.string.settings_logs_action_failed))
    }

    @Test fun detachingThePageRetiresItsFeedbackButKeepsTheGateUntilResult() {
        open()
        clickPrimary()
        await { shadowOf(activity).lastRequestedPermission != null }
        val gate = ReflectionHelpers.getField<FirstUseRuntimePermissionGate>(activity, "runtimePermissionGate")
        assertTrue(gate.busy)
        val previousPage = activity.window.decorView.findViewWithTag<View>("onboarding_primary_action")
        compose.runOnUiThread { activity.setContentView(View(activity)) }
        assertFalse(previousPage.isAttachedToWindow)
        assertTrue("detaching the page must not let a new request replace the in-flight system request", gate.busy)
        completeBatch(setOf(microphone, nearby), restoreFocus = false)
        assertFalse(gate.busy)
    }

    @Test fun synchronousCanceledCallbackStaysBelowPrimaryAfterRefresh() {
        open { host ->
            val original = host.launchRuntimePermissions
            host.launchRuntimePermissions = { permissions ->
                original(permissions)
                val request = shadowOf(host).lastRequestedPermission
                @Suppress("DEPRECATION")
                host.onRequestPermissionsResult(request.requestCode, emptyArray(), intArrayOf())
            }
        }
        clickPrimary()
        assertResultBelow(activity.getString(R.string.first_use_permission_canceled))
    }

    @Test fun synchronousMismatchingCallbackStaysBelowPrimaryAfterRefresh() {
        open { host ->
            val original = host.launchRuntimePermissions
            host.launchRuntimePermissions = { permissions ->
                original(permissions)
                val request = shadowOf(host).lastRequestedPermission
                @Suppress("DEPRECATION")
                host.onRequestPermissionsResult(request.requestCode,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(PackageManager.PERMISSION_DENIED))
            }
        }
        clickPrimary()
        assertResultBelow(activity.getString(R.string.settings_logs_action_failed))
    }

}
