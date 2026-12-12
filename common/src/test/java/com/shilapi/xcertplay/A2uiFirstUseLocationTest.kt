package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.location.BrowserLocationSettings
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseLocationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val actionTag = "onboarding-location-action"
    private val resultTag = "location-permission-result"
    private val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
    private val fine = Manifest.permission.ACCESS_FINE_LOCATION

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        BrowserLocationSettings.setDisabled(app, false)
        shadowOf(app).denyPermissions(coarse, fine)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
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

    private fun revealAndClick() {
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("location_permission_row"))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        val buttonHeight = compose.onNodeWithTag(actionTag).fetchSemanticsNode().size.height
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, buttonHeight), true) }
        compose.onNodeWithTag(actionTag).assertIsDisplayed().performClick()
    }

    private fun completeLocationRequest(grantCoarse: Boolean, grantFine: Boolean, restoreFocus: Boolean = true) {
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(setOf(coarse, fine), request.requestedPermissions.toSet())
        compose.runOnUiThread {
            if (grantCoarse) shadowOf(app).grantPermissions(coarse) else shadowOf(app).denyPermissions(coarse)
            if (grantFine) shadowOf(app).grantPermissions(fine) else shadowOf(app).denyPermissions(fine)
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
                request.requestedPermissions.map {
                    if ((it == coarse && grantCoarse) || (it == fine && grantFine)) PackageManager.PERMISSION_GRANTED
                    else PackageManager.PERMISSION_DENIED
                }.toIntArray())
            if (restoreFocus) requireNotNull(controller).windowFocusChanged(true)
        }
    }

    private fun assertResultBelow(expected: String) {
        await { count(resultTag) == 1 }
        val button = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
        val result = compose.onNodeWithTag(resultTag).fetchSemanticsNode()
        val text = compose.onNodeWithText(expected).fetchSemanticsNode()
        val reason = compose.onNodeWithTag("location-permission-reason").fetchSemanticsNode()
        assertTrue("result must belong below the location action", result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertTrue("the localized result is below the location action", text.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertTrue("the result must stay above the explanation", reason.boundsInWindow.top >= result.boundsInWindow.bottom)
    }

    @Test fun approximateGrantIsReportedBelowLocationAndStillMissingPrecise() {
        open()
        revealAndClick()
        completeLocationRequest(grantCoarse = true, grantFine = false)
        assertResultBelow(activity.getString(R.string.onboarding_location_approximate))
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
        assertTrue(app.getSharedPreferences("tiplay_permission_requests", 0).getBoolean(coarse, false))
        assertTrue(app.getSharedPreferences("tiplay_permission_requests", 0).getBoolean(fine, false))
    }

    @Test fun preciseGrantUsesSystemStateAndRemovesLocationFromMissing() {
        open()
        revealAndClick()
        completeLocationRequest(grantCoarse = true, grantFine = true)
        assertResultBelow(activity.getString(R.string.hotspot_permission_granted))
        assertFalse(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
    }

    @Test fun approximateToPreciseUpgradeRequestsBothPermissionsOnModernAndroid() {
        shadowOf(app).grantPermissions(coarse)
        shadowOf(app).denyPermissions(fine)
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(setOf(coarse, fine), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        completeLocationRequest(grantCoarse = true, grantFine = true)
        assertResultBelow(activity.getString(R.string.hotspot_permission_granted))
    }

    @Test fun deniedLocationRemainsMissingAndReportsAtTrigger() {
        open()
        revealAndClick()
        completeLocationRequest(grantCoarse = false, grantFine = false)
        assertResultBelow(activity.getString(R.string.onboarding_location_incomplete))
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
    }

    @Test fun resultWaitsForWindowFocusBeforeAppearingBelowItsButton() {
        open()
        revealAndClick()
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
        completeLocationRequest(grantCoarse = true, grantFine = false, restoreFocus = false)
        assertEquals("a background window does not display a result", 0, count(resultTag))
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        assertResultBelow(activity.getString(R.string.onboarding_location_approximate))
    }

    @Test fun primaryBatchDoesNotAttributeItsResultToLocationRow() {
        val otherPermissions = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }
            .filter { it != coarse && it != fine }.distinct()
        shadowOf(app).grantPermissions(*otherPermissions.toTypedArray())
        open()
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        completeLocationRequest(grantCoarse = true, grantFine = false)
        assertEquals("batch result belongs to the primary action, not the location row", 0, count(resultTag))
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
    }

    @Test fun unavailableSettingsAppearBelowButtonAndRetryKeepsPermissionUnchanged() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(coarse, true).putBoolean(fine, true).commit()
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
        assertFalse(activity.isFinishing)
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
    }

    @Test fun returningFromSettingsReportsOnlyActualChange() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(coarse, true).putBoolean(fine, true).commit()
        val attempts = CopyOnWriteArrayList<String?>()
        open { host -> host.openPermissionSettings = { attempts += it.action } }
        revealAndClick()
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause().resume()
            requireNotNull(controller).windowFocusChanged(true)
        }
        assertEquals("opening settings alone is not a grant", 0, count(resultTag))
        revealAndClick()
        await { attempts.size == 2 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).grantPermissions(coarse)
            requireNotNull(controller).resume().windowFocusChanged(true)
        }
        assertResultBelow(activity.getString(R.string.onboarding_location_approximate))
    }

    @Test fun fallbackIsNotOpenedAfterLocationChangesDuringTheFirstAttempt() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(coarse, true).putBoolean(fine, true).commit()
        val attempts = CopyOnWriteArrayList<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            shadowOf(app).grantPermissions(coarse, fine)
            throw ActivityNotFoundException()
        } }
        revealAndClick()
        await { attempts.size == 1 }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.single())
        assertEquals("a stale action cannot open the fallback settings screen", 0, count(resultTag))
    }

    @Test fun locationActionExplainsWhyPermissionIsNeededAndFollowsVisibility() {
        open()
        val reason = activity.getString(R.string.settings_browser_location_permission_reason)
        val semantics = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
        assertTrue(semantics.config[SemanticsProperties.ContentDescription].any { it.contains(reason) })
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("location_permission_row"))
        compose.runOnUiThread {
            BrowserLocationSettings.setDisabled(app, true)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        assertEquals(View.GONE, row.visibility)
        assertFalse(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_location))
        compose.runOnUiThread {
            BrowserLocationSettings.setDisabled(app, false)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        await { row.visibility == View.VISIBLE && count(actionTag) == 1 }
    }

    @Test fun userCanScrollToLocationButtonAndExplanation() {
        open()
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("location_permission_row"))
        var ancestor = row.parent
        while (ancestor != null && ancestor !is ScrollView) ancestor = ancestor.parent
        val scroll = requireNotNull(ancestor as? ScrollView)
        compose.runOnUiThread { scroll.scrollTo(0, 0) }
        compose.waitForIdle()
        var moved = false
        fun fullyVisible(tag: String): Boolean {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            val bounds = node.boundsInWindow
            val position = IntArray(2)
            scroll.getLocationInWindow(position)
            return bounds.width + 1f >= node.size.width && bounds.height + 1f >= node.size.height &&
                bounds.top >= position[1] && bounds.bottom <= position[1] + scroll.height
        }
        repeat(20) {
            if (moved && fullyVisible(actionTag) && fullyVisible("location-permission-reason")) return
            val before = scroll.scrollY
            compose.runOnUiThread {
                val time = SystemClock.uptimeMillis()
                val x = scroll.width * 0.5f
                val start = scroll.height * 0.7f
                val end = scroll.height * 0.5f
                fun send(action: Int, at: Long, y: Float) {
                    val event = MotionEvent.obtain(time, at, action, x, y, 0)
                    try { scroll.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, time, start)
                send(MotionEvent.ACTION_MOVE, time + 80, (start + end) / 2)
                send(MotionEvent.ACTION_MOVE, time + 160, end)
                send(MotionEvent.ACTION_UP, time + 600, end)
            }
            await { scroll.scrollY > before }
            moved = true
        }
        fail("A user scroll must reveal the complete location button and explanation")
    }

    @Test @Config(sdk = [29, 32])
    fun actionAccessibilityExplainsWirelessAndForwardingAsTheyChange() {
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        BrowserLocationSettings.setDisabled(app, true)
        open()
        val wireless = activity.getString(R.string.settings_wireless_location_permission_reason)
        val forwarding = activity.getString(R.string.settings_browser_location_permission_reason)
        fun description(): String = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ").orEmpty()
        await { description().contains(wireless) }
        assertFalse(description().contains(forwarding))

        compose.runOnUiThread {
            BrowserLocationSettings.setDisabled(app, false)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        await { description().contains(wireless) && description().contains(forwarding) }

        compose.runOnUiThread {
            BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        await { description().contains(forwarding) && !description().contains(wireless) }
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("location_permission_row"))
        compose.runOnUiThread {
            BrowserLocationSettings.setDisabled(app, true)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
        }
        assertEquals(View.GONE, row.visibility)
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

    @Test fun acceptedOldLocationActionCannotCrossPauseAndResume() {
        val held = HeldAction()
        open { it.locationProcessorFactory = held::create }
        try {
            revealAndClick()
            await { held.entered.isCompleted }
            compose.runOnUiThread {
                requireNotNull(controller).pause().resume().windowFocusChanged(true)
            }
            held.release.complete(Unit)
            await { held.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            revealAndClick()
            await { shadowOf(activity).lastRequestedPermission != null }
            assertEquals(setOf(coarse, fine), shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        } finally { held.release.complete(Unit) }
    }
}
