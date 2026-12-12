package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.shilapi.xcertplay.host.R
import java.util.UUID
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Actual SDK selection and real Compose input in a narrow focused Dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiCarBluetoothPickerViewportTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var picker: A2uiCarBluetoothPickerView
    private val selected = AtomicInteger()
    private val entered = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private var gate = false
    private val optionIds = List(14) { UUID.randomUUID().toString() }

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }

    @After fun cleanup() {
        release.complete(Unit)
        if (::picker.isInitialized) compose.runOnUiThread { picker.dispose() }
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }

    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }

    private fun processor(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
        val delayed = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (gate && action is A2uiEventAction && entered.complete(Unit)) return withContext(NonCancellable) {
                    release.await()
                    interceptor.onInterceptAction(action)
                }
                return interceptor.onInterceptAction(action)
            }
        }
        return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delayed))
    }

    private val scrollViewport = SemanticsMatcher("one vertically scrollable picker viewport") { node ->
        node.config.contains(SemanticsActions.ScrollBy) &&
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange)
    }

    private fun rowTag(id: String) = "car-bluetooth-picker-option:$id"
    private fun feedbackTag(id: String) = "car-bluetooth-picker-option-feedback:$id"
    private fun viewportBounds() = compose.onNode(scrollViewport).fetchSemanticsNode().boundsInWindow
    private fun rowBounds(id: String) = compose.onNodeWithTag(rowTag(id)).fetchSemanticsNode().boundsInWindow
    private fun scrollPosition(): Float = compose.onNode(scrollViewport).fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].value()
    private fun maximumScroll(): Float = compose.onNode(scrollViewport).fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    private fun open() {
        picker = A2uiCarBluetoothPickerView(activity, processorFactory = ::processor)
        compose.runOnUiThread { activity.setContentView(picker.view); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && picker.view.isAttachedToWindow }
        val initial = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        val options = optionIds.mapIndexed { index, id -> CarBluetoothOption(id, "Synthetic car ${index + 1}") }
        compose.runOnUiThread {
            assertTrue(picker.open(options, selectedId = null, allowClear = false,
                onSelected = { id -> selected.incrementAndGet(); picker.reportSelectionFailure(id, R.string.settings_car_bluetooth_pair_first) },
                onClear = {}, onSettings = {}, onCancelled = {}, onDismissed = {}))
        }
        await { compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size == 1 &&
            ShadowDialog.getShownDialogs().count { it.isShowing && it !in initial } == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in initial }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && compose.onAllNodes(scrollViewport).fetchSemanticsNodes().size == 1 &&
            compose.onAllNodes(hasTestTag(rowTag(optionIds.last()))).fetchSemanticsNodes().size == 1 }
    }

    private fun scrollToLastWithGeometryControls() {
        val viewportBefore = viewportBounds()
        val firstBefore = rowBounds(optionIds.first())
        val initialScroll = scrollPosition()
        val initialMaximum = maximumScroll()
        assertTrue("The initial viewport must show the first row", firstBefore.top >= viewportBefore.top && firstBefore.bottom <= viewportBefore.bottom)
        assertTrue("The list must genuinely have content below the viewport", initialMaximum > initialScroll + 1f)
        compose.onNodeWithTag(rowTag(optionIds.last())).performScrollTo()
        val viewportAfter = viewportBounds()
        val firstAfter = rowBounds(optionIds.first())
        val lastAfter = rowBounds(optionIds.last())
        assertTrue("The list must actually scroll rather than merely expose a semantic node", scrollPosition() > initialScroll + 1f)
        assertEquals("The viewport must actually be at its bottom", maximumScroll(), scrollPosition(), 1f)
        assertTrue("The first row must leave its original visible position", firstAfter.top < firstBefore.top)
        assertTrue("The last action must genuinely be visible before the click", lastAfter.top >= viewportAfter.top && lastAfter.bottom <= viewportAfter.bottom)
    }

    @Test fun clippedLastFailureCanBeReachedByAnActualUserSwipe() {
        open()
        scrollToLastWithGeometryControls()
        val last = optionIds.last()
        compose.onNodeWithTag(rowTag(last)).performClick()
        await { selected.get() == 1 && compose.onAllNodes(hasTestTag(feedbackTag(last))).fetchSemanticsNodes().size == 1 }
        val before = scrollPosition()
        assertTrue("The result must extend the actual scroll range", maximumScroll() > before + 1f)
        val feedbackBefore = compose.onNodeWithTag(feedbackTag(last)).fetchSemanticsNode()
        assertTrue("The actual result remains attached before the gesture", feedbackBefore.layoutInfo.isAttached)
        compose.onNode(scrollViewport).performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * 0.40f))
            up()
        }
        assertTrue("The user's swipe must actually move towards the result", scrollPosition() > before + 1f)
        val viewport = viewportBounds()
        val row = rowBounds(last)
        val feedback = compose.onNodeWithTag(feedbackTag(last)).fetchSemanticsNode()
        assertTrue("The originating row remains fully in the viewport", row.top >= viewport.top && row.bottom <= viewport.bottom)
        assertTrue("The result is below its own initiating row", feedback.boundsInWindow.top >= row.bottom)
        assertTrue("The complete result is reachable in the viewport",
            feedback.boundsInWindow.top >= viewport.top && feedback.boundsInWindow.bottom <= viewport.bottom &&
                feedback.boundsInWindow.height >= feedback.size.height.toFloat())
        assertEquals("A user swipe must not repeat the selection", 1, selected.get())
    }

    @Test fun lateFailureDoesNotUndoAnActualUserSwipe() {
        gate = true
        open()
        scrollToLastWithGeometryControls()
        val last = optionIds.last()
        compose.onNodeWithTag(rowTag(last)).performClick()
        await { entered.isCompleted }
        assertEquals("The actual SDK action must still be held", 0, selected.get())
        val before = scrollPosition()
        val viewportBeforeSwipe = viewportBounds()
        val lastBeforeSwipe = rowBounds(last)
        assertTrue("The selected row must start inside the actual viewport", lastBeforeSwipe.bottom <= viewportBeforeSwipe.bottom)
        compose.onNode(scrollViewport).performTouchInput {
            down(center)
            moveBy(Offset(0f, height * 0.40f))
            up()
        }
        val afterSwipe = scrollPosition()
        val viewportAfterSwipe = viewportBounds()
        assertEquals("The same viewport must still be laid out", viewportBeforeSwipe.top, viewportAfterSwipe.top, 1f)
        assertTrue("The user's actual swipe must move the list before the late result", afterSwipe < before - 1f)
        assertEquals(0, selected.get())
        release.complete(Unit)
        await { selected.get() == 1 && compose.onAllNodes(hasTestTag(feedbackTag(last))).fetchSemanticsNodes().size == 1 }
        val afterResult = scrollPosition()
        val viewportAfterResult = viewportBounds()
        assertEquals("The result must not change which viewport is measured", viewportAfterSwipe.height, viewportAfterResult.height, 1f)
        assertEquals("A late result must not scroll back over the user's gesture", afterSwipe, afterResult, 1f)
    }
}
