package com.shilapi.xcertplay

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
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
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.receiver.ReceiverDeviceTrust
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

/** All state belongs to Robolectric. Never put the generated code or clipboard text in an assertion message. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserPairingUiIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val app get() = activity.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val processors = CopyOnWriteArrayList<ObservedProcessor>()
    private val actions = CopyOnWriteArrayList<A2uiEventAction>()
    private lateinit var refresh: () -> Unit
    private val entered = AtomicInteger()
    private val delivered = AtomicInteger()
    private val release = CompletableDeferred<Unit>()
    @Volatile private var heldEvent: String? = null
    private var destroyed = false

    private class ObservedProcessor(val processor: Processor) {
        val inbound = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
        val subscribed = CompletableDeferred<Unit>()
        val barrier = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
    }

    @Before fun setup() {
        TeslaBrowserLink.resetForTest()
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }

    @After fun cleanup() {
        release.complete(Unit)
        scope.cancel()
        if (!destroyed && !activity.isDestroyed) compose.runOnUiThread {
            activity.setContentView(View(activity))
            controller.pause().stop().destroy()
        }
        TeslaBrowserLink.resetForTest()
    }

    private fun factory(catalog: A2uiCatalog, receiver: A2uiActionInterceptor): Processor {
        val gate = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction) {
                    actions.add(action)
                    if (action.eventName == heldEvent) return withContext(NonCancellable) {
                        entered.incrementAndGet()
                        release.await()
                        receiver.onInterceptAction(action).also { delivered.incrementAndGet() }
                    }
                }
                return receiver.onInterceptAction(action).also { delivered.incrementAndGet() }
            }
        }
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        val record = ObservedProcessor(actual)
        processors.add(record)
        @Suppress("UNCHECKED_CAST")
        val events = actual.outboundEvents as SharedFlow<A2uiClientToServerMessage>
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.onSubscription { record.subscribed.complete(Unit) }.collect {
                record.outbound.add(it)
                if (it is A2uiClientErrorMessage && it.code == "pairing-test-barrier") record.barrier.complete(Unit)
            }
        }
        return object : Processor by actual {
            override suspend fun collectMessages() {
                record.started.complete(Unit)
                try { actual.collectMessages() } finally { record.completed.complete(Unit) }
            }
            override fun processMessage(message: A2uiServerToClientMessage) {
                record.inbound.add(message)
                actual.processMessage(message)
            }
        }
    }

    /** Do not let a Compose failure serialize a semantics tree containing the code. */
    private inline fun <T> safe(stage: String, block: () -> T): T = try { block() } catch (failure: Throwable) {
        throw AssertionError("Pairing test stage $stage failed (${failure.javaClass.simpleName})")
    }
    private fun await(condition: () -> Boolean) = safe("await") { compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle(); runCatching(condition).getOrDefault(false)
    } }
    private fun awaitStage(stage: String, condition: () -> Boolean) = safe(stage) { compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle(); condition()
    } }
    private fun count(tag: String) = safe("node-count") {
        compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
    }
    private fun click(tag: String) = safe("click") { compose.onNodeWithTag(tag, useUnmergedTree = true).performClick() }


    private fun mount() {
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        compose.runOnUiThread {
            refresh = BrowserSettingsMenu.addBrowserLink(root, activity,
                newHintReporter = { { _, _ -> } }, pairingProcessorFactory = ::factory,
                requestLocalNetwork = {})
            activity.setContentView(root)
            controller.windowFocusChanged(true)
        }
        await { activity.hasWindowFocus() && count("browser-pairing-action") == 1 && count("browser-link-copy-action") == 1 }
    }

    private fun open(): View {
        click("browser-pairing-action")
        await { count("browser-pairing-dialog") == 1 && count("browser-pairing-confirm") == 1 }
        val windows = ShadowDialog.getShownDialogs().filter { it.isShowing }
        assertEquals(1, windows.size)
        val decor = requireNotNull(windows.single().window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && count("browser-pairing-confirm") == 1 }
        return decor
    }

    private fun regainMainFocus() {
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await { activity.hasWindowFocus() && count("browser-pairing-action") == 1 }
    }

    private fun confirm() {
        click("browser-pairing-confirm")
        await { count("browser-pairing-dialog") == 0 }
    }

    @Test fun cancelKeepsStateAndConfirmRefreshesActualCardAndClipboard() {
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        open()
        click("browser-pairing-cancel")
        await { count("browser-pairing-dialog") == 0 }
        assertTrue(before == TeslaBrowserLink.pairingCode(app))
        regainMainFocus()
        open()
        confirm()
        assertTrue(before != TeslaBrowserLink.pairingCode(app))
        regainMainFocus()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        compose.runOnUiThread { clipboard.clearPrimaryClip() }
        click("browser-link-copy-action")
        // Feedback is rendered only after the real SDK interceptor invokes onCopy successfully.
        awaitStage("copy-sdk-success-feedback") {
            count("browser-link-copy-feedback") == 1 &&
                compose.onAllNodes(hasText(activity.getString(R.string.settings_browser_link_copied)))
                    .fetchSemanticsNodes().size == 1
        }
        awaitStage("clipboard-present") { clipboard.hasPrimaryClip() }
        val copied = safe("clipboard-read") { requireNotNull(clipboard.primaryClip).getItemAt(0).text.toString() }
        val matchingFields = safe("fragment-parse") {
            codeFields(requireNotNull(android.net.Uri.parse(copied).encodedFragment))
        }
        assertTrue("fragment must contain exactly one code field", matchingFields.size == 1)
        val copiedCode = matchingFields.single()
        assertTrue(copiedCode == TeslaBrowserLink.pairingCode(app))
        assertTrue(copiedCode != before)
        assertTrue(clipboard.primaryClip!!.description.extras?.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE) == true)
    }

    @Test fun dialogSurvivesRoutineCardRebuildAndStillConfirms() {
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        open()
        compose.runOnUiThread { refresh() }
        await { count("browser-pairing-dialog") == 1 && count("browser-pairing-action") == 1 }
        confirm()
        assertTrue(before != TeslaBrowserLink.pairingCode(app))
    }

    @Test fun queuedOpenIsRetiredByCardRebuildAndFreshActionStillWorks() {
        heldEvent = "open_pairing"
        mount()
        click("browser-pairing-action")
        await { entered.get() == 1 }
        compose.runOnUiThread { refresh() }
        release.complete(Unit)
        await { delivered.get() >= 1 && count("browser-pairing-action") == 1 }
        assertEquals(0, count("browser-pairing-dialog"))
        heldEvent = null
        open()
        click("browser-pairing-cancel")
        await { count("browser-pairing-dialog") == 0 }
    }

    @Test fun queuedConfirmCannotCrossCardReplacementButDialogCanRetry() {
        heldEvent = "reset_pairing"
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        open()
        click("browser-pairing-confirm")
        await { entered.get() == 1 }
        compose.runOnUiThread { refresh() }
        release.complete(Unit)
        await { delivered.get() >= 2 && count("browser-pairing-action") == 1 }
        assertTrue(before == TeslaBrowserLink.pairingCode(app))
        assertEquals(1, count("browser-pairing-dialog"))
        heldEvent = null
        confirm()
        assertTrue(before != TeslaBrowserLink.pairingCode(app))
    }

    @Test fun queuedOpenIsRetiredAcrossWindowFocusAba() {
        heldEvent = "open_pairing"
        mount()
        click("browser-pairing-action")
        await { entered.get() == 1 }
        compose.runOnUiThread { controller.windowFocusChanged(false); controller.windowFocusChanged(true) }
        release.complete(Unit)
        await { delivered.get() >= 1 }
        assertEquals(0, count("browser-pairing-dialog"))
        heldEvent = null
        open()
    }

    @Test fun sdkActionsStayLocalAndOutboundObserverHasPositiveControl() {
        heldEvent = "reset_pairing"
        mount()
        open()
        click("browser-pairing-confirm")
        await { entered.get() == 1 }
        await { processors.size >= 2 && processors.all { it.subscribed.isCompleted } }
        val active = processors.toList()
        active.forEach { it.processor.processError(A2uiClientErrorMessage("pairing-test-barrier", "test", "test", emptyMap())) }
        await { active.all { it.barrier.isCompleted } }
        assertTrue(active.all { it.outbound.size == 1 && it.outbound.single() is A2uiClientErrorMessage })
        assertTrue(actions.any { it.eventName == "open_pairing" })
        assertTrue(actions.any { it.eventName == "reset_pairing" })
        assertTrue(actions.all { action ->
            action.context.keys == setOf("nonce") && (action.context["nonce"] as? String)?.let {
                runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
            } == true
        })
        assertTrue(active.flatMap { it.inbound }.filterIsInstance<A2uiCreateSurfaceMessage>().all { !it.shouldSendDataModel })
        assertTrue(active.flatMap { it.inbound }.any { it is A2uiUpdateComponentsMessage })
        assertTrue(active.flatMap { it.inbound }.all { it is A2uiCreateSurfaceMessage || it is A2uiUpdateComponentsMessage })
        assertTrue(active.flatMap { it.inbound }.filterIsInstance<A2uiUpdateComponentsMessage>()
            .all { message -> message.components.all { it.properties.isEmpty() } })
        release.complete(Unit)
        await { count("browser-pairing-dialog") == 0 }
        assertTrue(active.all { it.outbound.size == 1 })
    }

    @Test fun pendingOpenCannotDispatchTwiceAndReportsDisabledSemantics() {
        heldEvent = "open_pairing"
        mount()
        click("browser-pairing-action")
        await { entered.get() == 1 }
        val node = safe("pending-open-semantics") {
            compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true).fetchSemanticsNode()
        }
        assertTrue("A pending open should expose disabled semantics", node.config.contains(SemanticsProperties.Disabled))
        safe("repeated-pending-click") {
            compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick) { it() }
        }
        assertEquals(1, entered.get())
        release.complete(Unit)
        await { delivered.get() == 1 && count("browser-pairing-dialog") == 1 }
    }

    private fun collectorEndsWhenHostLeaves(destroy: Boolean) {
        mount()
        await { processors.any { it.started.isCompleted && it.processor.activeSurfaces.value.isNotEmpty() } }
        val started = processors.filter { it.started.isCompleted }
        assertTrue(started.isNotEmpty())
        compose.runOnUiThread {
            if (destroy) { controller.pause().stop().destroy(); destroyed = true }
            else activity.setContentView(View(activity))
        }
        await { started.all { it.completed.isCompleted } }
        assertTrue(started.all { it.processor.activeSurfaces.value.isEmpty() })
    }

    @Test fun actualCollectorEndsAfterDetach() = collectorEndsWhenHostLeaves(false)
    @Test fun actualCollectorEndsAfterDestroy() = collectorEndsWhenHostLeaves(true)

    @Test fun nonCooperativeOldConfirmCannotChangeStateAfterDetach() {
        heldEvent = "reset_pairing"
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        open()
        click("browser-pairing-confirm")
        await { entered.get() == 1 }
        val started = processors.filter { it.started.isCompleted }
        compose.runOnUiThread { activity.setContentView(View(activity)) }
        release.complete(Unit)
        await { delivered.get() >= 2 && started.all { it.completed.isCompleted } }
        assertTrue(before == TeslaBrowserLink.pairingCode(app))
    }

    @Test fun confirmDoesNotAlterPersistedTrustOrCarPlayIdentity() {
        val key = requireNotNull(ReceiverDeviceTrust.fingerprint(ByteArray(32) { it.toByte() }))
        val pairing = app.getSharedPreferences("xcertplay_airplay", 0)
        pairing.edit().putString("pairing_id", "keep-carplay").putString("browser_pairing_code", "keep-browser").commit()
        AirPlayDeviceTrustStore(app).remember(key)
        val before = pairing.all.toMap()
        try {
            mount()
            open()
            confirm()
            assertTrue(before == pairing.all)
            assertTrue(AirPlayDeviceTrustStore(app).contains(key))
        } finally { AirPlayDeviceTrustStore.forgetAll(app) }
    }

    @Test fun backDismissalDoesNotReset() {
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        open()
        compose.runOnUiThread { ShadowDialog.getShownDialogs().single { it.isShowing }.onBackPressed() }
        await { count("browser-pairing-dialog") == 0 }
        assertTrue(before == TeslaBrowserLink.pairingCode(app))
    }

    @Test fun dialogLosingFocusRetiresItsPendingConfirmation() {
        heldEvent = "reset_pairing"
        mount()
        val before = TeslaBrowserLink.pairingCode(app)
        val decor = open()
        click("browser-pairing-confirm")
        await { entered.get() == 1 }
        compose.runOnUiThread {
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(false)
        }
        await { count("browser-pairing-dialog") == 0 }
        release.complete(Unit)
        await { delivered.get() >= 2 }
        assertTrue(before == TeslaBrowserLink.pairingCode(app))
    }


    /** Main page is still attached and resumed when dispose retires the pending real SDK event. */
    @Test fun mainPageDisposeRetiresOldConfirmBeforeViewDetachAndNewPageCanConfirm() {
        heldEvent = "reset_pairing"
        val before = TeslaBrowserLink.pairingCode(app)
        fun newPage() = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            pairingProcessorFactory = ::factory)
        var page = newPage()
        try {
            compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
            await { activity.hasWindowFocus() && page.view.isAttachedToWindow && count("browser-pairing-action") == 1 }
            fun revealAction() {
                val node = safe("main-page-action-position") {
                    compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true).fetchSemanticsNode()
                }
                val scroll = page.view as android.widget.ScrollView
                val location = IntArray(2)
                compose.runOnUiThread {
                    scroll.getLocationInWindow(location)
                    scroll.scrollTo(0, (scroll.scrollY + node.positionInWindow.y.toInt() - location[1] - 24).coerceAtLeast(0))
                }
                safe("main-page-idle") { compose.waitForIdle() }
                val after = safe("main-page-action-visible") {
                    compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true).fetchSemanticsNode()
                }
                val viewport = Rect()
                assertTrue(scroll.getGlobalVisibleRect(viewport))
                val screen = IntArray(2); val window = IntArray(2)
                activity.window.decorView.getLocationOnScreen(screen)
                activity.window.decorView.getLocationInWindow(window)
                viewport.offset(window[0] - screen[0], window[1] - screen[1])
                assertTrue(after.boundsInWindow.top >= viewport.top && after.boundsInWindow.bottom <= viewport.bottom)
            }
            revealAction()
            open()
            click("browser-pairing-confirm")
            await { entered.get() == 1 }
            compose.runOnUiThread { page.dispose() }
            assertTrue(page.view.isAttachedToWindow && activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
            release.complete(Unit)
            await { delivered.get() >= 2 }
            assertTrue(before == TeslaBrowserLink.pairingCode(app))
            assertTrue(page.view.isAttachedToWindow)
            heldEvent = null
            page = newPage()
            compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
            await { activity.hasWindowFocus() && page.view.isAttachedToWindow && count("browser-pairing-action") == 1 }
            revealAction()
            open()
            confirm()
            assertTrue(before != TeslaBrowserLink.pairingCode(app))
        } finally { compose.runOnUiThread { page.dispose() } }
    }


    @Test fun pendingOpenDisablesThenFocusAbaRetiresItAndFreshClickWorks() {
        heldEvent = "open_pairing"
        mount()
        click("browser-pairing-action")
        await { entered.get() == 1 }
        await {
            compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true)
                .fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
        }
        compose.runOnUiThread { controller.windowFocusChanged(false); controller.windowFocusChanged(true) }
        release.complete(Unit)
        await { delivered.get() >= 1 && count("browser-pairing-action") == 1 }
        assertEquals(0, count("browser-pairing-dialog"))
        await {
            !compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true)
                .fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
        }
        heldEvent = null
        open()
        click("browser-pairing-cancel")
        await { count("browser-pairing-dialog") == 0 }
    }


    @Test fun pendingOpenIsDisabledAndReplacementRowIsEnabledBeforeOldDelivery() {
        heldEvent = "open_pairing"
        mount()
        click("browser-pairing-action")
        await { entered.get() == 1 }
        await {
            compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true)
                .fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
        }
        compose.runOnUiThread { refresh() }
        await {
            count("browser-pairing-action") == 1 &&
                !compose.onNodeWithTag("browser-pairing-action", useUnmergedTree = true)
                    .fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
        }
        release.complete(Unit)
        await { delivered.get() >= 1 }
        assertEquals(0, count("browser-pairing-dialog"))
        heldEvent = null
        open()
        click("browser-pairing-cancel")
        await { count("browser-pairing-dialog") == 0 }
    }


    private fun codeFields(fragment: String): List<String> = fragment.split('&').mapNotNull { part ->
        val split = part.indexOf('=')
        if (split <= 0) null else android.net.Uri.decode(part.substring(0, split)) to
            android.net.Uri.decode(part.substring(split + 1))
    }.filter { it.first == "c" }.map { it.second }

}
