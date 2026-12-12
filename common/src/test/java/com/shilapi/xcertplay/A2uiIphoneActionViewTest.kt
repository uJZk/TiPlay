package com.shilapi.xcertplay

import android.os.Looper
import android.content.res.Configuration
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowWindowManagerGlobal
import org.robolectric.util.ReflectionHelpers

/** Isolated real A2UI surface, mounted in a resumed and focused Android Activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiIphoneActionViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var controller: ActivityController<ComponentActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private lateinit var action: A2uiIphoneActionView
    private lateinit var scroll: ScrollView
    private lateinit var other: Button
    private val choices = AtomicInteger()
    private var previousTouchMode: Boolean? = null

    @After fun cleanup() {
        compose.runOnUiThread {
            if (::action.isInitialized) action.dispose()
            previousTouchMode?.let { original ->
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, original))
            }
            controller?.let { c -> if (!c.get().isDestroyed) {
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
            } }
        }
    }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private fun open(factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        val chosenFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        action = A2uiIphoneActionView(activity, onChoose = { choices.incrementAndGet() }, processorFactory = chosenFactory)
        scroll = ScrollView(activity)
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        other = Button(activity).apply { text = "Other action"; isFocusableInTouchMode = true }
        column.addView(action.view, LinearLayout.LayoutParams(-1, -2))
        column.addView(other, LinearLayout.LayoutParams(-1, -2))
        column.addView(Space(activity), LinearLayout.LayoutParams(1, 1600))
        scroll.addView(column)
        compose.runOnUiThread {
            activity.setContentView(scroll)
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
    }
    private fun focusedButton() {
        await { action.view.isAttachedToWindow && action.view.height > 0 && count("iphone_choose_action") == 1 }
        compose.runOnUiThread {
            previousTouchMode = activity.window.decorView.isInTouchMode
            ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
            val composeHost = descendants(action.view).filterIsInstance<ComposeView>().first()
            assertTrue("The real Android Compose host must accept focus", composeHost.requestFocusFromTouch())
            assertTrue(composeHost.hasFocus())
        }
        compose.onNodeWithTag("iphone_choose_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
    }
    private fun expected(name: String?) = " · " + (name ?: activity.getString(R.string.setup_iphone_none))
    private fun withoutBidiControls(value: String) = value.filterNot {
        it == '\u061c' || it == '\u200e' || it == '\u200f' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }
    private fun awaitState(name: String?) {
        val text = expected(name)
        await {
            val nodes = compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes()
            val states = compose.onAllNodes(hasTestTag("iphone_selected_status"), useUnmergedTree = true).fetchSemanticsNodes()
            nodes.size == 1 && states.size == 1 && states.single().config.contains(SemanticsProperties.Text) &&
                withoutBidiControls(states.single().config[SemanticsProperties.Text].joinToString("") { it.text }) == text &&
                nodes.single().config.contains(SemanticsProperties.Text) &&
                withoutBidiControls(nodes.single().config[SemanticsProperties.Text].joinToString("") { it.text }) ==
                    activity.getString(R.string.choose_iphone) + text &&
                !nodes.single().config.contains(SemanticsProperties.StateDescription)
        }
    }
    private class HoldFirst {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await(); handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }
    @Test fun fixedActionExposesTitleAndValueInOneAccessibleButton() {
        open(); awaitState(null)
        val initial = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
        assertEquals(Role.Button, initial.config[SemanticsProperties.Role])
        compose.onNodeWithTag("iphone_choose_action").assertTextEquals(activity.getString(R.string.choose_iphone), expected(null))
        compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = false) }
        awaitState("Test phone A")
        val updated = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
        assertEquals(initial.id, updated.id)
        assertEquals(Role.Button, updated.config[SemanticsProperties.Role])
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun narrowRtlLargeTextDisplaysCompleteSelectedState() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val original = Configuration(app.resources.configuration)
        val metrics = app.resources.displayMetrics
        val scaled = metrics.scaledDensity
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(original).apply { fontScale = 1.5f }, metrics)
        metrics.scaledDensity = metrics.density * 1.5f
        try {
            open()
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            assertEquals(1.5f, activity.resources.configuration.fontScale, 0.001f)
            val syntheticName = "A deliberately long synthetic device name for wrapping across lines"
            compose.runOnUiThread { action.updateSelection(syntheticName, selectionChanged = true) }
            awaitState(syntheticName)
            val status = compose.onAllNodes(hasTestTag("iphone_selected_status"), useUnmergedTree = true)
                .fetchSemanticsNodes().single()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(status.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue("Fixture must exercise wrapped text", layout.lineCount > 1)
            assertFalse("The complete status must fit", layout.hasVisualOverflow)
            assertTrue("No status line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
            assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
        } finally {
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(original, metrics)
            metrics.scaledDensity = scaled
        }
    }
    @Test fun consecutiveUpdatesWithoutRecompositionShowOnlyLatestAndPreserveKeyboardFocus() {
        open(); focusedButton(); awaitState(null)
        val original = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
        compose.runOnUiThread {
            action.updateSelection("Test phone A", selectionChanged = false)
            action.updateSelection("Test phone B", selectionChanged = false)
        }
        awaitState("Test phone B")
        assertEquals(original, compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id)
        compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
    }
    @Test fun hiddenSelectionUpdatesAppearWhenSurfaceReturns() {
        open(); awaitState(null)
        compose.runOnUiThread {
            action.view.visibility = View.GONE
            action.updateSelection("Test phone A", selectionChanged = false)
            action.updateSelection("Test phone B", selectionChanged = false)
            action.view.visibility = View.VISIBLE
        }
        awaitState("Test phone B")
        compose.onNodeWithTag("iphone_choose_action").performClick(); await { choices.get() == 1 }
    }
    @Test fun ordinaryRelayoutWithoutHidingDoesNotRetireHeldEvent() {
        val gate = HoldFirst(); open(factory = gate::create)
        var listener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null
        try {
            focusedButton()
            val original = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            compose.onNodeWithTag("iphone_choose_action").performClick(); await { gate.entered.isCompleted }
            val layoutHappened = AtomicBoolean(false)
            compose.runOnUiThread {
                val observer = android.view.ViewTreeObserver.OnGlobalLayoutListener { layoutHappened.set(true) }
                listener = observer
                scroll.viewTreeObserver.addOnGlobalLayoutListener(observer)
                scroll.requestLayout()
            }
            await { layoutHappened.get() }
            assertTrue(scroll.isShown)
            assertEquals(original, compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id)
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            gate.release.complete(Unit); await { gate.processed.get() == 1 && choices.get() == 1 }
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread { listener?.let { if (scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnGlobalLayoutListener(it) } }
        }
    }
    @Test fun ancestorHiddenAndShownInOneTurnRetiresHeldEventWithoutStateChange() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            awaitState(null)
            val previousNode = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            compose.onNodeWithTag("iphone_choose_action").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { scroll.visibility = View.GONE; scroll.visibility = View.VISIBLE }
            await {
                val nodes = compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes()
                scroll.isShown && nodes.size == 1 && nodes.single().id != previousNode && nodes.none { it.id == previousNode }
            }
            awaitState(null)
            assertEquals("Held old event cannot execute before release", 0, choices.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals("Hidden-period action must not run after reappearance", 0, choices.get())
            compose.onNodeWithTag("iphone_choose_action").performClick()
            await { gate.processed.get() >= 2 && choices.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun changedSelectionRejectsHeldEventAndLaterClickKeepsFocus() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            focusedButton(); awaitState(null)
            val original = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            compose.onNodeWithTag("iphone_choose_action").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = true) }
            awaitState("Test phone A")
            assertEquals(original, compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id)
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(0, choices.get())
            compose.onNodeWithTag("iphone_choose_action").performClick()
            await { gate.processed.get() >= 2 && choices.get() == 1 }
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
        } finally { gate.release.complete(Unit) }
    }
    @Test fun sameDisplayedNameWithIdentityAbaRejectsHeldEvent() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = true) }
            awaitState("Test phone A")
            compose.onNodeWithTag("iphone_choose_action").performClick(); await { gate.entered.isCompleted }
            // The host observed two underlying identity changes while the displayed name stayed equal.
            compose.runOnUiThread {
                action.updateSelection("Test phone A", selectionChanged = true)
                action.updateSelection("Test phone A", selectionChanged = true)
            }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(0, choices.get())
            compose.onNodeWithTag("iphone_choose_action").performClick(); await { choices.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun sameSelectionWithoutIdentityChangeKeepsHeldEventValid() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = true) }
            awaitState("Test phone A")
            compose.onNodeWithTag("iphone_choose_action").performClick(); await { gate.entered.isCompleted }
            compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = false) }
            gate.release.complete(Unit); await { gate.processed.get() == 1 && choices.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun changedSelectionDoesNotStealFocusOrUndoRealUserScroll() {
        open(); focusedButton()
        compose.runOnUiThread { assertTrue(other.requestFocus()) }
        await { other.hasFocus() }
        val before = scroll.scrollY
        compose.runOnUiThread {
            val position = IntArray(2).also(scroll::getLocationInWindow)
            val x = position[0] + scroll.width / 2f
            val start = position[1] + scroll.height * 0.8f
            val end = position[1] + scroll.height * 0.2f
            val down = SystemClock.uptimeMillis()
            fun send(kind: Int, elapsed: Long, y: Float) {
                val event = MotionEvent.obtain(down, down + elapsed, kind, x, y, 0)
                try { activity.window.decorView.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 0, start)
            send(MotionEvent.ACTION_MOVE, 200, start + (end - start) * .35f)
            send(MotionEvent.ACTION_MOVE, 400, end)
            send(MotionEvent.ACTION_MOVE, 1000, end)
            send(MotionEvent.ACTION_UP, 1100, end)
        }
        await { scroll.scrollY != before }
        val userScroll = scroll.scrollY
        compose.runOnUiThread { action.updateSelection("Test phone A", selectionChanged = true) }
        awaitState("Test phone A")
        assertTrue("The explicitly chosen focus owner must remain focused", other.hasFocus())
        assertEquals("The user viewport must not be moved", userScroll, scroll.scrollY)
    }
}
