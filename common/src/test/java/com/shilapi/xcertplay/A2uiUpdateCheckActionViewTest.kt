package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientEventMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiFunctionCallAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.annotation.Config

/** Component-level tests use synthetic callbacks only; no update worker or network is invoked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiUpdateCheckActionViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private var invocations = 0

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
    }

    @After fun cleanup() { activity.finish() }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun button(surface: A2uiUpdateCheckActionView): View? =
        surface.view.findViewWithTag("update_check_action")

    private fun awaitButton(surface: A2uiUpdateCheckActionView): View {
        await { button(surface)?.isAttachedToWindow == true }
        return requireNotNull(button(surface))
    }

    private fun click(surface: A2uiUpdateCheckActionView) {
        assertNotNull(button(surface))
        compose.onNodeWithTag("update_check_action").performClick()
    }

    private class Probe(
        private val holdFirst: Boolean = false,
        private val passBarrier: Boolean = false,
    ) {
        val actions = CopyOnWriteArrayList<A2uiUserAction>()
        val ready = CopyOnWriteArrayList<View>()
        val handlers = CopyOnWriteArrayList<A2uiActionInterceptor>()
        val processors = CopyOnWriteArrayList<Processor>()
        val created = AtomicInteger()
        val processed = AtomicInteger()
        val firstCaptured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            created.incrementAndGet()
            handlers.add(handler)
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    actions.add(action)
                    if (passBarrier && action is A2uiEventAction && action.eventName == "test_barrier") {
                        processed.incrementAndGet()
                        return action // Test-only positive control for the outbound subscriber.
                    }
                    if (holdFirst && firstCaptured.complete(Unit)) return withContext(NonCancellable) {
                        release.await()
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
                .also { processors.add(it) }
        }
    }

    private fun awaitReady(surface: A2uiUpdateCheckActionView, probe: Probe, minReady: Int = 1): View {
        // The production callback is posted only after the current binding is active.
        await {
            val control = button(surface)
            control?.isAttachedToWindow == true && probe.ready.size >= minReady && probe.ready.last() === control
        }
        return requireNotNull(button(surface))
    }

    /** Dispatches through the same live surface/processor without sending network traffic. */
    private fun inject(processor: Processor, event: String, context: Map<String, Any?> = emptyMap()) {
        val surface = processor.activeSurfaces.value.single()
        val dispatch = surface.javaClass.getMethod("dispatchAction", String::class.java, Map::class.java)
        val payload = mapOf("event" to mapOf("name" to event, "context" to context))
        compose.runOnIdle { dispatch.invoke(surface, "root", payload) }
    }

    @Test fun composeButtonDispatchesOneRealActionAndProvidesAccessibilityMetadata() {
        val probe = Probe()
        val ready = CopyOnWriteArrayList<View>()
        val onMain = AtomicInteger()
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true }, onAction = {
            if (Looper.myLooper() === Looper.getMainLooper()) onMain.incrementAndGet()
            invocations++
        }, onButtonReady = { ready.add(it); probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            val control = awaitReady(surface, probe)
            await { ready.isNotEmpty() && control.height > 0 }
            assertSame(control, ready.last())
            assertEquals("update_check_action", control.tag)
            compose.onNodeWithText(activity.getString(R.string.update_check)).assertExists()
            val node = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.config.contains(SemanticsActions.OnClick))
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            click(surface)
            await { probe.processed.get() == 1 && invocations == 1 }
            val event = probe.actions.single() as A2uiEventAction
            assertEquals("about-update-check", event.surfaceId)
            assertEquals("root", event.componentId)
            assertEquals("check_update", event.eventName)
            assertTrue(event.context.isEmpty())
            assertEquals(1, onMain.get())
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun whitelistAndRealProcessorRejectInvalidActionsAndNeverExportTheModel() {
        val probe = Probe(passBarrier = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitReady(surface, probe)
        val processor = probe.processors.single()
        val outboundMessages = CopyOnWriteArrayList<A2uiClientToServerMessage>()
        val registered = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            @Suppress("UNCHECKED_CAST")
            val outbound = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                outbound.onSubscription { registered.complete(Unit) }.collect { outboundMessages.add(it) }
            }
            assertTrue("subscription must be active before any event", registered.isCompleted)
            click(surface)
            await { probe.processed.get() == 1 && invocations == 1 }

            // Same actual actor accepts these synthetic protocol actions; neither may trigger the host.
            inject(processor, "other_action")
            inject(processor, "check_update", mapOf("unexpected" to "value"))
            // Test-only pass-through marker on the same actor proves the subscriber was live
            // and both previous events have finished before asserting no earlier outbound messages.
            inject(processor, "test_barrier")
            await { probe.processed.get() == 4 && outboundMessages.isNotEmpty() }
            assertEquals(1, invocations)
            assertEquals(1, outboundMessages.size)
            val barrier = outboundMessages.single() as A2uiClientEventMessage
            assertEquals("test_barrier", barrier.type)
            assertEquals("about-update-check", barrier.surfaceId)
            assertEquals("root", barrier.componentId)
            assertTrue(barrier.context.isEmpty())
            assertNull(barrier.clientDataModel)
            val actions = probe.actions.map { it as A2uiEventAction }
            assertEquals(listOf("check_update", "other_action", "check_update", "test_barrier"), actions.map { it.eventName })
            assertEquals(mapOf("unexpected" to "value"), actions[2].context)

            // An invalid surface or component cannot be sent by this surface; exercise the
            // production interceptor directly with those complete protocol objects.
            val invalid = listOf(
                A2uiEventAction("wrong-surface", "root", 1L, "check_update", emptyMap()),
                A2uiEventAction("about-update-check", "wrong-component", 2L, "check_update", emptyMap()),
                A2uiEventAction("about-update-check", "root", 3L, "other_action", emptyMap()),
                A2uiEventAction("about-update-check", "root", 4L, "check_update", mapOf("unexpected" to "value")),
                A2uiFunctionCallAction("about-update-check", "root", 5L, "check_update", emptyMap()),
            )
            val finished = AtomicInteger()
            val results = CopyOnWriteArrayList<A2uiUserAction?>()
            val worker = Thread {
                runBlocking {
                    invalid.forEach {
                        results.add(probe.handlers.single().onInterceptAction(it))
                        finished.incrementAndGet()
                    }
                }
            }
            worker.start()
            await { finished.get() == invalid.size }
            worker.join(5_000)
            assertTrue(results.all { it == null })
            assertEquals(1, invocations)
            assertEquals(1, outboundMessages.size)
        } finally {
            scope.cancel()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun delayedOldActionCannotFireAfterDetachAndReattachment() {
        val probe = Probe(holdFirst = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitReady(surface, probe)
            click(surface)
            await { probe.firstCaptured.isCompleted }
            compose.runOnIdle { activity.setContentView(TextView(activity)) }
            compose.runOnIdle { activity.setContentView(surface.view) }
            awaitReady(surface, probe, minReady = 2)
            await { probe.created.get() == 2 }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, invocations)
            click(surface)
            await { probe.processed.get() == 2 && invocations == 1 }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun queuedActionCannotCrossHiddenAndVisiblePeriods() {
        val probe = Probe(holdFirst = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitReady(surface, probe)
            click(surface)
            await { probe.firstCaptured.isCompleted }
            val beforeCreated = probe.created.get()
            val beforeReady = probe.ready.size
            compose.runOnIdle {
                surface.view.visibility = View.GONE
                surface.view.visibility = View.VISIBLE
            }
            await { probe.created.get() > beforeCreated && probe.ready.size > beforeReady }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, invocations)
            click(surface)
            await { probe.processed.get() == 2 && invocations == 1 }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun hiddenAncestorRejectsQueuedActionAndNewVisibleActionWorks() {
        val probe = Probe(holdFirst = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        val parent = android.widget.FrameLayout(activity).apply { addView(surface.view) }
        try {
            activity.setContentView(parent)
            awaitReady(surface, probe)
            click(surface)
            await { probe.firstCaptured.isCompleted }
            val beforeCreated = probe.created.get()
            val beforeReady = probe.ready.size
            compose.runOnIdle { parent.visibility = View.GONE; parent.visibility = View.VISIBLE }
            await { probe.created.get() > beforeCreated && probe.ready.size > beforeReady }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, invocations)
            click(surface)
            await { probe.processed.get() == 2 && invocations == 1 }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun disposedQueuedActionAndForcedReattachmentCannotRestartProcessor() {
        val probe = Probe(holdFirst = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitReady(surface, probe)
            click(surface)
            await { probe.firstCaptured.isCompleted }
            compose.runOnIdle { surface.dispose() }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, invocations)
            compose.runOnIdle {
                surface.view.visibility = View.VISIBLE
                activity.setContentView(surface.view)
                surface.composeView.createComposition()
            }
            compose.waitForIdle()
            assertEquals(1, probe.created.get())
            assertNull(button(surface))
            assertEquals(0, invocations)
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun gateIsRecheckedAfterActionWasQueued() {
        val allowed = AtomicBoolean(true)
        val probe = Probe(holdFirst = true)
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { allowed.get() },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitReady(surface, probe)
            click(surface)
            await { probe.firstCaptured.isCompleted }
            allowed.set(false)
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, invocations)
            allowed.set(true)
            click(surface)
            await { probe.processed.get() == 2 && invocations == 1 }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }
    @Test fun sameFrameClicksAreProcessedOnceEachWithoutHiddenNetworkWork() {
        val probe = Probe()
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitReady(surface, probe)
            val click = requireNotNull(compose.onNodeWithTag("update_check_action")
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnIdle { repeat(20) { assertTrue(click()) } }
            await { probe.processed.get() == 20 && invocations == 20 }
            assertEquals(20, probe.actions.size)
            compose.waitForIdle()
            assertEquals(20, invocations)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun terminalDisposeBeforeAttachmentNeverCreatesProcessor() {
        val probe = Probe()
        val surface = A2uiUpdateCheckActionView(activity, canInvoke = { true },
            onAction = { invocations++ }, onButtonReady = { probe.ready.add(it) }, processorFactory = probe::create)
        try {
            compose.runOnIdle {
                surface.dispose()
                surface.view.visibility = View.VISIBLE
                activity.setContentView(surface.view)
                surface.composeView.createComposition()
            }
            compose.waitForIdle()
            assertTrue(surface.composeView.hasComposition)
            assertEquals(0, probe.created.get())
            assertTrue(probe.actions.isEmpty())
            assertNull(button(surface))
            assertEquals(0, invocations)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

}
