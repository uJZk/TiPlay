package com.shilapi.xcertplay

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.widget.Button
import android.widget.TextView
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiClientEventMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], qualifiers = "en-w390dp-h844dp")
class A2uiBrowserCopyFeedbackIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private var destroyed = false
    private val actionTag = "browser-link-copy-action"
    private val feedbackTag = "browser-link-copy-feedback"
    private val success get() = activity.getString(R.string.settings_browser_link_copied)
    private val failure get() = activity.getString(R.string.settings_browser_link_copy_failed)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controller.windowFocusChanged(true)
    }
    @After fun cleanup() {
        if (!destroyed) compose.runOnUiThread {
            activity.setContentView(View(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
    }
    private fun await(test: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        runCatching(test).getOrDefault(false)
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun countText(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size
    private fun ready() = await { count(actionTag) == 1 }
    private fun assertResult(text: String) {
        await { count(feedbackTag) == 1 && countText(text) == 1 }
        val button = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
    }
    private class Clock : LocalFeedbackScheduler {
        private data class Waiter(val due: Long, val task: Runnable)
        private val tasks = CopyOnWriteArrayList<Waiter>()
        val requested = CopyOnWriteArrayList<Long>()
        private var now = 0L
        override fun postDelayed(action: Runnable, delayMillis: Long) {
            requested.add(delayMillis); tasks.add(Waiter(now + delayMillis, action))
        }
        override fun remove(action: Runnable) { /* Keep queued callbacks to test stale delivery. */ }
        fun advance(millis: Long) {
            now += millis
            val due = tasks.filter { it.due <= now }
            tasks.removeAll(due.toSet())
            due.forEach { it.task.run() }
        }
    }

    @Test fun copyFailureShowsFeedbackThenLaterSuccess() {
        for (failedCopy in listOf<() -> Boolean>({ false })) {
            val calls = AtomicInteger()
            val action = A2uiBrowserCopyActionView(activity, onCopy = {
                if (calls.incrementAndGet() == 1) failedCopy() else true
            })
            try {
                compose.runOnUiThread { activity.setContentView(action.view) }
                ready()
                compose.onNodeWithTag(actionTag).performClick()
                assertResult(failure)
                assertEquals(1, calls.get())
                compose.onNodeWithTag(actionTag).performClick()
                assertResult(success)
                assertEquals(2, calls.get())
                assertEquals(0, countText(failure))
            } finally { compose.runOnUiThread { action.dispose() } }
        }
    }

    @Test fun systemCopyConfirmationClearsEarlierFailureWithoutAnotherNotice() {
        val calls = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity, onCopy = {
            val copied = calls.incrementAndGet() > 1
            if (copied) controller.windowFocusChanged(false)
            copied
        },
            systemConfirmsCopy = true)
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(failure)
            compose.onNodeWithTag(actionTag).performClick()
            await { calls.get() == 2 && count(feedbackTag) == 0 }
        } finally { compose.runOnUiThread { action.dispose() } }
    }

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = AtomicInteger()
        val processors = AtomicInteger()
        fun create(catalog: A2uiCatalog, receiver: A2uiActionInterceptor): Processor {
            processors.incrementAndGet()
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? =
                    withContext(NonCancellable) {
                        entered.complete(Unit)
                        release.await()
                        receiver.onInterceptAction(action).also { delivered.incrementAndGet() }
                    }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }

    @Test fun queuedCopyCannotCrossDestroy() {
        val gate = Gate()
        val copies = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity, onCopy = { copies.incrementAndGet(); true }, processorFactory = gate::create)
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { controller.pause().stop().destroy(); destroyed = true }
            gate.release.complete(Unit)
            await { gate.delivered.get() == 1 }
            assertEquals(0, copies.get())
        } finally { gate.release.complete(Unit); compose.runOnUiThread { action.dispose() } }
    }

    @Test fun clippedFeedbackWaitsForFullVisibilityAndNeverOverridesUserScroll() {
        val clock = Clock()
        val reveals = CopyOnWriteArrayList<Runnable>()
        val action = A2uiBrowserCopyActionView(activity, onCopy = { true }, feedbackScheduler = clock,
            feedbackTimeoutMillis = { 4_000 }, postReveal = { _, task -> reveals.add(task) })
        val scroll = ScrollView(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(View(activity), LinearLayout.LayoutParams(-1, 400))
            addView(action.view, LinearLayout.LayoutParams(-1, -2))
            addView(View(activity), LinearLayout.LayoutParams(-1, 400))
        }
        try {
            compose.runOnUiThread {
                scroll.addView(content)
                activity.setContentView(FrameLayout(activity).apply { addView(scroll, FrameLayout.LayoutParams(320, 240)) })
            }
            ready()
            compose.runOnIdle { scroll.scrollTo(0, maxOf(0, action.view.bottom - scroll.height + 4)) }
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(success)
            await { reveals.isNotEmpty() }
            assertTrue("Clipped feedback must not start a timer", clock.requested.isEmpty())
            compose.runOnIdle {
                scroll.scrollTo(0, 0)
                val chosen = scroll.scrollY
                reveals.toList().forEach { it.run() }
                assertEquals("A queued reveal must not reverse a subsequent scroll", chosen, scroll.scrollY)
                clock.advance(10_000)
            }
            assertEquals(1, countText(success))
            compose.runOnIdle {
                scroll.scrollTo(0, maxOf(0, action.view.bottom - scroll.height + 4))
                scroll.viewTreeObserver.dispatchOnPreDraw()
            }
            await { clock.requested.isNotEmpty() }
            val viewport = IntArray(2); scroll.getLocationInWindow(viewport)
            val bounds = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode().boundsInWindow
            assertTrue(bounds.top >= viewport[1] && bounds.bottom <= viewport[1] + scroll.height)
            compose.runOnIdle { clock.advance(4_000) }
            await { count(feedbackTag) == 0 }
        } finally { compose.runOnUiThread { action.dispose() } }
    }
    @Test fun realProcessorKeepsCopyDataLocalAndBlocksOutboundAction() {
        val incoming = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        val actions = CopyOnWriteArrayList<A2uiUserAction>()
        val processors = CopyOnWriteArrayList<Processor>()
        val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
        val subscribed = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val markerUrl = "https://fixture.invalid/browser#c=1357"
        val markerCode = "1357"
        val factory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, receiver ->
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    actions.add(action)
                    if (action is A2uiEventAction && action.eventName == "test_barrier") return action
                    return receiver.onInterceptAction(action)
                }
            }
            val real = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
            object : Processor by real {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    incoming.add(message)
                    real.processMessage(message)
                }
            }.also { processors.add(it) }
        }
        val action = A2uiBrowserCopyActionView(activity, onCopy = {
            // The actual value remains in the host closure, never the component payload.
            assertTrue(markerUrl.contains(markerCode))
            calls.incrementAndGet(); true
        }, processorFactory = factory)
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            val processor = processors.single()
            @Suppress("UNCHECKED_CAST")
            val stream = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                stream.onSubscription { subscribed.complete(Unit) }.collect { outbound.add(it) }
            }
            assertTrue(subscribed.isCompleted)
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(success)
            assertEquals(1, calls.get())
            val copy = actions.single() as A2uiEventAction
            assertEquals("copy_browser_link", copy.eventName)
            assertTrue(copy.context.isEmpty())
            processor.processMessage(A2uiUpdateComponentsMessage("browser-link-copy", listOf(
                A2uiComponentPayload("root", "Column", mapOf("children" to listOf("copy", "probe"))),
                A2uiComponentPayload("probe", "Button", mapOf("child" to "label", "action" to
                    mapOf("event" to mapOf("name" to "test_barrier")))),
            )))
            // Two rendered buttons prove the asynchronous SDK update reached Compose.
            await { count(actionTag) == 2 }
            // The spy intentionally lets this test-only action through as a positive control.
            compose.onAllNodes(hasTestTag(actionTag))[1].performClick()
            await { outbound.isNotEmpty() }
            assertEquals(1, outbound.size)
            assertEquals("test_barrier", (outbound.single() as A2uiClientEventMessage).type)
            for (secret in listOf(markerUrl, markerCode)) {
                assertFalse(incoming.any { it.toString().contains(secret) })
                assertFalse(actions.any { it.toString().contains(secret) })
                assertFalse(outbound.any { it.toString().contains(secret) })
            }
        } finally {
            scope.cancel()
            compose.runOnUiThread { action.dispose() }
        }
    }

    @Test fun unexpectedHostExceptionIsNotSwallowedByTheWidget() {
        val caught = CompletableDeferred<Throwable>()
        val marker = IllegalStateException("fixture host failure")
        val factory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, receiver ->
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? =
                    try { receiver.onInterceptAction(action) } catch (failure: Throwable) {
                        caught.complete(failure)
                        null
                    }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
        }
        val action = A2uiBrowserCopyActionView(activity, onCopy = { throw marker }, processorFactory = factory)
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            assertEquals(0, count(feedbackTag))
            compose.onNodeWithTag(actionTag).performClick()
            await { caught.isCompleted }
            val received = runBlocking { caught.await() }
            assertTrue("The original host failure type must propagate", received is IllegalStateException)
            assertEquals(marker.message, received.message)
            // Debug coroutines may recover a stack trace by creating an exception
            // copy. Require the actual thrown marker by identity in the cause chain.
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = received
            var foundOriginal = false
            while (current != null && seen.add(current)) {
                if (current === marker) { foundOriginal = true; break }
                current = current.cause
            }
            assertTrue("The propagated exception must retain the original host failure by identity", foundOriginal)
            compose.waitForIdle()
            assertEquals(0, count(feedbackTag))
            assertEquals(0, countText(success))
            assertEquals(0, countText(failure))
        } finally { compose.runOnUiThread { action.dispose() } }
    }

    @Test fun realCardClipboardFailuresAreReportedAtCopyActionAndCanRetry() {
        TeslaBrowserLink.resetForTest()
        activity.getSharedPreferences("tiplay_browser_link", 0).edit().clear()
            .putString("pairing_code", "1357").commit()
        assertTrue(TeslaBrowserLink.savePageAddress(activity, "https://fixture.invalid/browser/"))
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        fun button(target: LinearLayout, text: String, click: () -> Unit) {
            target.addView(Button(activity).apply { this.text = text; setOnClickListener { click() } })
        }
        try {
            for (scenario in 0..2) {
                compose.runOnUiThread { clipboard.clearPrimaryClip() }
                val attempts = AtomicInteger()
                val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val card = TeslaBrowserLinkCard(activity, indexing = false,
                    colors = HotspotExtraAddressCard.Colors(0, 0, 0),
                    note = { TextView(activity).apply { text = it } },
                    settingRow = ::button, actionRow = ::button,
                    requestLocalNetwork = {}, rerender = {}, compactEndpoint = true,
                    hintReporter = { _, _ -> }, hotspotReader = { null },
                    clipboardAccess = {
                        if (scenario == 0 && attempts.incrementAndGet() == 1) null else clipboard
                    },
                    writeClipboard = { service, clip ->
                        if (scenario != 0 && attempts.incrementAndGet() == 1) {
                            if (scenario == 1) throw SecurityException() else throw IllegalStateException()
                        }
                        service.setPrimaryClip(clip)
                    })
                compose.runOnUiThread { activity.setContentView(root); card.build(root) }
                ready()
                compose.onNodeWithTag(actionTag).performClick()
                assertResult(failure)
                compose.onNodeWithTag(actionTag).performClick()
                if (Build.VERSION.SDK_INT < 33) assertResult(success)
                else {
                    await { attempts.get() >= 2 && clipboard.hasPrimaryClip() && count(feedbackTag) == 0 }
                    assertEquals(0, countText(failure))
                }
                val clip = requireNotNull(clipboard.primaryClip)
                assertTrue(clip.getItemAt(0).text.toString().startsWith("https://fixture.invalid/browser/"))
                if (Build.VERSION.SDK_INT >= 33) assertTrue(
                    clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
                assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
            }
        } finally {
            assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
            TeslaBrowserLink.resetForTest()
        }
    }

    @Test fun legacyNativeCardRetainsItsClipboardExceptionBehavior() {
        TeslaBrowserLink.resetForTest()
        activity.getSharedPreferences("tiplay_browser_link", 0).edit().clear()
            .putString("pairing_code", "1357").commit()
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        try {
            for (scenario in 0..1) {
                val marker: RuntimeException = if (scenario == 0) SecurityException() else IllegalStateException()
                val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                var copyButton: Button? = null
                fun row(target: LinearLayout, text: String, click: () -> Unit) {
                    val button = Button(activity).apply { this.text = text; setOnClickListener { click() } }
                    target.addView(button)
                    if (text == activity.getString(R.string.settings_browser_link_copy)) copyButton = button
                }
                val card = TeslaBrowserLinkCard(activity, indexing = false,
                    colors = HotspotExtraAddressCard.Colors(0, 0, 0),
                    note = { TextView(activity).apply { text = it } },
                    settingRow = ::row, actionRow = ::row, requestLocalNetwork = {},
                    rerender = {}, compactEndpoint = true, hintReporter = null,
                    hotspotReader = { null }, clipboardAccess = { clipboard },
                    writeClipboard = { _, _ -> throw marker })
                compose.runOnUiThread {
                    activity.setContentView(root); card.build(root)
                    var thrown: Throwable? = null
                    try { requireNotNull(copyButton).performClick() } catch (error: Throwable) { thrown = error }
                    assertSame(marker, thrown)
                }
                assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
            }
        } finally {
            assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
            TeslaBrowserLink.resetForTest()
        }
    }


    /** Deliver an actual Robolectric window-focus event and verify its observable state. */
    private fun setWindowFocus(focused: Boolean) {
        compose.runOnUiThread { controller.windowFocusChanged(focused) }
        await { activity.window.decorView.hasWindowFocus() == focused }
        compose.waitForIdle()
    }

    private fun queuedActionLosesOwnershipAcrossWindowFocus(releaseWhileBlurred: Boolean) {
        val gate = Gate()
        val copies = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity,
            onCopy = { copies.incrementAndGet(); true }, processorFactory = gate::create)
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            setWindowFocus(true)
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            await { gate.entered.isCompleted }
            assertEquals(0, copies.get())
            setWindowFocus(false)
            if (!releaseWhileBlurred) setWindowFocus(true)
            gate.release.complete(Unit)
            // A positive delivery barrier proves that the queued event really reached
            // the interceptor after loss, instead of relying on a quiet timeout.
            await { gate.delivered.get() == 1 }
            compose.waitForIdle()
            assertEquals("A pre-loss action must not copy after losing the window", 0, copies.get())
            assertEquals(0, count(feedbackTag))
            if (releaseWhileBlurred) setWindowFocus(true)
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(success)
            await { gate.delivered.get() == 2 }
            assertEquals("A new action after window regain must still work", 1, copies.get())
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread { action.dispose() }
        }
    }

    @Test fun queuedCopyReleasedWhileWindowUnfocusedIsDiscarded() {
        queuedActionLosesOwnershipAcrossWindowFocus(releaseWhileBlurred = true)
    }

    @Test fun queuedCopyReleasedAfterWindowFocusAbaIsDiscarded() {
        queuedActionLosesOwnershipAcrossWindowFocus(releaseWhileBlurred = false)
    }

    @Test fun firstCompositionWithoutWindowFocusCannotCopy() {
        val copies = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity, onCopy = { copies.incrementAndGet(); true })
        try {
            setWindowFocus(false)
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            compose.waitForIdle()
            assertEquals(0, copies.get())
            assertEquals(0, count(feedbackTag))
            setWindowFocus(true)
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(success)
            assertEquals(1, copies.get())
        } finally { compose.runOnUiThread { action.dispose() } }
    }

    @Test fun windowFocusAbaPreservesExistingFeedbackAndItsDeadline() {
        val clock = Clock()
        val copies = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity,
            onCopy = { copies.incrementAndGet(); true }, feedbackScheduler = clock,
            feedbackTimeoutMillis = { 4_000 })
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            setWindowFocus(true)
            ready()
            compose.onNodeWithTag(actionTag).performClick()
            assertResult(success)
            await { clock.requested.isNotEmpty() }
            assertEquals(1, copies.get())
            compose.runOnUiThread { clock.advance(2_000) }
            setWindowFocus(false)
            setWindowFocus(true)
            assertEquals("Valid feedback must survive a temporary focus loss", 1, countText(success))
            compose.runOnUiThread { clock.advance(1_999) }
            assertEquals("Focus changes must not shorten the existing deadline", 1, countText(success))
            compose.runOnUiThread { clock.advance(1) }
            await { count(feedbackTag) == 0 }
            assertEquals(1, copies.get())
        } finally { compose.runOnUiThread { action.dispose() } }
    }


    /** Wrap, rather than replace, the real processor and report its structured collector lifecycle. */
    private class CollectorWatch(private val actual: Processor) : Processor by actual {
        val started = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        override suspend fun collectMessages() {
            started.complete(Unit)
            try { actual.collectMessages() } finally { completed.complete(Unit) }
        }
    }

    private fun collectorEndsWhenHostLeaves(destroy: Boolean) {
        val watches = CopyOnWriteArrayList<CollectorWatch>()
        val action = A2uiBrowserCopyActionView(activity, onCopy = { true }, processorFactory = { catalog, receiver ->
            CollectorWatch(A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(receiver)))
                .also { watches.add(it) }
        })
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready() // The real A2UI surface rendered the real copy button.
            await { watches.any { it.started.isCompleted && it.activeSurfaces.value.isNotEmpty() } }
            val rendered = watches.last { it.started.isCompleted && it.activeSurfaces.value.isNotEmpty() }
            compose.runOnUiThread {
                if (destroy) {
                    controller.pause().stop().destroy()
                    destroyed = true
                } else {
                    activity.setContentView(View(activity)) // genuinely detach the host
                }
            }
            await { rendered.completed.isCompleted }
            assertTrue("Actual SDK collector must dispose its surfaces", rendered.activeSurfaces.value.isEmpty())
            compose.waitForIdle()
            // Each collector which actually started must have completed; do not
            // count processors whose LaunchedEffect was canceled before startup.
            await { watches.filter { it.started.isCompleted }.all { it.completed.isCompleted } }
        } finally { compose.runOnUiThread { action.dispose() } }
    }

    @Test fun realProcessorCollectorEndsAndClearsSurfaceOnDetach() {
        collectorEndsWhenHostLeaves(destroy = false)
    }

    @Test fun realProcessorCollectorEndsAndClearsSurfaceOnDestroy() {
        collectorEndsWhenHostLeaves(destroy = true)
    }

    @Test fun syntheticNonCooperativeGateCanDelayCollectorButRetirementBlocksCopy() {
        // This intentionally inserted NonCancellable gate is a stress control,
        // not a claim that the production SDK normally behaves this way.
        val gate = Gate()
        val watches = CopyOnWriteArrayList<CollectorWatch>()
        val copies = AtomicInteger()
        val action = A2uiBrowserCopyActionView(activity, onCopy = { copies.incrementAndGet(); true },
            processorFactory = { catalog, receiver -> CollectorWatch(gate.create(catalog, receiver)).also { watches.add(it) } })
        try {
            compose.runOnUiThread { activity.setContentView(action.view) }
            ready()
            await { watches.any { it.started.isCompleted && it.activeSurfaces.value.isNotEmpty() } }
            val rendered = watches.last { it.started.isCompleted && it.activeSurfaces.value.isNotEmpty() }
            compose.onNodeWithTag(actionTag).performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { activity.setContentView(View(activity)) }
            compose.waitForIdle()
            val finishedWhileBlocked = runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(250) { rendered.completed.await(); true } ?: false
            }
            assertFalse("Synthetic non-cooperative work should still be in flight", finishedWhileBlocked)
            assertEquals(0, copies.get())
            gate.release.complete(Unit)
            await { gate.delivered.get() == 1 && rendered.completed.isCompleted }
            assertEquals(0, copies.get())
            assertTrue(rendered.activeSurfaces.value.isEmpty())
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread { action.dispose() }
        }
    }

}
