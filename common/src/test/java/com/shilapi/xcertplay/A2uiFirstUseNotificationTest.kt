package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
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
class A2uiFirstUseNotificationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val tag = "onboarding-notification-action"
    private val errorTag = "notification-permission-error"

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, false)
    }

    private fun open(useRealRegistry: Boolean = false, configure: (FirstUseActivity) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            if (!useRealRegistry) it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            configure(it.get())
        }.setup()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun node() = compose.onNodeWithTag(tag)
    private fun revealNotification() {
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("notification_permission_row"))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        compose.runOnUiThread { row.requestRectangleOnScreen(android.graphics.Rect(0, 0, row.width, row.height), true) }
        await {
            val button = node().fetchSemanticsNode()
            val bounds = button.boundsInWindow
            button.size.height > 0 && bounds.height + 1f >= button.size.height.toFloat() &&
                bounds.width + 1f >= button.size.width.toFloat()
        }
    }
    private fun click() { revealNotification(); node().performClick() }
    private fun errorCount() = compose.onAllNodes(hasTestTag(errorTag)).fetchSemanticsNodes().size
    private fun refresh() = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "refresh")
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun viewport(scroll: ScrollView): android.graphics.Rect {
        val location = IntArray(2)
        scroll.getLocationInWindow(location)
        return android.graphics.Rect(location[0], location[1], location[0] + scroll.width, location[1] + scroll.height)
    }
    private fun alignNotificationAtViewportBottom(): ScrollView {
        revealNotification()
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
        assertTrue("the actual scroll viewport must be shown and attached", scroll.isShown && scroll.isAttachedToWindow && scroll.height > 0)
        val before = node().fetchSemanticsNode().boundsInWindow
        val viewport = viewport(scroll)
        val delta = (before.bottom - viewport.bottom).roundToInt()
        compose.runOnUiThread { scroll.scrollBy(0, delta) }
        val aligned = node().fetchSemanticsNode()
        val bounds = aligned.boundsInWindow
        assertTrue("the notification trigger must start fully visible", bounds.height >= aligned.size.height.toFloat())
        assertEquals("the trigger must be at the actual bottom of the viewport", viewport.bottom.toFloat(), bounds.bottom, 2f)
        return scroll
    }

    @Test fun firstRequestUsesAndroidPermissionAndDenialIsNotAnError() {
        val attempts = mutableListOf<String?>()
        open { it.openPermissionSettings = { intent -> attempts += intent.action } }
        click()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions)
        assertTrue(attempts.isEmpty())
        assertEquals(0, errorCount())
        assertTrue(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_notifications))
        val requested = shadowOf(activity).lastRequestedPermission
        compose.runOnUiThread {
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(requested.requestCode,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        }
        await { BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_notifications) }
        assertTrue("a normal Android denial must not launch settings", attempts.isEmpty())
        assertEquals("a normal Android denial must not show an app error", 0, errorCount())
    }

    @Test fun twoSettingsFailuresStayUnderTheActualNotificationButtonAndRetry() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = mutableListOf<String?>()
        var failing = true
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (failing) throw ActivityNotFoundException()
        } }
        val scroll = alignNotificationAtViewportBottom()
        node().performClick()
        await { attempts.size == 2 && errorCount() == 1 }
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        val button = node().fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(errorTag).fetchSemanticsNode()
        val viewport = viewport(scroll)
        val geometry = feedback.boundsInWindow
        assertTrue("feedback belongs immediately below the triggering row", geometry.top >= button.boundsInWindow.bottom)
        assertTrue("feedback must not be clipped at the bottom", geometry.bottom <= viewport.bottom)
        assertTrue("feedback must have its full measured height", geometry.height >= feedback.size.height.toFloat())
        assertTrue("feedback must have its full measured width", geometry.width >= feedback.size.width.toFloat())
        assertTrue("the triggering row must still be fully visible", button.boundsInWindow.height >= button.size.height.toFloat())
        failing = false
        click()
        await { attempts.size == 3 && errorCount() == 0 }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.last())
    }

    @Test fun fallbackSuccessDoesNotReportAnError() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) throw SecurityException()
        } }
        click()
        await { attempts.size == 2 }
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        assertEquals(0, errorCount())
    }

    @Test fun securityRefusalAndMissingFallbackAreReportedAtTheNotificationRow() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) throw SecurityException()
            throw ActivityNotFoundException()
        } }
        click()
        await { attempts.size == 2 && errorCount() == 1 }
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        assertTrue(compose.onNodeWithTag(errorTag).fetchSemanticsNode().boundsInWindow.top >= node().fetchSemanticsNode().boundsInWindow.bottom)
    }

    @Test fun permanentlyDeniedPermissionUsesExistingAppSettingsFallback() {
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.POST_NOTIFICATIONS, true).commit()
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) throw ActivityNotFoundException()
        } }
        click()
        await { attempts.size == 2 }
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        assertNull("permanently denied path must not launch a new runtime request", shadowOf(activity).lastRequestedPermission)
        assertEquals(0, errorCount())
    }

    @Test fun grantRefreshKeepsTheActualFocusedNotificationNode() {
        open()
        revealNotification()
        val oldTouchMode = activity.window.decorView.isInTouchMode
        try {
            compose.runOnUiThread {
                assertTrue("the actual Activity window must have focus", activity.hasWindowFocus())
                org.robolectric.util.ReflectionHelpers.callStaticMethod<Void>(
                    org.robolectric.shadows.ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("notification_permission_row"))
                val inner = descendants(row).single { it.javaClass.simpleName == "AndroidComposeView" }
                assertTrue("the actual Android Compose owner must be attached and shown", inner.isAttachedToWindow && inner.isShown)
                assertTrue("the actual Android Compose owner must accept focus", inner.requestFocusFromTouch())
                assertTrue("the actual Android Compose owner must hold focus", inner.hasFocus())
            }
            node().performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            node().assertIsFocused()
            val before = node().fetchSemanticsNode().id
            compose.runOnIdle {
                shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                refresh()
            }
            await {
                !BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_notifications) &&
                    node().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.any { "✓" in it.text } == true
            }
            assertEquals("permission status update must preserve the actual semantics node", before, node().fetchSemanticsNode().id)
            node().assertIsFocused()
            assertEquals(0, errorCount())
        } finally {
            compose.runOnUiThread {
                org.robolectric.util.ReflectionHelpers.callStaticMethod<Void>(
                    org.robolectric.shadows.ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, oldTouchMode))
            }
        }
    }

    @Test fun notificationStillParticipatesInAllPermissionAggregates() {
        BrowserCarPlaySettings.setDisabled(app, true)
        AirPlayReceiverSettings.setDisabled(app, true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        open()
        val page = requireNotNull(org.robolectric.util.ReflectionHelpers.getField<BrowserPermissionsPage?>(activity, "permissions"))
        assertTrue("notification must be in the actual missing runtime group", Manifest.permission.POST_NOTIFICATIONS in page.missingRuntimePermissions())
        assertFalse("notification denial must keep allGranted false", page.allGranted())
        val before = page.confirmationSnapshot()
        assertEquals("the notification group must contribute one independent missing state", 1, before.count { !it })
        compose.runOnIdle { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS); refresh() }
        assertFalse(Manifest.permission.POST_NOTIFICATIONS in page.missingRuntimePermissions())
        assertTrue("all other prerequisites are enabled by the test fixture", page.allGranted())
        assertEquals("granting notification must update exactly its existing snapshot slot", before.size, page.confirmationSnapshot().size)
        assertTrue(page.confirmationSnapshot().all { it })
    }

    private class DelayedAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val created = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            created.incrementAndGet()
            val delay = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = withContext(NonCancellable) {
                    if (!entered.isCompleted) { entered.complete(Unit); release.await() }
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delay))
        }
    }

    @Test fun oldAcceptedClickCannotCrossWindowFocusLossAndRegain() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val gate = DelayedAction()
        val attempts = mutableListOf<String?>()
        open { host ->
            host.openPermissionSettings = { attempts += it.action }
            host.notificationProcessorFactory = gate::create
        }
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnUiThread {
                requireNotNull(controller).windowFocusChanged(false)
                requireNotNull(controller).windowFocusChanged(true)
            }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertTrue("old click must not launch system settings", attempts.isEmpty())
            await { gate.created.get() >= 2 && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
            click()
            await { attempts.size == 1 }
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.single())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldDeniedClickCannotBecomeGrantedSettingsAction() {
        val gate = DelayedAction()
        val attempts = mutableListOf<String?>()
        open { host ->
            host.openPermissionSettings = { attempts += it.action }
            host.notificationProcessorFactory = gate::create
        }
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnIdle { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS); refresh() }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertTrue("old denied-state click must not launch newly granted settings", attempts.isEmpty())
            assertNull("old denied-state click must not request a now-granted permission", shadowOf(activity).lastRequestedPermission)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldAcceptedClickCannotCrossPauseAndResume() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val gate = DelayedAction()
        val attempts = mutableListOf<String?>()
        open { host ->
            host.openPermissionSettings = { attempts += it.action }
            host.notificationProcessorFactory = gate::create
        }
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnUiThread {
                requireNotNull(controller).pause().resume()
                requireNotNull(controller).windowFocusChanged(true)
            }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertTrue("an old click cannot open settings after a pause", attempts.isEmpty())
            await { gate.created.get() >= 2 && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
            click()
            await { attempts.size == 1 }
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.single())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun delayedSettingsFailureDoesNotUndoAnActualScrollViewTouch() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val gate = DelayedAction()
        val attempts = AtomicInteger()
        open { host ->
            host.openPermissionSettings = { attempts.incrementAndGet(); throw ActivityNotFoundException() }
            host.notificationProcessorFactory = gate::create
        }
        try {
            val scroll = alignNotificationAtViewportBottom()
            node().performClick()
            await { gate.entered.isCompleted }
            val before = scroll.scrollY
            assertTrue("this scenario requires a nonzero viewport position", before > 0)
            assertEquals("the delayed SDK event must not yet have opened settings", 0, attempts.get())
            compose.runOnUiThread {
                val downAt = SystemClock.uptimeMillis()
                val x = scroll.width * 0.5f
                val startY = scroll.height * 0.2f
                val endY = scroll.height * 0.8f
                fun send(action: Int, time: Long, y: Float) {
                    val event = MotionEvent.obtain(downAt, time, action, x, y, 0)
                    try { scroll.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, downAt, startY)
                send(MotionEvent.ACTION_MOVE, downAt + 80, startY + (endY - startY) * 0.5f)
                send(MotionEvent.ACTION_MOVE, downAt + 160, endY)
                send(MotionEvent.ACTION_UP, downAt + 600, endY)
            }
            await { scroll.scrollY < before }
            compose.waitForIdle()
            val afterTouch = scroll.scrollY
            assertTrue("the actual ScrollView dispatch must change the viewport", afterTouch < before)
            assertEquals(0, attempts.get())
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && attempts.get() == 2 && errorCount() == 1 }
            compose.waitForIdle()
            assertEquals("a late failure must not undo the user's touch scroll", afterTouch, scroll.scrollY)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun failedPrimaryAfterWindowFocusLossCannotLaunchFallbackOrShowStaleError() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (attempts.size == 1) {
                requireNotNull(controller).windowFocusChanged(false)
                throw ActivityNotFoundException()
            }
        } }
        click()
        await { attempts.size >= 1 && !activity.hasWindowFocus() }
        assertEquals("a stale action must not start the fallback after window focus is lost", listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS), attempts)
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
        assertEquals("the stale failure must not appear after focus returns", 0, errorCount())
        assertEquals(1, attempts.size)
        click()
        await { attempts.size == 2 }
        assertEquals("a new click must retry the primary system screen", Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.last())
    }

    @Test fun failedPrimaryAfterPauseCannotLaunchFallbackOrShowStaleError() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (attempts.size == 1) {
                requireNotNull(controller).pause()
                throw SecurityException()
            }
        } }
        click()
        await { attempts.isNotEmpty() }
        assertEquals("a paused activity must not start a fallback", listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS), attempts)
        compose.runOnUiThread {
            requireNotNull(controller).resume()
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
        assertEquals("the stale failure must not appear after resume", 0, errorCount())
        assertEquals(1, attempts.size)
        click()
        await { attempts.size == 2 }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.last())
    }

    @Test fun observedPermissionAbaDuringFallbackCannotPublishAnOldFailure() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = AtomicInteger()
        val sawDenied = java.util.concurrent.atomic.AtomicBoolean(false)
        val sawGranted = java.util.concurrent.atomic.AtomicBoolean(false)
        open { host -> host.openPermissionSettings = {
            when (attempts.incrementAndGet()) {
                1 -> throw ActivityNotFoundException()
                2 -> {
                    shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                    refresh()
                    sawDenied.set(BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_notifications))
                    shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                    refresh()
                    sawGranted.set(!BrowserPermissionStatus.missingLabels(activity).contains(R.string.settings_permission_notifications))
                    throw ActivityNotFoundException()
                }
            }
        } }
        click()
        await { attempts.get() == 2 && sawDenied.get() && sawGranted.get() }
        compose.waitForIdle()
        assertEquals("observed permission ABA must retire the earlier settings failure", 0, errorCount())
        click()
        await { attempts.get() == 3 }
    }

    @Test fun focusLossDuringRequestHistoryWriteDoesNotPretendPermissionWasRequested() {
        val settings = mutableListOf<String?>()
        val history = app.getSharedPreferences("tiplay_permission_requests", 0)
        val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        open { host -> host.openPermissionSettings = { settings += it.action } }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == Manifest.permission.POST_NOTIFICATIONS && prefs.getBoolean(key, false) && interrupted.compareAndSet(false, true)) {
                requireNotNull(controller).windowFocusChanged(false)
            }
        }
        history.registerOnSharedPreferenceChangeListener(listener)
        try {
            click()
            await { interrupted.get() && !activity.hasWindowFocus() }
            assertNull("the obsolete click must not start an Android permission request", shadowOf(activity).lastRequestedPermission)
            assertTrue("the obsolete click must not open system settings", settings.isEmpty())
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
            click()
            await { shadowOf(activity).lastRequestedPermission != null }
            assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                shadowOf(activity).lastRequestedPermission.requestedPermissions)
            assertTrue("the new click must remain a first request rather than incorrectly opening settings", settings.isEmpty())
        } finally { history.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Test fun repeatedDispatchWhileFirstClickIsPendingCannotLaunchTwice() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val gate = DelayedAction()
        val dispatched = AtomicInteger()
        val attempts = mutableListOf<String?>()
        open { host ->
            host.openPermissionSettings = { attempts += it.action }
            host.notificationProcessorFactory = gate::create
            host.notificationDispatchObserved = { dispatched.incrementAndGet() }
        }
        try {
            click()
            await { gate.entered.isCompleted }
            assertEquals("the actual first button click must have dispatched once", 1, dispatched.get())
            val node = node().fetchSemanticsNode()
            val secondClick = requireNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action) {
                "the pending button must expose an actual click action for this duplicate test"
            }
            val attempted = java.util.concurrent.atomic.AtomicBoolean(false)
            compose.runOnIdle { secondClick(); attempted.set(true) }
            assertTrue("the second click action must actually have been invoked", attempted.get())
            assertEquals("the attempted repeated click must not dispatch a second event", 1, dispatched.get())
            assertTrue("no settings activity may launch before the real SDK event is delivered", attempts.isEmpty())
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && attempts.size == 1 }
            compose.waitForIdle()
            assertEquals("a repeated click during a pending action must not cause another launch", 1, attempts.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun repeatedOldSdkEventCannotStealTheNextClick() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = AtomicInteger()
        val forwarded = AtomicInteger()
        val attemptsAfterReplay = AtomicInteger(-1)
        val contextValid = java.util.concurrent.atomic.AtomicBoolean(true)
        var first: A2uiUserAction? = null
        var firstNonce: String? = null
        open { host ->
            host.openPermissionSettings = { attempts.incrementAndGet() }
            host.notificationProcessorFactory = { catalog, handler ->
                val replay = object : A2uiActionInterceptor {
                    override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                        if (action !is A2uiEventAction || action.context.size != 1 ||
                            action.context["nonce"] !is String ||
                            runCatching { java.util.UUID.fromString(action.context["nonce"] as String) }.isFailure) {
                            contextValid.set(false)
                        }
                        val old = first
                        val nonce = (action as? A2uiEventAction)?.context?.get("nonce") as? String
                        if (old == null) {
                            first = action
                            firstNonce = nonce
                        } else {
                            if (nonce == null || nonce == firstNonce) contextValid.set(false)
                            handler.onInterceptAction(old)
                            attemptsAfterReplay.set(attempts.get())
                            forwarded.incrementAndGet()
                        }
                        return handler.onInterceptAction(action).also { forwarded.incrementAndGet() }
                    }
                }
                A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(replay))
            }
        }
        click()
        await { attempts.get() == 1 && forwarded.get() == 1 }
        // The first settings trip must return before the next accepted action.
        compose.runOnUiThread { requireNotNull(controller).pause().resume().windowFocusChanged(true) }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
        click()
        await { attempts.get() == 2 && forwarded.get() == 3 }
        assertTrue("SDK action context must contain only an ephemeral random nonce", contextValid.get())
        assertEquals("replaying the first event must not execute while the next click is pending", 1, attemptsAfterReplay.get())
        assertEquals("a replay of the first event must not run or consume the second", 2, attempts.get())
    }
    @Test fun notificationDenialShowsStatusBelowItsButtonWithoutAnAppError() {
        open()
        click()
        await { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        compose.runOnUiThread {
            @Suppress("DEPRECATION")
            activity.onRequestPermissionsResult(request.requestCode,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        }
        await { compose.onAllNodes(hasTestTag("notification-permission-result")).fetchSemanticsNodes().size == 1 }
        val result = compose.onNodeWithTag("notification-permission-result").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= node().fetchSemanticsNode().boundsInWindow.bottom)
        assertEquals(0, errorCount())
    }

    @Test fun realRegistryKeepsLateSettingsResultsBoundToTheirOriginalAttempt() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        open(useRealRegistry = true)
        click()
        var firstCode = -1
        await {
            shadowOf(activity).nextStartedActivityForResult?.let { firstCode = it.requestCode }
            firstCode != -1
        }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false).windowFocusChanged(true) }
        click()
        var secondCode = -1
        await {
            shadowOf(activity).nextStartedActivityForResult?.let { secondCode = it.requestCode }
            secondCode != -1
        }
        assertNotEquals("settings attempts need distinct registry request codes", firstCode, secondCode)
        compose.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(firstCode, android.app.Activity.RESULT_CANCELED, null))
        }
        click()
        await { errorCount() == 1 }
        assertNull("a late old result must not allow a third launch", shadowOf(activity).nextStartedActivityForResult)
        compose.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(secondCode, android.app.Activity.RESULT_CANCELED, null))
        }
        click()
        var thirdStarted = false
        await {
            if (shadowOf(activity).nextStartedActivityForResult != null) thirdStarted = true
            thirdStarted
        }
    }

    @Test fun settingsResultWithoutResumeReleasesBusyAndDoesNotInventAChange() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val callbacks = mutableListOf<() -> Unit>()
        open { host -> host.launchAppPermissionSettings = { _, returned -> callbacks += returned } }
        click()
        await { callbacks.size == 1 }
        click()
        await { errorCount() == 1 }
        compose.runOnUiThread { callbacks[0]() }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasTestTag("notification-permission-result")).fetchSemanticsNodes().isEmpty())
        click()
        await { callbacks.size == 2 }
    }

    @Test fun splitScreenFocusReturnRetiresOnlyItsOwnSettingsTicket() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val callbacks = mutableListOf<() -> Unit>()
        open { host -> host.launchAppPermissionSettings = { _, returned -> callbacks += returned } }
        click()
        await { callbacks.size == 1 }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false).windowFocusChanged(true) }
        await { activity.hasWindowFocus() }
        click()
        await { callbacks.size == 2 }
        compose.runOnUiThread { callbacks[0]() }
        click()
        await { errorCount() == 1 }
        assertEquals("the late first return must not free the second ticket", 2, callbacks.size)
        compose.runOnUiThread { callbacks[1]() }
        click()
        await { callbacks.size == 3 }
    }

    @Test fun settingsReturnRefreshesOtherPermissionsWithoutAttributingThemToThisButton() {
        BrowserCarPlaySettings.setDisabled(app, false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        val callbacks = mutableListOf<() -> Unit>()
        open { host -> host.launchAppPermissionSettings = { _, returned -> callbacks += returned } }
        val summary = org.robolectric.util.ReflectionHelpers.getField<A2uiPermissionSummaryView>(activity, "permissionStatus")
        val previous = summary.text
        click()
        await { callbacks.size == 1 }
        compose.runOnUiThread {
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            callbacks[0]()
        }
        val page = org.robolectric.util.ReflectionHelpers.getField<BrowserPermissionsPage>(activity, "permissions")
        val missing = page.missingRuntimePermissions()
        assertTrue(missing.contains(Manifest.permission.RECORD_AUDIO))
        await { summary.text == activity.getString(R.string.onboarding_permissions_missing, missing.size) }
        assertNotEquals("the visible summary must reflect the changed microphone permission", previous, summary.text)
        assertTrue("notification did not change, so it must not get the microphone result",
            compose.onAllNodes(hasTestTag("notification-permission-result")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun settingsCallbackThenSynchronousThrowDoesNotStartFallbackOrReportFailure() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = AtomicInteger()
        open { host -> host.launchAppPermissionSettings = { _, returned ->
            attempts.incrementAndGet()
            returned()
            throw ActivityNotFoundException()
        } }
        click()
        await { attempts.get() == 1 }
        assertEquals(0, errorCount())
        click()
        await { attempts.get() == 2 }
        assertEquals(0, errorCount())
    }

    @Test fun settingsChangeResultAppearsUnderTheOriginatingButtonWithoutResume() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val callbacks = mutableListOf<() -> Unit>()
        open { host -> host.launchAppPermissionSettings = { _, returned -> callbacks += returned } }
        click()
        await { callbacks.size == 1 }
        compose.runOnUiThread {
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            callbacks[0]()
        }
        await { compose.onAllNodes(hasTestTag("notification-permission-result")).fetchSemanticsNodes().size == 1 }
        val result = compose.onNodeWithTag("notification-permission-result").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= node().fetchSemanticsNode().boundsInWindow.bottom)
    }

    @Test fun notificationSettingsInFlightDoesNotLaunchAgainAndExplainsWhy() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = AtomicInteger()
        open { host -> host.openPermissionSettings = { attempts.incrementAndGet() } }
        click()
        await { attempts.get() == 1 }
        click()
        await { errorCount() == 1 }
        assertEquals(1, attempts.get())
        assertTrue(compose.onNodeWithTag(errorTag).fetchSemanticsNode().boundsInWindow.top >= node().fetchSemanticsNode().boundsInWindow.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(R.string.first_use_permission_busy)), useUnmergedTree = true)
            .fetchSemanticsNodes().size)
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseNotificationLowApiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun android12HasNoNotificationRowOrMissingNotificationGroup() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("tiplay_first_use", 0).edit().clear().commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java)
        controller.get().scheduleOpenUpdateCheck = {}
        controller.setup()
        try {
            compose.runOnUiThread { controller.windowFocusChanged(true) }
            compose.waitForIdle()
            assertTrue(compose.onAllNodes(hasTestTag("onboarding-notification-action")).fetchSemanticsNodes().isEmpty())
            assertFalse(BrowserPermissionStatus.runtimeGroups(controller.get()).any {
                it.label == R.string.settings_permission_notifications
            })
            assertFalse(BrowserPermissionStatus.missingLabels(controller.get()).contains(R.string.settings_permission_notifications))
        } finally { controller.pause().stop().destroy() }
    }
}
