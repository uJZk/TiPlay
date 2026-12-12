package com.shilapi.xcertplay

import android.app.Dialog
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

/** Synthetic status resource and simulated window focus; no diagnostic contents are read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiDiagnosticOutcomeDialogTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val probe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private var dialog: Dialog? = null

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        compose.runOnUiThread { activity.setContentView(FrameLayout(activity)); controller.windowFocusChanged(true) }
    }

    @After fun cleanup() {
        compose.runOnUiThread {
            dialog?.takeIf { it.isShowing }?.dismiss()
            if (!activity.isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test fun closeDispatchesOnlyOpaqueTicketAndAcknowledgesOnce() {
        val event = AtomicReference<A2uiEventAction>()
        val acknowledged = AtomicInteger()
        val dismissed = AtomicInteger()
        compose.runOnUiThread {
            dialog = A2uiDiagnosticOutcomeDialog(activity, R.string.settings_logs_action_failed,
                onAcknowledged = { acknowledged.incrementAndGet() }, onDismissed = { dismissed.incrementAndGet() },
                processorFactory = { catalog, handler ->
                    val observer = object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction) event.set(action)
                            return handler.onInterceptAction(action)
                        }
                    }
                    A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(observer))
                }).show()
        }
        val shown = probe.dialog()
        assertSame(dialog, shown)
        probe.assertMessage(shown, activity.getString(R.string.settings_logs_action_failed))
        val message = compose.onNodeWithTag("diagnostic-error-message", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val close = compose.onNodeWithTag("diagnostic-error-close", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        assertTrue("The page-wide outcome must precede the action", message.bottom <= close.top + 1f)
        assertEquals(0, acknowledged.get())
        probe.close(shown)
        probe.await { acknowledged.get() == 1 && dismissed.get() == 1 }
        val captured = requireNotNull(event.get())
        assertEquals("close_diagnostic_error", captured.eventName)
        assertEquals(setOf("ticket"), captured.context.keys)
        assertTrue(captured.context["ticket"] is String)
        assertFalse(captured.context.toString().contains(activity.getString(R.string.settings_logs_action_failed)))
    }

    @Test fun pausedOldSdkActionCannotAcknowledgeOutcomeReclaimedByNewHost() {
        val coordinator = DiagnosticOutcomeCoordinator()
        val outcomeId = requireNotNull(coordinator.tryStart(DiagnosticLogAction.STOP_EXPORT))
        assertTrue(coordinator.complete(outcomeId, DiagnosticOutcomeCoordinator.Status.CANCELLED))
        val oldToken = coordinator.newHost()
        assertEquals(outcomeId, coordinator.claim(oldToken)?.id)
        val entered = AtomicInteger()
        val returned = AtomicInteger()
        val oldAcknowledged = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        var nextController: ActivityController<ComponentActivity>? = null
        var nextDialog: Dialog? = null
        var oldPaused = false
        try {
            compose.runOnUiThread {
                dialog = A2uiDiagnosticOutcomeDialog(activity, R.string.settings_report_cancelled,
                    onAcknowledged = { oldAcknowledged.incrementAndGet(); coordinator.acknowledge(oldToken, outcomeId) },
                    onDismissed = { coordinator.release(oldToken, outcomeId) },
                    processorFactory = { catalog, handler ->
                        val held = object : A2uiActionInterceptor {
                            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                                if (action is A2uiEventAction) {
                                    entered.incrementAndGet()
                                    // Deliberately retain the captured SDK callback to test stale delivery.
                                    return withContext(NonCancellable) {
                                        gate.await()
                                        handler.onInterceptAction(action).also { returned.incrementAndGet() }
                                    }
                                }
                                return handler.onInterceptAction(action)
                            }
                        }
                        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(held))
                    }).show()
            }
            val oldDialog = probe.dialog()
            probe.clickClose(oldDialog)
            probe.await { entered.get() == 1 }
            compose.runOnUiThread { controller.pause(); oldPaused = true; oldDialog.dismiss() }
            probe.await { !oldDialog.isShowing }

            val nextToken = coordinator.newHost()
            var claimed = false
            probe.await { if (!claimed) claimed = coordinator.claim(nextToken)?.id == outcomeId; claimed }
            val secondController = Robolectric.buildActivity(ComponentActivity::class.java)
            nextController = secondController
            secondController.get().setTheme(R.style.Theme_TiPlayNative)
            secondController.setup().visible()
            val next = secondController.get()
            compose.runOnUiThread {
                next.setContentView(FrameLayout(next))
                secondController.windowFocusChanged(true)
                nextDialog = A2uiDiagnosticOutcomeDialog(next, R.string.settings_report_cancelled,
                    onAcknowledged = { coordinator.acknowledge(nextToken, outcomeId) },
                    onDismissed = { coordinator.release(nextToken, outcomeId) }).show()
            }
            val presented = probe.dialog()
            assertSame(nextDialog, presented)
            gate.complete(Unit)
            probe.await { returned.get() == 1 }
            assertEquals("A retired window must not acknowledge the new host's outcome", 0, oldAcknowledged.get())
            assertTrue(coordinator.hasPending())
            assertTrue(presented.isShowing)
            probe.close(presented)
            assertFalse(coordinator.hasPending())
        } finally {
            gate.complete(Unit)
            compose.runOnUiThread {
                nextDialog?.takeIf { it.isShowing }?.dismiss()
                nextController?.let { if (!it.get().isDestroyed) it.pause().stop().destroy() }
                if (oldPaused && !activity.isDestroyed) controller.resume()
            }
        }
    }
}
