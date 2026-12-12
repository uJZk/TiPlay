@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentState
import androidx.a2ui.compose.runtime.LocalA2uiReadinessEvaluator
import androidx.a2ui.compose.runtime.observeA2uiComponentState
import androidx.a2ui.compose.ui.asReadinessEvaluator
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiDataPath
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiClientEventMessage
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiBackButtonTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private var controllerReady = false
    private var navigations = 0
    private val probeScopes = CopyOnWriteArrayList<CoroutineScope>()
    private val label get() = activity.getString(R.string.back)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controllerReady = true
    }

    @After fun cleanup() {
        try {
            compose.runOnIdle {
                try {
                    if (controllerReady) {
                        // Force the attached Compose tree to detach before destroying the host.
                        activity.setContentView(TextView(activity))
                    }
                    if (::activity.isInitialized) activity.finish()
                } finally {
                    if (controllerReady) controller.pause().stop().destroy()
                }
            }
        } finally { probeScopes.forEach { it.cancel() } }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    // Read only booleans/counters; neither the model value nor payload is logged.
    // These JVM getters and fields are implementation details of the pinned alpha02.
    // An unavailable field is not evidence that a message was not processed.
    private fun surfaceDiagnostic(processor: Processor): String {
        val surfaces = processor.activeSurfaces.value.toList()
        val states = surfaces.map { surface ->
            val labelMatches = runCatching {
                val model = surface.javaClass.getMethod("getDataModel").invoke(surface)
                model.javaClass.getMethod("get", A2uiDataPath::class.java)
                    .invoke(model, A2uiDataPath("/label")) == label
            }.getOrNull()
            val recordsPresent = runCatching {
                val registry = surface.javaClass.getMethod("getComponentRegistry").invoke(surface)
                val recordsField = registry.javaClass.getDeclaredField("records").apply { isAccessible = true }
                val lockField = registry.javaClass.getDeclaredField("registryLock").apply { isAccessible = true }
                val records = recordsField.get(registry)
                val lock = lockField.get(registry) as ReentrantLock
                val get = records.javaClass.getMethod("get", Any::class.java)
                fun kind(record: Any?): String = when (record?.javaClass?.name) {
                    null -> "missing"
                    "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Valid" -> "valid"
                    "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Error" -> "error"
                    else -> "other"
                }
                if (!lock.tryLock()) null else try {
                    listOf(kind(get.invoke(records, "root")), kind(get.invoke(records, "label")))
                } finally { lock.unlock() }
            }.getOrNull()
            // Inspect only already-created SDK states. Calling registry.get() here
            // would create a state and could change the failure being investigated.
            val statesMatchRecords = runCatching {
                val registry = surface.javaClass.getMethod("getComponentRegistry").invoke(surface)
                val records = registry.javaClass.getDeclaredField("records").apply { isAccessible = true }.get(registry)
                val states = registry.javaClass.getDeclaredField("states").apply { isAccessible = true }.get(registry)
                val lock = registry.javaClass.getDeclaredField("registryLock").apply { isAccessible = true }
                    .get(registry) as ReentrantLock
                if (!lock.tryLock()) null else try {
                    val recordGet = records.javaClass.getMethod("get", Any::class.java)
                    val stateGet = states.javaClass.getMethod("get", Any::class.java)
                    listOf("root", "label").map { id ->
                        val record = recordGet.invoke(records, id)
                        val state = stateGet.invoke(states, id) as? androidx.compose.runtime.State<*>
                        val observed = state?.value
                        // Null means no subscription was created, not that registry update failed.
                        "statePresent=${state != null}/stateValid=${observed?.javaClass?.simpleName == "Valid"}" +
                            "/sameRecord=${state != null && observed === record}"
                    }
                } finally { lock.unlock() }
            }.getOrNull()
            "modelMatches=$labelMatches/rootAndLabelRecords=$recordsPresent/rootAndLabelStates=$statesMatchRecords"
        }
        val pending = runCatching {
            val field = processor.javaClass.getDeclaredField("activeActors").apply { isAccessible = true }
            val actors = field.get(processor) as Map<*, *>
            actors.values.map { actor ->
                requireNotNull(actor)
                val pendingField = actor.javaClass.getDeclaredField("pendingMessageCount").apply { isAccessible = true }
                (pendingField.get(actor) as AtomicInteger).get()
            }
        }.getOrNull()
        return "surfaceStates=$states/actorPending=$pending"
    }

    // Called only after the original assertion has timed out. This observer is a
    // separate Compose tree on the SAME surface, and may itself change scheduling.
    // Only sample coarse state; never log values, payloads, or exception messages.
    private enum class ControlFault { AFTER_ATTACH, DISPOSE, REMOVE }

    private fun afterFailureReadinessDiagnostic(
        processor: Processor,
        fault: ControlFault? = null,
        events: MutableList<String>? = null,
        controlViews: MutableList<ComposeView>? = null,
    ): String {
        val active = processor.activeSurfaces.value.toList()
        if (active.size != 1) return "unavailable:surfaceCount=${active.size}"
        val samples = CopyOnWriteArrayList<String>()
        val catalog = backButtonCatalog(activity)
        val evaluator = catalog.asReadinessEvaluator()
        var sidecar: ComposeView? = null
        val beforeClock = compose.mainClock.currentTime
        val beforeAutoAdvance = compose.mainClock.autoAdvance
        val beforeText = runCatching { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size }.getOrDefault(-1)
        val beforeProgress = runCatching {
            compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("all") { true }, useUnmergedTree = true)
                .fetchSemanticsNodes().count { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
        }.getOrDefault(-1)
        var failureKind: String? = null
        try {
          try {
            compose.runOnUiThread {
                sidecar = ComposeView(activity).apply {
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    alpha = 0f
                    setContent {
                        CompositionLocalProvider(LocalA2uiReadinessEvaluator provides evaluator) {
                            val state = observeA2uiComponentState("label", A2uiDataPath("/"), active.single())
                            SideEffect {
                                if (samples.size < 10) samples.add(when (state) {
                                    is A2uiComponentState.Loading -> "loading"
                                    is A2uiComponentState.Success -> "success"
                                    is A2uiComponentState.Error -> "error"
                                    else -> "other"
                                })
                            }
                        }
                    }
                }
                controlViews?.add(requireNotNull(sidecar))
                activity.addContentView(sidecar, android.view.ViewGroup.LayoutParams(1, 1))
                events?.add("attached")
            }
            if (fault == ControlFault.AFTER_ATTACH) error("controlled attach fault")
            compose.waitUntil(2_000) { samples.isNotEmpty() }
          } catch (problem: Throwable) {
            failureKind = problem.javaClass.simpleName
          }
            val afterText = runCatching { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size }.getOrDefault(-1)
            val afterProgress = runCatching {
                compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("all") { true }, useUnmergedTree = true)
                    .fetchSemanticsNodes().count { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
            }.getOrDefault(-1)
            val afterClock = compose.mainClock.currentTime
            return "sidecarStates=$samples sidecarFailure=$failureKind " +
                "beforeText=$beforeText beforeProgress=$beforeProgress afterText=$afterText afterProgress=$afterProgress " +
                "clockBefore=$beforeClock clockAfter=$afterClock autoAdvance=$beforeAutoAdvance"
        } finally {
            runCatching {
                compose.runOnUiThread {
                    runCatching {
                        events?.add("dispose")
                        if (fault == ControlFault.DISPOSE) error("controlled dispose fault")
                        sidecar?.disposeComposition()
                    }
                    runCatching {
                        events?.add("remove")
                        if (fault == ControlFault.REMOVE) error("controlled remove fault")
                        (sidecar?.parent as? android.view.ViewGroup)?.removeView(sidecar)
                    }
                }
            }
        }
    }

    private fun wrapFailureForDiagnosticControl(
        snapshot: String,
        error: AssertionError,
        processor: Processor?,
        processorCount: Int = if (processor == null) 0 else 1,
        fault: ControlFault? = null,
        events: MutableList<String>? = null,
        controlViews: MutableList<ComposeView>? = null,
    ): AssertionError {
        val readiness = processor?.let {
            runCatching { afterFailureReadinessDiagnostic(it, fault, events, controlViews) }
                .getOrElse { problem -> "diagnosticFailed=${problem.javaClass.simpleName}" }
        } ?: "unavailable:processorCount=$processorCount"
        return AssertionError("$snapshot readiness=$readiness", error)
    }

    private fun awaitButton(probe: Probe? = null) {
        try {
            await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        } catch (error: ComposeTimeoutException) {
            fun descendants(view: android.view.View): Sequence<android.view.View> = sequence {
                yield(view)
                if (view is android.view.ViewGroup) for (index in 0 until view.childCount)
                    yieldAll(descendants(view.getChildAt(index)))
            }
            val roots = runCatching { compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().size }.getOrDefault(-1)
            val matches = runCatching { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size }.getOrDefault(-1)
            val unmerged = runCatching {
                compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("all") { true }, useUnmergedTree = true)
                    .fetchSemanticsNodes()
            }.getOrNull()
            val buttons = unmerged?.count { it.config.contains(SemanticsProperties.Role) &&
                it.config[SemanticsProperties.Role] == Role.Button }
            val progress = unmerged?.count { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
            val textNodes = unmerged?.count { it.config.contains(SemanticsProperties.Text) }
            val unmergedMatches = unmerged?.count { it.config.contains(SemanticsProperties.Text) &&
                it.config[SemanticsProperties.Text].any { text -> text.text == label } }
            val views = descendants(activity.window.decorView).filterIsInstance<ComposeView>().map {
                "(attached=${it.isAttachedToWindow},composition=${it.hasComposition},size=${it.width}x${it.height})"
            }.toList()
            throw AssertionError("back awaitButton timeout: roots=$roots matches=$matches " +
                "unmergedNodes=${unmerged?.size} buttons=$buttons progress=$progress textNodes=$textNodes unmergedMatches=$unmergedMatches " +
                "finishing=${activity.isFinishing} destroyed=${activity.isDestroyed} composeViews=$views " +
                "probePresent=${probe != null} created=${probe?.created?.get()} " +
                "entered=${probe?.entered?.get()} exited=${probe?.exited?.get()} " +
                "messageTypes=${probe?.messageTypes} activeSurfaceCounts=${probe?.processors?.map { it.activeSurfaces.value.size }} " +
                "outboundErrors=${probe?.outboundErrors?.get()} " +
                "processing=${probe?.processors?.map(::surfaceDiagnostic)}", error)
        }
    }

    private inner class Probe(private val delayFirstEvent: Boolean = false, private val passTestBarrier: Boolean = false) {
        val actions = CopyOnWriteArrayList<A2uiUserAction>()
        val handlers = CopyOnWriteArrayList<A2uiActionInterceptor>()
        val processors = CopyOnWriteArrayList<Processor>()
        val created = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val outboundErrors = AtomicInteger()
        val messageTypes = CopyOnWriteArrayList<String>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { probeScopes.add(it) }
        val processed = AtomicInteger()
        val firstCaptured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        fun close() {
            scope.cancel()
            probeScopes.remove(scope)
        }

        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            created.incrementAndGet()
            handlers.add(handler)
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    actions.add(action)
                    // Test-only positive control: let one known action pass through the
                    // real processor so a received event proves the observer works.
                    if (passTestBarrier && action is A2uiEventAction && action.eventName == "test_barrier") {
                        processed.incrementAndGet()
                        return action
                    }
                    if (delayFirstEvent && firstCaptured.complete(Unit)) {
                        // Model an already-queued old event reaching the handler after its
                        // surface detaches and a newer surface is attached.
                        return withContext(NonCancellable) {
                            release.await()
                            handler.onInterceptAction(action).also { processed.incrementAndGet() }
                        }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
            processors.add(actual)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                actual.outboundEvents.collect { if (it is A2uiClientErrorMessage) outboundErrors.incrementAndGet() }
            }
            return object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    messageTypes.add(message.javaClass.simpleName)
                    actual.processMessage(message)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try { actual.collectMessages() } finally { exited.incrementAndGet() }
                }
            }
        }
    }

    @Test fun realAndRejectedActionsNeverEmitOutboundOrClientDataModel() {
        val probe = Probe(passTestBarrier = true)
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitButton(probe)
        val processor = probe.processors.single()
        val messages = CopyOnWriteArrayList<A2uiClientToServerMessage>()
        val subscribed = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            @Suppress("UNCHECKED_CAST")
            val outbound = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // SharedFlow invokes onSubscription only after the subscriber is registered.
                outbound.onSubscription { subscribed.complete(Unit) }.collect { messages.add(it) }
            }
            assertTrue("outbound observer must be registered before clicking", subscribed.isCompleted)

            // A real button event reaches the production interceptor and navigates locally.
            compose.onNodeWithText(label).performClick()
            await { probe.processed.get() == 1 && navigations == 1 }

            fun replaceAction(name: String, text: String) {
                processor.processMessage(A2uiUpdateComponentsMessage("advanced-back", listOf(
                    A2uiComponentPayload("root", "Button", mapOf(
                        "child" to "label", "action" to mapOf("event" to mapOf("name" to name)),
                    )),
                )))
                // The changed label is the UI barrier for the preceding action update.
                processor.processMessage(A2uiUpdateDataModelMessage("advanced-back", "/label", text))
            }

            // Drive the rejected name through the same real Button and processor path.
            replaceAction("untrusted_action", "Untrusted test action")
            await { compose.onAllNodes(hasText("Untrusted test action")).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("Untrusted test action").performClick()
            await { probe.processed.get() == 2 }
            assertEquals("untrusted_action", (probe.actions[1] as A2uiEventAction).eventName)
            assertEquals(1, navigations)

            // This test-only action is allowed through the spy into outbound. Observing
            // it establishes that the preceding actions finished on the same actor and
            // that the subscriber would have seen a leaked event; it is not network I/O.
            replaceAction("test_barrier", "Outbound test barrier")
            await { compose.onAllNodes(hasText("Outbound test barrier")).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("Outbound test barrier").performClick()
            await { messages.isNotEmpty() }
            assertEquals(1, messages.size)
            val barrier = messages.single() as A2uiClientEventMessage
            assertEquals("test_barrier", barrier.type)
            assertEquals("advanced-back", barrier.surfaceId)
            assertEquals("root", barrier.componentId)
            assertTrue(barrier.context.isEmpty())
            assertNull("surface model must not be exported", barrier.clientDataModel)
            assertEquals(1, navigations)
        } finally {
            scope.cancel()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun actualClickProducesOneProtocolActionAndOneNavigation() {
        val probe = Probe()
        val onMain = AtomicInteger()
        val surface = A2uiBackButtonView(activity, onBack = {
            if (Looper.myLooper() === Looper.getMainLooper()) onMain.incrementAndGet()
            navigations++
        }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitButton(probe)
        compose.onNodeWithText(label).performClick()
        await { probe.processed.get() == 1 && navigations == 1 }
        val action = probe.actions.single() as A2uiEventAction
        assertEquals("navigate_back", action.eventName)
        assertEquals("advanced-back", action.surfaceId)
        assertEquals("root", action.componentId)
        assertTrue(action.context.isEmpty())
        assertEquals(1, onMain.get())
        compose.waitForIdle()
        assertEquals(1, navigations)
        assertEquals(1, probe.actions.size)
    }

    @Test fun sameFrameClicksAreNotDroppedOrReplayed() {
        val probe = Probe()
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitButton(probe)
        val click = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(20) { click() } }
        await { probe.processed.get() == 20 && navigations == 20 }
        assertEquals(20, probe.actions.size)
        compose.waitForIdle()
        assertEquals(20, navigations)
    }

    @Test fun interceptorWhitelistRejectsUnexpectedSurfaceComponentNameAndContext() {
        val probe = Probe()
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitButton(probe)
        await { probe.handlers.size == 1 }
        val invalid = listOf(
            A2uiEventAction("advanced-back", "root", 1L, "other", emptyMap()),
            A2uiEventAction("other-surface", "root", 2L, "navigate_back", emptyMap()),
            A2uiEventAction("advanced-back", "other-component", 3L, "navigate_back", emptyMap()),
            A2uiEventAction("advanced-back", "root", 4L, "navigate_back", mapOf("other" to "value")),
        )
        val processed = AtomicInteger()
        val result = CopyOnWriteArrayList<A2uiUserAction?>()
        val worker = Thread {
            runBlocking {
                invalid.forEach { action ->
                    result.add(probe.handlers.single().onInterceptAction(action))
                    processed.incrementAndGet()
                }
            }
        }
        worker.start()
        await { processed.get() == invalid.size }
        assertTrue(result.all { it == null })
        assertEquals(0, navigations)
        compose.onNodeWithText(label).performClick()
        await { navigations == 1 }
        assertEquals(1, probe.actions.size)
    }

    @Test fun delayedOldActionCannotNavigateAfterReattachmentButNewClickWorks() {
        val probe = Probe(delayFirstEvent = true)
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        awaitButton(probe)
        compose.onNodeWithText(label).performClick()
        await { probe.firstCaptured.isCompleted }
        assertEquals(0, navigations)
        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        compose.runOnIdle { activity.setContentView(surface.view) }
        awaitButton(probe)
        await { probe.created.get() == 2 }
        probe.release.complete(Unit)
        await { probe.processed.get() == 1 }
        assertEquals(0, navigations)
        compose.onNodeWithText(label).performClick()
        await { navigations == 1 && probe.processed.get() == 2 }
        assertEquals(1, navigations)
    }

    @Test fun delayedCarBluetoothActionCannotCrossHiddenPeriodsButNewClickWorks() {
        val probe = Probe(delayFirstEvent = true)
        val carLabel = activity.getString(R.string.settings_car_bluetooth_choose)
        var callbacks = 0
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.CHOOSE_CAR_BLUETOOTH,
            onAction = {
                callbacks++
                surface.showFeedback(R.string.settings_car_bluetooth_enable)
            }, processorFactory = probe::create)
        activity.setContentView(surface.view)
        try {
            await { compose.onAllNodes(hasText(carLabel)).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(carLabel).performClick()
            await { probe.firstCaptured.isCompleted }
            assertEquals(0, callbacks)

            compose.runOnIdle { surface.setVisible(false) }
            compose.runOnIdle { surface.setVisible(true) }
            await { compose.onAllNodes(hasText(carLabel)).fetchSemanticsNodes().size == 1 }
            await { probe.created.get() >= 2 }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, callbacks)
            compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()

            compose.onNodeWithText(carLabel).performClick()
            await { callbacks == 1 && probe.processed.get() == 2 }
            compose.onNodeWithTag("local-action-feedback").assertExists()
            assertEquals(1, callbacks)
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
            probe.close()
        }
    }

    @Test fun buttonHasAccessibleRoleAndMinimumTouchHeight() {
        val created = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val processErrorCalls = AtomicInteger()
        val outboundErrors = AtomicInteger()
        val messageTypes = CopyOnWriteArrayList<String>()
        val processors = CopyOnWriteArrayList<Processor>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = { catalog, interceptor ->
            created.incrementAndGet()
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
            processors.add(actual)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                actual.outboundEvents.collect { if (it is A2uiClientErrorMessage) outboundErrors.incrementAndGet() }
            }
            object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    messageTypes.add(message.javaClass.simpleName)
                    actual.processMessage(message)
                }
                override fun processError(error: A2uiClientErrorMessage) {
                    processErrorCalls.incrementAndGet()
                    actual.processError(error)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try { actual.collectMessages() } finally { exited.incrementAndGet() }
                }
            }
        })
        try {
            activity.setContentView(surface.view)
            try {
                awaitButton()
            } catch (error: AssertionError) {
                val rootCount = runCatching {
                    compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().size
                }.getOrDefault(-1)
                val matches = runCatching { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size }.getOrDefault(-1)
                // Freeze every original diagnostic before mounting the new Compose root.
                val snapshot = "back timeout: roots=$rootCount matches=$matches " +
                    "attached=${surface.view.isAttachedToWindow} composition=${surface.view.hasComposition} " +
                    "finishing=${activity.isFinishing} destroyed=${activity.isDestroyed} " +
                    "created=${created.get()} entered=${entered.get()} exited=${exited.get()} " +
                    "activeSurfaceCounts=${processors.map { it.activeSurfaces.value.size }} " +
                    "processErrorCalls=${processErrorCalls.get()} outboundErrors=${outboundErrors.get()} " +
                    "processing=${processors.map(::surfaceDiagnostic)} messageTypes=${messageTypes.toList()}"
                throw wrapFailureForDiagnosticControl(snapshot, error, processors.singleOrNull(), processorCount = processors.size)
            }
            val node = compose.onNodeWithText(label).fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue("height=${node.size.height}", node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        } finally {
            scope.cancel()
        }
    }

    // Isolated research controls only. No 5-second timeout is involved and
    // these synthetic failures are not evidence about the original flake.
    private fun verifyControlledFailure(fault: ControlFault?) {
        val processors = CopyOnWriteArrayList<Processor>()
        val surface = A2uiBackButtonView(activity, onBack = {}, processorFactory = { catalog, interceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
                .also { processors.add(it) }
        })
        val events = CopyOnWriteArrayList<String>()
        val controlViews = CopyOnWriteArrayList<ComposeView>()
        try {
            activity.setContentView(surface.view)
            awaitButton()
            assertEquals(1, processors.size)
            val underlying = IllegalStateException("synthetic cause")
            val original = AssertionError("synthetic original assertion", underlying)
            val wrapped = try {
                throw original
            } catch (error: AssertionError) {
                wrapFailureForDiagnosticControl("frozen snapshot", error, processors.single(), fault = fault, events = events, controlViews = controlViews)
            }
            assertSame(original, wrapped.cause)
            assertSame(underlying, wrapped.cause?.cause)
            assertTrue(wrapped.message.orEmpty().contains("frozen snapshot"))
            assertEquals(listOf("attached", "dispose", "remove"), events.toList())
            assertEquals(1, controlViews.size)
            val controlView = controlViews.single()
            if (fault == ControlFault.REMOVE) {
                assertNotNull("injected remove failure must be observed before control cleanup", controlView.parent)
            } else {
                assertNull("sidecar must be removed", controlView.parent)
            }
            if (fault == ControlFault.AFTER_ATTACH) {
                assertTrue(wrapped.message.orEmpty().contains("sidecarFailure=IllegalStateException"))
            }
            if (fault == null) {
                assertTrue(wrapped.message.orEmpty().contains("sidecarStates=["))
                assertFalse(wrapped.message.orEmpty().contains("sidecarStates=[]"))
            }
        } finally {
            // The remove-fault control deliberately prevented the candidate's
            // removal. Always clean that fixture explicitly after observing it.
            compose.runOnUiThread {
                controlViews.forEach { view ->
                    runCatching { view.disposeComposition() }
                    runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
                }
                surface.dispose()
            }
        }
    }

    @Test fun diagnosticControlNormalSidecar() = verifyControlledFailure(null)
    @Test fun diagnosticControlAfterAttachFailure() = verifyControlledFailure(ControlFault.AFTER_ATTACH)
    @Test fun diagnosticControlDisposeFailure() = verifyControlledFailure(ControlFault.DISPOSE)
    @Test fun diagnosticControlRemoveFailure() = verifyControlledFailure(ControlFault.REMOVE)

    @Test fun repeatedRealRendererMountClickAndDisposeStopsEachConsumer() {
        repeat(30) { iteration ->
            val probe = Probe()
            val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
            var failure: Throwable? = null
            try {
                compose.runOnIdle { activity.setContentView(surface.view) }
                awaitButton(probe)
                await { probe.created.get() == 1 && probe.entered.get() == 1 }
                val node = compose.onNodeWithText(label).fetchSemanticsNode()
                assertEquals(Role.Button, node.config[SemanticsProperties.Role])
                assertTrue("minimum touch height", node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
                compose.onNodeWithText(label).performClick()
                await { probe.processed.get() == 1 && navigations == iteration + 1 }
                assertEquals(1, probe.actions.size)
                assertEquals(0, probe.outboundErrors.get())
            } catch (error: Throwable) {
                failure = error
            }
            // Capture before teardown so the surface and actor still exist.
            val processingBeforeCleanup = if (failure != null) probe.processors.map(::surfaceDiagnostic) else emptyList()
            val activeBeforeCleanup = if (failure != null) probe.processors.map { it.activeSurfaces.value.size } else emptyList()
            try {
                compose.runOnIdle {
                    surface.dispose()
                    activity.setContentView(TextView(activity))
                }
                // The real collectMessages coroutine has terminated before the next round.
                await { probe.entered.get() == probe.exited.get() }
                assertFalse(surface.view.isAttachedToWindow)
                assertFalse(surface.view.hasComposition)
                if (failure == null) {
                    assertEquals(1, probe.created.get())
                    assertEquals(1, probe.entered.get())
                    assertEquals(1, probe.exited.get())
                }
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            } finally {
                probe.close()
            }
            failure?.let { cause ->
                throw AssertionError("back renderer iteration=${iteration + 1} " +
                    "created=${probe.created.get()} entered=${probe.entered.get()} exited=${probe.exited.get()} " +
                    "processed=${probe.processed.get()} errors=${probe.outboundErrors.get()} " +
                    "messageTypes=${probe.messageTypes} activeBeforeCleanup=$activeBeforeCleanup " +
                    "processingBeforeCleanup=$processingBeforeCleanup", cause)
            }
        }
    }

    @Test fun catalogAppliesFullWidthAndMinimumHeightToActualButtonContent() {
        // A 1dp test delegate has no Material minimum size of its own, so this
        // fails if catalog Content is accidentally delegated around the wrapper.
        val tinyButton = object : A2uiBasicCatalogV1.Button {
            @Composable override fun A2uiComponentScope.TypedContent(
                childId: String, variant: A2uiBasicCatalogV1.Button.Variant,
                action: Map<String, Any?>, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
            ) {
                Box(modifier.size(1.dp).testTag("tiny-button-probe"))
            }
        }
        val catalog = backButtonCatalog(activity, tinyButton)
        val view = ComposeView(activity).apply {
            setContent {
                val processor = remember(catalog) { A2uiMessageProcessor(catalogs = listOf(catalog)) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("constraint-probe", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("constraint-probe", listOf(
                        A2uiComponentPayload("root", "Button", mapOf(
                            "child" to "label", "action" to mapOf("event" to mapOf("name" to "probe")),
                        )),
                        A2uiComponentPayload("label", "Text", mapOf("text" to "probe")),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme { surfaces.firstOrNull()?.let { A2uiSurface(it) } }
            }
        }
        activity.setContentView(view)
        await { view.width > 0 && compose.onAllNodes(hasTestTag("tiny-button-probe")).fetchSemanticsNodes().size == 1 }
        assertTrue("test viewport must expose unconstrained width", view.width >= (100 * activity.resources.displayMetrics.density).toInt())
        val node = compose.onNodeWithTag("tiny-button-probe").fetchSemanticsNode()
        assertTrue("width=${node.size.width} view=${view.width}", node.size.width >= view.width - 1)
        assertTrue("height=${node.size.height}", node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
    }

    @Test fun terminalDisposeBeforeAttachmentDoesNotStartAProcessor() {
        val probe = Probe()
        val surface = A2uiBackButtonView(activity, onBack = { navigations++ }, processorFactory = probe::create)
        compose.runOnIdle {
            surface.dispose()
            surface.view.visibility = android.view.View.VISIBLE
            activity.setContentView(surface.view)
            surface.view.createComposition()
        }
        compose.waitForIdle()
        assertEquals(0, probe.created.get())
        assertTrue(probe.actions.isEmpty())
        compose.onNodeWithText(label).assertDoesNotExist()
        assertEquals(0, navigations)
    }

    @Test fun advancedPageReturnsOnceWithoutApplyingSettings() {
        var changes = 0
        val page = BrowserAdvancedPage(activity, changed = { changes++ }, returnToMain = { navigations++ }, showLogs = {})
        activity.setContentView(page.view)
        awaitButton()
        compose.onNodeWithText(label).performClick()
        await { navigations == 1 }
        assertEquals(0, changes)
    }
}
