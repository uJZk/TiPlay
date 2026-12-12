package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewParent
import android.widget.ScrollView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.util.ReflectionHelpers

/** The installed hook captures the production feedback helper's actual posted reveal Runnable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationWheelViewportTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: ActivityController<FirstUseActivity>
    private val activity get() = controller.get()
    private lateinit var scroll: ScrollView
    private lateinit var row: View
    private val reveals = CopyOnWriteArrayList<Runnable>()
    private val attempts = AtomicInteger()
    private val correctOrder = AtomicBoolean(true)
    private var initialButtonId = -1
    private var initialWindowToken: android.os.IBinder? = null
    private val tag = "onboarding-notification-action"
    private val errorTag = "notification-permission-error"

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).apply {
            get().scheduleOpenUpdateCheck = {}
            get().launchAppPermissionSettings = { intent, _ -> get().openPermissionSettings(intent) }
            get().openPermissionSettings = { intent ->
                val n = attempts.incrementAndGet()
                if (!((n == 1 && intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) ||
                        (n == 2 && intent.action == Settings.ACTION_SETTINGS))) correctOrder.set(false)
                throw ActivityNotFoundException()
            }
        }.setup().visible()
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await { activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus() && count(tag) == 1 }
        row = requireNotNull(activity.window.decorView.findViewWithTag("notification_permission_row"))
        scroll = requireNotNull(scrollAncestor(row))
        assertTrue("The actual first-use viewport must be revision-tracked", scroll is FirstUseScrollView)
        val page = requireNotNull(ReflectionHelpers.getField<BrowserPermissionsPage?>(activity, "permissions"))
        val control = requireNotNull(ReflectionHelpers.getField<A2uiNotificationPermissionView?>(page, "notificationControl"))
        val inline = ReflectionHelpers.getField<LocalInlineFeedback>(control, "inline")
        val hold: (View, Runnable) -> Unit = { _, task -> reveals.add(task) }
        ReflectionHelpers.setField(inline, "postReveal", hold)
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 && scroll.height > 0 }
        compose.runOnUiThread {
            val rect = Rect(0, 0, row.width, row.height)
            scroll.offsetDescendantRectToMyCoords(row, rect)
            scroll.scrollTo(0, (rect.bottom - scroll.height + scroll.paddingBottom).coerceAtLeast(0))
        }
        compose.waitForIdle()
        assertViewportNotClipped()
        val before = scroll.scrollY
        assertTrue("The actual viewport must have a nonzero scroll position", before > 0)
        val trigger = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        initialButtonId = trigger.id
        initialWindowToken = requireNotNull(activity.window.decorView.windowToken)
        val viewport = bounds()
        assertTrue("The actual trigger must be fully visible at the viewport bottom", trigger.positionInWindow.x >= viewport.left - 1f &&
            trigger.positionInWindow.x + trigger.size.width <= viewport.right + 1f && trigger.positionInWindow.y >= viewport.top - 1f &&
            trigger.positionInWindow.y + trigger.size.height <= viewport.bottom + 1f &&
            kotlin.math.abs(trigger.positionInWindow.y + trigger.size.height - viewport.bottom) <= 3f * app.resources.displayMetrics.density)
    }

    @After fun cleanup() {
        if (::controller.isInitialized && !activity.isDestroyed) compose.runOnUiThread {
            controller.pause().stop().destroy()
            reveals.forEach(Runnable::run)
            reveals.clear()
        }
    }

    private fun scrollAncestor(view: View): ScrollView? {
        var current: ViewParent? = view.parent
        while (current != null) {
            if (current is ScrollView) return current
            current = current.parent
        }
        return null
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle(); condition()
    }
    private fun count(name: String) = compose.onAllNodes(hasTestTag(name), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun bounds(): Rect {
        val p = IntArray(2); scroll.getLocationInWindow(p)
        return Rect(p[0] + scroll.paddingLeft, p[1] + scroll.paddingTop,
            p[0] + scroll.width - scroll.paddingRight, p[1] + scroll.height - scroll.paddingBottom)
    }
    private fun assertViewportNotClipped() {
        val viewport = bounds()
        var visible = false
        var contains = false
        compose.runOnUiThread {
            val global = Rect()
            visible = scroll.getGlobalVisibleRect(global)
            val screen = IntArray(2); val window = IntArray(2)
            activity.window.decorView.getLocationOnScreen(screen)
            activity.window.decorView.getLocationInWindow(window)
            global.offset(window[0] - screen[0], window[1] - screen[1])
            contains = global.contains(viewport)
        }
        assertTrue("The actual scroll viewport must have a global visible rect", visible)
        assertTrue("Ancestor and system clipping must not cut the measured viewport", contains)
    }
    private fun triggerAndHold() {
        assertEquals(0, attempts.get())
        compose.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        var observedAttempts = -1
        var observedErrors = -1
        var observedReveals = -1
        try {
            await {
                observedAttempts = attempts.get()
                observedAttempts == 2 && count(errorTag).also { observedErrors = it } == 1 &&
                    reveals.size.also { observedReveals = it } == 1
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Settings failure readiness: attempts=$observedAttempts, " +
                "errors=$observedErrors, reveals=$observedReveals (-1 means not reached)", failure)
        }
        assertEquals("Both system settings attempts must fail before feedback", 2, attempts.get())
        assertTrue("App details must be tried before system settings", correctOrder.get())
        assertLiveAndClipped()
    }
    private fun assertLiveAndClipped() {
        assertViewportNotClipped()
        assertTrue("The real notification row must remain attached, shown and focused", row.isAttachedToWindow && row.isShown &&
            row.hasWindowFocus() && activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
        val trigger = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(errorTag, useUnmergedTree = true).fetchSemanticsNode()
        val viewport = bounds()
        assertTrue("The same actual button and Activity window must remain", trigger.id == initialButtonId &&
            initialWindowToken != null && row.windowToken == initialWindowToken && scroll.windowToken == initialWindowToken &&
            activity.window.decorView.windowToken == initialWindowToken)
        assertTrue("Actual trigger must remain fully in the real viewport", trigger.positionInWindow.x >= viewport.left - 1f &&
            trigger.positionInWindow.x + trigger.size.width <= viewport.right + 1f && trigger.positionInWindow.y >= viewport.top - 1f &&
            trigger.positionInWindow.y + trigger.size.height <= viewport.bottom + 1f)
        assertTrue("The feedback must follow its own button", feedback.positionInWindow.y >= trigger.positionInWindow.y + trigger.size.height - 1f)
        assertTrue("Feedback must be genuinely clipped before reveal", feedback.positionInWindow.y + feedback.size.height > viewport.bottom + 1f)
    }
    private fun releaseReveal() {
        assertEquals("The hook must hold exactly the real pending reveal", 1, reveals.size)
        val task = reveals.removeAt(0)
        compose.runOnUiThread { task.run() }
        compose.waitForIdle()
        val trigger = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        assertTrue("The same button and Activity window must remain after release", trigger.id == initialButtonId &&
            row.isAttachedToWindow && row.windowToken == initialWindowToken && scroll.windowToken == initialWindowToken &&
            activity.window.decorView.windowToken == initialWindowToken)
    }
    private fun fullyVisible() {
        val trigger = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(errorTag, useUnmergedTree = true).fetchSemanticsNode()
        assertViewportNotClipped()
        val viewport = bounds()
        compose.onNodeWithTag(errorTag, useUnmergedTree = true).assertIsDisplayed()
        assertTrue("Trigger must remain fully visible after reveal", trigger.positionInWindow.x >= viewport.left - 1f &&
            trigger.positionInWindow.x + trigger.size.width <= viewport.right + 1f && trigger.positionInWindow.y >= viewport.top - 1f &&
            trigger.positionInWindow.y + trigger.size.height <= viewport.bottom + 1f)
        assertTrue("Feedback must remain below its actual button", feedback.positionInWindow.y >= trigger.positionInWindow.y + trigger.size.height - 1f)
        assertTrue("Feedback must be fully visible", feedback.positionInWindow.y >= viewport.top - 1f &&
            feedback.positionInWindow.y + feedback.size.height <= viewport.bottom + 1f &&
            feedback.positionInWindow.x >= viewport.left - 1f && feedback.positionInWindow.x + feedback.size.width <= viewport.right + 1f)
    }
    private fun point(): Pair<Float, Float> {
        val s = IntArray(2); val d = IntArray(2)
        scroll.getLocationInWindow(s); activity.window.decorView.getLocationInWindow(d)
        return (s[0] - d[0] + scroll.width / 2f) to (s[1] - d[1] + scroll.height / 3f)
    }
    private fun wheel(axis: Float): Boolean {
        val (x, y) = point(); val t = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, axis) }
        val event = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1, arrayOf(props), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        return try { activity.window.decorView.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }
    private fun drag(delta: Float) {
        val (x, y) = point(); val t = SystemClock.uptimeMillis(); val decor = activity.window.decorView
        fun send(action: Int, time: Long, atY: Float): Boolean {
            val event = MotionEvent.obtain(t, time, action, x, atY, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { decor.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        assertTrue("Touch must enter the actual window", send(MotionEvent.ACTION_DOWN, t, y))
        assertTrue("The actual window must accept the first touch MOVE", send(MotionEvent.ACTION_MOVE, t + 200, y + delta * .5f))
        // ViewGroup can return false for the MOVE that cancels its child while
        // intercepting; the next MOVE and the resulting scroll prove handoff.
        send(MotionEvent.ACTION_MOVE, t + 600, y + delta)
        assertTrue("The actual window must accept touch movement after interception", send(MotionEvent.ACTION_MOVE, t + 1100, y + delta * 1.25f))
        assertTrue("The actual window must accept touch UP", send(MotionEvent.ACTION_UP, t + 1300, y + delta * 1.25f))
    }

    @Test fun noLaterUserScrollRevealsFeedbackBelowActualButton() {
        val before = scroll.scrollY
        triggerAndHold()
        assertEquals("Held reveal must not have scrolled", before, scroll.scrollY)
        releaseReveal()
        await { scroll.scrollY > before }
        fullyVisible()
    }
    @Test fun actualWheelMovementMustNotBeUndone() {
        triggerAndHold()
        val before = scroll.scrollY
        var accepted = false
        compose.runOnUiThread { accepted = wheel(-0.25f) }
        assertTrue("Wheel must be accepted by the actual window", accepted)
        await { scroll.scrollY != before }
        val moved = scroll.scrollY
        assertLiveAndClipped()
        releaseReveal()
        assertEquals("Reveal must preserve actual user wheel position", moved, scroll.scrollY)
    }
    @Test fun actualTouchMovementMustNotBeUndone() {
        triggerAndHold()
        val before = scroll.scrollY
        val tracked = scroll as FirstUseScrollView
        val revision = tracked.scrollRevision
        assertTrue("The actual viewport must be scrollable in the gesture direction", scroll.canScrollVertically(1))
        compose.runOnUiThread { drag(-32 * app.resources.displayMetrics.density) }
        await { scroll.scrollY != before }
        val moved = scroll.scrollY
        assertTrue("The real touch movement must advance the viewport revision", tracked.scrollRevision > revision)
        assertLiveAndClipped()
        releaseReveal()
        assertEquals("Reveal must preserve actual user touch position", moved, scroll.scrollY)
    }
    @Test fun observedSameTurnWheelAbaMustNotBeUndone() {
        triggerAndHold()
        val before = scroll.scrollY
        var firstAccepted = false; var secondAccepted = false
        var moved = before; var returned = before
        val tracked = scroll as FirstUseScrollView
        val initialRevision = tracked.scrollRevision
        var movedRevision = initialRevision; var returnedRevision = initialRevision
        compose.runOnUiThread {
            firstAccepted = wheel(1f); moved = scroll.scrollY; movedRevision = tracked.scrollRevision
            secondAccepted = wheel(-1f); returned = scroll.scrollY; returnedRevision = tracked.scrollRevision
        }
        assertTrue("Both actual movements must synchronously advance the viewport revision",
            movedRevision > initialRevision && returnedRevision > movedRevision)
        assertTrue("Both wheel events must enter the actual window", firstAccepted && secondAccepted)
        assertTrue("The first wheel must actually move the ScrollView", moved != before)
        assertEquals("The second wheel must return the ScrollView to its original position", before, returned)
        assertLiveAndClipped()
        releaseReveal()
        assertEquals("Observed user wheel A-to-B-to-A must not be undone", before, scroll.scrollY)
    }

    @Test fun staleRevealAfterPauseAndResumeMustNotScroll() {
        triggerAndHold()
        assertEquals(1, reveals.size)
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            controller.pause().resume()
            controller.windowFocusChanged(true)
        }
        await { activity.hasWindowFocus() && row.isAttachedToWindow && row.isShown && count(tag) == 1 && count(errorTag) == 0 }
        assertEquals("The original held task must survive solely in the test hook", 1, reveals.size)
        assertTrue("The original activity window must still be attached", row.windowToken == initialWindowToken &&
            scroll.windowToken == initialWindowToken && activity.window.decorView.windowToken == initialWindowToken)
        val before = scroll.scrollY
        val task = reveals.removeAt(0)
        compose.runOnUiThread { task.run() }
        compose.waitForIdle()
        assertEquals("A reveal from before pause must not move the resumed page", before, scroll.scrollY)
        assertEquals("A reveal from before pause must not restore its feedback", 0, count(errorTag))
        assertEquals("No new system settings action was requested", 2, attempts.get())
    }
}
