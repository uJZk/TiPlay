package com.shilapi.xcertplay

import android.app.Activity
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.text.TextLayoutResult
import com.shilapi.xcertplay.host.R
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Exercises the real SDK surface/interceptor with only synthetic local device labels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiLocalIphonePickerAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()
    private lateinit var picker: A2uiIphonePickerView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val inbound = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private val actions = CopyOnWriteArrayList<A2uiEventAction>()
    private val choices = CopyOnWriteArrayList<String>()
    private val subscribed = CompletableDeferred<Unit>()
    private val barrier = CompletableDeferred<Unit>()
    private val completed = AtomicInteger()
    private val cancelled = AtomicInteger()
    private val entered = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val secondEntered = CompletableDeferred<Unit>()
    private val secondRelease = CompletableDeferred<Unit>()
    private val gateSequence = AtomicInteger()
    private var gateFirst = false
    private var gateBoth = false
    private lateinit var actual: Processor
    private lateinit var handler: A2uiActionInterceptor

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }
    @After fun cleanup() {
        release.complete(Unit)
        secondRelease.complete(Unit)
        if (::picker.isInitialized) compose.runOnUiThread { picker.dispose() }
        scope.cancel()
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun processor(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
        handler = interceptor
        val spy = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction) actions.add(action)
                if (gateBoth) return withContext(NonCancellable) {
                    when (gateSequence.incrementAndGet()) {
                        1 -> { entered.complete(Unit); release.await() }
                        2 -> { secondEntered.complete(Unit); secondRelease.await() }
                    }
                    interceptor.onInterceptAction(action).also { completed.incrementAndGet() }
                }
                if (gateFirst && entered.complete(Unit)) return withContext(NonCancellable) {
                    release.await()
                    interceptor.onInterceptAction(action).also { completed.incrementAndGet() }
                }
                return interceptor.onInterceptAction(action).also { completed.incrementAndGet() }
            }
        }
        val processor = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
        actual = processor
        @Suppress("UNCHECKED_CAST")
        val events = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.onSubscription { subscribed.complete(Unit) }.collect {
                outbound.add(it)
                if (it is A2uiClientErrorMessage && it.code == "local_test_barrier") barrier.complete(Unit)
            }
        }
        return object : Processor by processor {
            override fun processMessage(message: A2uiServerToClientMessage) {
                inbound.add(message); processor.processMessage(message)
            }
        }
    }
    private fun attach() {
        picker = A2uiIphonePickerView(activity, processorFactory = ::processor)
        compose.runOnUiThread { activity.setContentView(picker.view); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && picker.view.isAttachedToWindow }
    }
    private fun open(options: List<IphoneDeviceOption>, selectedId: String? = null) {
        val existing = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.runOnUiThread {
            assertTrue(picker.open(options, selectedId = selectedId, onSelected = { choices.add(it) }, onSettings = {},
                onCancelled = { cancelled.incrementAndGet() }, onDismissed = {}))
        }
        await { compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size == 1 &&
            ShadowDialog.getShownDialogs().count { it.isShowing && it !in existing } == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in existing }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && options.all {
            compose.onAllNodes(hasTestTag("iphone-picker-option:${it.id}")).fetchSemanticsNodes().size == 1
        } }
    }
    private fun returnFocus() {
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
    }
    @Test fun realRadioSelectionUsesOpaqueLocalActionAndNoDeviceDataLeavesTheSdk() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val deviceName = "Synthetic private phone 328"
        val addressSuffix = "C7:91"
        attach()
        open(listOf(IphoneDeviceOption(first, "$deviceName · $addressSuffix"),
            IphoneDeviceOption(second, "$deviceName · D2:04")), selectedId = first)
        val firstRow = compose.onNodeWithTag("iphone-picker-option:$first").fetchSemanticsNode()
        val secondRow = compose.onNodeWithTag("iphone-picker-option:$second").fetchSemanticsNode()
        assertEquals(Role.RadioButton, firstRow.config[SemanticsProperties.Role])
        assertEquals(Role.RadioButton, secondRow.config[SemanticsProperties.Role])
        assertTrue(firstRow.config[SemanticsProperties.Selected])
        assertFalse(secondRow.config[SemanticsProperties.Selected])
        assertNotNull(secondRow.config[SemanticsActions.OnClick].action)
        assertTrue(secondRow.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        assertTrue("The SDK outbound subscription must be registered before the real click", subscribed.isCompleted)
        // A test-only error for a nonexistent surface exercises the real SDK outbound
        // channel. It is a positive observer control, not product or network traffic.
        actual.processError(A2uiClientErrorMessage("local_test_barrier", "unrelated-test-surface", "barrier", emptyMap()))
        await { barrier.isCompleted }
        assertEquals(1, outbound.size)
        val creates = inbound.filterIsInstance<A2uiCreateSurfaceMessage>()
        assertEquals(1, creates.size)
        assertFalse(creates.single().shouldSendDataModel)
        compose.onNodeWithTag("iphone-picker-option:$second").performClick()
        await { completed.get() == 1 && choices.size == 1 }
        assertEquals(second, choices.single())
        val action = actions.single()
        assertEquals("iphone-picker", action.surfaceId)
        assertEquals("root", action.componentId)
        assertEquals("select_iphone", action.eventName)
        assertEquals(setOf("option"), action.context.keys)
        assertEquals(second, action.context["option"])
        assertEquals("The intercepted local action must not produce outbound data", 1, outbound.size)
        val payloads = (inbound.map(Any::toString) + outbound.map(Any::toString))
        for (sensitive in listOf(deviceName, addressSuffix, first, second)) {
            assertFalse("Device names, identifiers and option tokens must remain out of SDK messages",
                payloads.any { it.contains(sensitive) })
        }
    }
    @Test fun malformedEventsAreRejectedAndARealChoiceStillWorks() {
        val valid = UUID.randomUUID().toString()
        attach(); open(listOf(IphoneDeviceOption(valid, "Synthetic phone")))
        val forged = UUID.randomUUID().toString()
        val invalid = listOf(
            A2uiEventAction("other", "root", 0, "select_iphone", mapOf("option" to valid)),
            A2uiEventAction("iphone-picker", "other", 0, "select_iphone", mapOf("option" to valid)),
            A2uiEventAction("iphone-picker", "root", 0, "other", mapOf("option" to valid)),
            A2uiEventAction("iphone-picker", "root", 0, "select_iphone", mapOf("option" to forged)),
            A2uiEventAction("iphone-picker", "root", 0, "select_iphone", mapOf("option" to valid, "extra" to true)),
            A2uiEventAction("iphone-picker", "root", 0, "select_iphone", mapOf("option" to 7)),
        )
        compose.runOnUiThread { invalid.forEach { assertNull(runBlocking { handler.onInterceptAction(it) }) } }
        assertTrue("Malformed events must not select anything", choices.isEmpty())
        assertEquals(1, compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size)
        compose.onNodeWithTag("iphone-picker-option:$valid").performClick()
        await { completed.get() == 1 && choices.size == 1 }
        assertEquals(valid, choices.single())
    }
    @Test fun cancelledHeldEventCannotSelectInTheReplacementSession() {
        gateFirst = true
        val old = UUID.randomUUID().toString()
        val next = UUID.randomUUID().toString()
        attach(); open(listOf(IphoneDeviceOption(old, "Synthetic phone")))
        compose.onNodeWithTag("iphone-picker-option:$old").performClick()
        await { entered.isCompleted }
        compose.onNodeWithTag("iphone-picker-cancel").performClick()
        await { cancelled.get() == 1 && compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().isEmpty() }
        returnFocus()
        open(listOf(IphoneDeviceOption(next, "Synthetic phone")))
        compose.onNodeWithTag("iphone-picker-option:$next").performClick()
        await { choices.size == 1 }
        assertEquals(next, choices.single())
        release.complete(Unit)
        await { completed.get() >= 2 }
        assertEquals("A retired session's late action must never select", listOf(next), choices.toList())
    }
    @Test fun oldEventCannotClearTheReplacementSessionsPendingSelection() {
        gateBoth = true
        val old = UUID.randomUUID().toString()
        val next = UUID.randomUUID().toString()
        attach(); open(listOf(IphoneDeviceOption(old, "Synthetic phone")))
        compose.onNodeWithTag("iphone-picker-option:$old").performClick()
        await { entered.isCompleted }
        compose.onNodeWithTag("iphone-picker-cancel").performClick()
        await { cancelled.get() == 1 && compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().isEmpty() }
        returnFocus()
        open(listOf(IphoneDeviceOption(next, "Synthetic phone")))
        compose.onNodeWithTag("iphone-picker-option:$next").performClick()
        await { secondEntered.isCompleted }

        release.complete(Unit)
        await { completed.get() == 1 }
        assertTrue("The new session must still expose its pending action as disabled",
            compose.onNodeWithTag("iphone-picker-option:$next").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertTrue("Releasing the old event must not select anything", choices.isEmpty())
        // Send an actual second touch to the disabled row, not a cached callback.
        compose.onNodeWithTag("iphone-picker-option:$next").performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("A disabled pending row must not dispatch a duplicate", 2, actions.size)

        secondRelease.complete(Unit)
        await { completed.get() == 2 && choices.size == 1 }
        assertEquals(listOf(next), choices.toList())
    }
    @Suppress("DEPRECATION")
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun rtlLargeTextLongMixedNameRemainsReadableAndLastRowReachable() {
        val resources = activity.resources
        val original = Configuration(resources.configuration)
        val metrics = resources.displayMetrics
        val previousScaledDensity = metrics.scaledDensity
        try {
            resources.updateConfiguration(Configuration(original).apply { fontScale = 1.5f }, metrics)
            metrics.scaledDensity = metrics.density * 1.5f
            assertEquals(View.LAYOUT_DIRECTION_RTL, resources.configuration.layoutDirection)
            assertEquals(1.5f, resources.configuration.fontScale, 0.001f)
            val longLabel = "هاتف أحمد (Desk-01 / 車) · B-2026 " + "اسم".repeat(14) + " · 11:22"
            val options = (0..7).map { index ->
                IphoneDeviceOption(UUID.randomUUID().toString(), if (index == 7) longLabel else "جهاز تجريبي $index · 11:22")
            }
            attach(); open(options, selectedId = options[2].id)
            val first = compose.onNodeWithTag("iphone-picker-option:${options[2].id}")
            assertEquals(Role.RadioButton, first.fetchSemanticsNode().config[SemanticsProperties.Role])
            assertTrue(first.fetchSemanticsNode().config[SemanticsProperties.Selected])
            val last = compose.onNodeWithTag("iphone-picker-option:${options.last().id}")
            last.performScrollTo().assertIsDisplayed().assertIsEnabled()
            val row = last.fetchSemanticsNode()
            assertEquals(Role.RadioButton, row.config[SemanticsProperties.Role])
            assertFalse(row.config[SemanticsProperties.Selected])
            assertNotNull(row.config[SemanticsActions.OnClick].action)
            assertTrue("The final device row must keep the minimum touch height", row.size.height >= (48 * metrics.density).toInt())
            val dialog = compose.onNodeWithTag("iphone-picker-dialog").fetchSemanticsNode().boundsInWindow
            val rowBounds = row.boundsInWindow
            assertTrue("The final row must be within the visible dialog viewport", rowBounds.left >= dialog.left &&
                rowBounds.right <= dialog.right && rowBounds.top >= dialog.top && rowBounds.bottom <= dialog.bottom)
            val text = compose.onNodeWithText(longLabel, useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(text.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertEquals(longLabel, layout.layoutInput.text.text)
            assertFalse("The device label must not overflow its laid out area", layout.hasVisualOverflow)
            assertTrue("The name must have real width and height", layout.size.width > 0 && layout.size.height > 0)
            assertTrue("The name must fit its assigned width", layout.size.width <= text.size.width)
            assertTrue("The name must not be ellipsized", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
            for (tag in listOf("iphone-picker-settings", "iphone-picker-cancel"))
                compose.onNodeWithTag(tag).assertIsDisplayed()
            last.performClick()
            await { choices.size == 1 }
            assertEquals(options.last().id, choices.single())
        } finally {
            resources.updateConfiguration(original, metrics)
            metrics.scaledDensity = previousScaledDensity
        }
    }
}
