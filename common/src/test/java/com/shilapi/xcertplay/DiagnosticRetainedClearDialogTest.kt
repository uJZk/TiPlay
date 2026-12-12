package com.shilapi.xcertplay

import android.app.Dialog
import android.content.ContextWrapper
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticRetainedClearDialogTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val probe by lazy { DiagnosticLogComposeProbe(compose) }
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val retained get() = File(app.filesDir, "logs/raw-traffic-dialog-test.tsv.zst")
    private val report get() = File(app.filesDir, "diagnostic-reports/dialog-test.zip")

    @Before fun setup() {
        DiagnosticLogs.resetForTest()
        previousMode = AirPlayPersistence.loadRunMode(app)
        app.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        controller = probe.startHost()
        DiagnosticLogActions.hostResumed(activity)
        activity.resources.configuration.fontScale = 1.5f
        @Suppress("DEPRECATION")
        activity.resources.displayMetrics.scaledDensity = activity.resources.displayMetrics.density * 1.5f
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
        retained.parentFile!!.mkdirs(); retained.writeText("retained")
        report.parentFile!!.mkdirs(); report.writeText("keep")
    }

    @After fun cleanup() {
        try {
            await { !DiagnosticLogActions.busy }
            if (!DiagnosticLogActions.runWhenIdle {}) {
                compose.runOnUiThread { DiagnosticLogActions.presentPending(activity) }
                val outcome = DiagnosticOutcomeComposeProbe(compose)
                outcome.close(outcome.dialog())
            }
            await { DiagnosticLogActions.runWhenIdle {} }
        } finally {
            try {
                AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
                RawTraffic.clear(); DiagnosticLogs.resetForTest(); report.delete()
                DiagnosticLogActions.hostPaused(activity)
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) controller.destroy()
            } finally { AirPlayPersistence.saveRunMode(app, previousMode) }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); condition()
    }

    private fun belongsTo(dialog: Dialog, activity: ComponentActivity): Boolean {
        var context = dialog.context
        repeat(16) {
            if (context === activity) return true
            val base = (context as? ContextWrapper)?.baseContext ?: return false
            if (base === context) return false
            context = base
        }
        return false
    }

    private fun inDialog(dialog: Dialog) = SemanticsMatcher("belongs to recovered result") { node ->
        val decor = dialog.window?.decorView
        var view = node.root as? View
        var found = false
        while (view != null) {
            if (view === decor) { found = true; break }
            view = view.parent as? View
        }
        found
    }

    /** Verify the retained success in its new host and acknowledge any result dialog. */
    private fun acknowledgeRecoveredIfNeeded(host: ComponentActivity, toastCount: Int) {
        var result: Dialog? = null
        val success = host.getString(R.string.settings_capture_clear_retained_success)
        await {
            result = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing && belongsTo(it, host) &&
                it is ComponentDialog && compose.onAllNodes(
                    hasTestTag("diagnostic-error-message") and hasText(success) and inDialog(it),
                    useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            result != null
        }
        assertEquals("the phone result must not use a Toast", toastCount, ShadowToast.shownToastCount())
        assertFalse("the recovered result remains pending until the user closes it", DiagnosticLogActions.runWhenIdle {})
        val dialog = requireNotNull(result)
        DiagnosticSavedComposeProbe(compose).focus(dialog)
        compose.onNode(hasTestTag("diagnostic-error-close") and inDialog(dialog), useUnmergedTree = true)
            .assertIsDisplayed().performClick()
        await { !dialog.isShowing && DiagnosticLogActions.runWhenIdle {} }
    }

    @Test fun standardDialogHasReachableIndependentClearActionAndWaitsForClick() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val selected = mutableListOf<DiagnosticLogAction>()
        val logs = DiagnosticLogDialog(activity, prepareClear = { completion ->
            selected += DiagnosticLogAction.RETRY_CLEAR
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR, sharePrepared = completion, execute = { context, selectedAction ->
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                DiagnosticLogActions.execute(context, selectedAction)
            })
        })
        try {
            val dialog = probe.show(logs)
            val density = activity.resources.displayMetrics.density
            val controls = listOf("clear", "save", "share", "close")
            for (name in controls) {
                assertEquals(1, probe.count(name))
                probe.scrollTo(name)
                val node = probe.node(name)
                assertTrue("$name must be at least 48dp", node.size.height >= 48f * density - 1f)
                assertTrue("$name must not be clipped", node.boundsInWindow.width + 1f >= node.size.width &&
                    node.boundsInWindow.height + 1f >= node.size.height)
                val decor = requireNotNull(dialog.window).decorView
                val origin = IntArray(2); compose.runOnUiThread { decor.getLocationInWindow(origin) }
                assertTrue("$name must fit horizontally in the dialog", node.positionInWindow.x >= origin[0] - 1f &&
                    node.positionInWindow.x + node.size.width <= origin[0] + decor.width + 1f)
                assertTrue("$name must fit vertically in the dialog", node.positionInWindow.y >= origin[1] - 1f &&
                    node.positionInWindow.y + node.size.height <= origin[1] + decor.height + 1f)
            }
            // Exercise actual content overflow without changing user data. The action area
            // must remain reachable and fixed while only the long description scrolls.
            val presentation = DiagnosticLogDialog::class.java.getDeclaredField("phoneDialog").apply { isAccessible = true }
                .get(logs) as A2uiDiagnosticLogDialog
            val longStatus = (activity.getString(R.string.settings_capture_clear_retained_description) + "\n").repeat(8)
            compose.runOnUiThread { presentation.setStatus(longStatus) }
            await {
                val range = probe.node("content-scroll").config[SemanticsProperties.VerticalScrollAxisRange]
                range.maxValue() > range.value()
            }
            val before = probe.node("content-scroll").config[SemanticsProperties.VerticalScrollAxisRange]
            val actionsTop = probe.node("actions-scroll").positionInWindow.y
            val scroll = requireNotNull(probe.node("content-scroll").config[SemanticsActions.ScrollBy].action)
            compose.runOnIdle { assertTrue(scroll(0f, before.maxValue())) }
            await { probe.node("content-scroll").config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f }
            assertEquals("the action area must not move when the body scrolls", actionsTop,
                probe.node("actions-scroll").positionInWindow.y, 1f)
            for (name in controls) {
                probe.scrollTo(name)
                assertTrue("$name remains fully reachable", probe.node(name).boundsInWindow.height + 1f >= probe.node(name).size.height)
            }
            assertTrue(retained.exists()); assertFalse(DiagnosticLogActions.busy); assertTrue(selected.isEmpty())
            val toastCount = ShadowToast.shownToastCount()
            probe.click("clear")
            await { selected.size == 1 && entered.count == 0L }
            assertEquals(listOf(DiagnosticLogAction.RETRY_CLEAR), selected)
            assertTrue(DiagnosticLogActions.busy); assertTrue(retained.exists())
            assertTrue("the triggering control stays available for its result", dialog.isShowing && presentation.isShowing)
            probe.assertDisabled("clear")
            // A second operation cannot be accepted while the first worker is held.
            assertFalse(DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.SAVE,
                execute = { _, _ -> attempts.incrementAndGet(); null }))
            assertEquals(0, attempts.get()); assertEquals(1, selected.size)
            release.countDown()
            await { !DiagnosticLogActions.busy && !retained.exists() && probe.count("clear-feedback") == 1 }
            probe.assertText(activity.getString(R.string.settings_capture_clear_retained_success))
            val clear = probe.node("clear"); val feedback = probe.node("clear-feedback")
            assertTrue("the result follows the trigger", feedback.positionInWindow.y >=
                clear.positionInWindow.y + clear.size.height - 1f)
            probe.scrollTo("clear-feedback")
            val visible = probe.node("clear-feedback")
            val decor = requireNotNull(dialog.window).decorView
            val origin = IntArray(2); compose.runOnUiThread { decor.getLocationInWindow(origin) }
            assertTrue("feedback is not clipped by Compose ancestors", visible.boundsInWindow.width + 1f >= visible.size.width &&
                visible.boundsInWindow.height + 1f >= visible.size.height)
            assertTrue("feedback fits horizontally in the actual window", visible.positionInWindow.x >= origin[0] - 1f &&
                visible.positionInWindow.x + visible.size.width <= origin[0] + decor.width + 1f)
            assertTrue("feedback fits vertically in the actual window", visible.positionInWindow.y >= origin[1] - 1f &&
                visible.positionInWindow.y + visible.size.height <= origin[1] + decor.height + 1f)
            assertEquals("the live clear result is not shown as a Toast", toastCount, ShadowToast.shownToastCount())
            assertTrue("accepting the inline result releases the outcome", DiagnosticLogActions.runWhenIdle {})
            assertTrue(report.exists()); assertFalse(RawTraffic.enabled)
            probe.click("close"); await { !dialog.isShowing }
        } finally { release.countDown(); await { !DiagnosticLogActions.busy }; probe.close(logs) }
    }

    @Test(timeout = 25_000) fun failedClearStaysBelowItsTriggerUntilAcknowledged() {
        val operations = AtomicInteger()
        val privateDetail = "synthetic-private-error-detail"
        val logs = DiagnosticLogDialog(activity, prepareClear = { completion ->
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR, sharePrepared = completion) { _, _ ->
                operations.incrementAndGet()
                throw IllegalStateException(privateDetail)
            }
        })
        try {
            val source = probe.show(logs)
            val toastCount = ShadowToast.shownToastCount()
            probe.click("clear")
            await { !DiagnosticLogActions.busy && probe.count("clear-feedback") == 1 }
            probe.assertText(activity.getString(R.string.settings_capture_clear_retained_failed))
            val clear = probe.node("clear"); val feedback = probe.node("clear-feedback")
            assertTrue("failure follows the actual trigger", feedback.positionInWindow.y >=
                clear.positionInWindow.y + clear.size.height - 1f)
            assertEquals("exception details must not be exposed", 0, compose.onAllNodes(
                hasText(privateDetail, substring = true) and inDialog(source), useUnmergedTree = true)
                .fetchSemanticsNodes().size)
            assertTrue(retained.exists()); assertTrue(report.exists())
            assertEquals(1, operations.get()); assertEquals(toastCount, ShadowToast.shownToastCount())
            assertFalse("the error is pending until explicitly closed", DiagnosticLogActions.runWhenIdle {})
            probe.click("clear-feedback-close")
            await { probe.count("clear-feedback") == 0 && DiagnosticLogActions.runWhenIdle {} }
            assertTrue(source.isShowing)
            probe.click("close")
            await { !source.isShowing }
        } finally { probe.close(logs) }
    }

    private fun clearRemainsUsableAfterHandoff(pauseSource: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val operations = AtomicInteger()
        var next: ActivityController<ComponentActivity>? = null
        var paused = false
        val logs = DiagnosticLogDialog(activity, prepareClear = { completion ->
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR, sharePrepared = completion) { context, action ->
                if (operations.incrementAndGet() == 1) {
                    entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                }
                DiagnosticLogActions.execute(context, action)
            }
        })
        try {
            val source = probe.show(logs)
            probe.click("clear")
            await { entered.count == 0L && DiagnosticLogActions.busy }
            probe.assertDisabled("clear")
            if (pauseSource) {
                compose.runOnUiThread { DiagnosticLogActions.hostPaused(activity); controller.pause() }
                paused = true
            }
            next = probe.startHost()
            val other = requireNotNull(next).get()
            compose.runOnUiThread { DiagnosticLogActions.hostResumed(other) }
            assertTrue("the receiving host is resumed", other.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            if (pauseSource) assertFalse("the source was paused", activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            else assertTrue("both hosts are resumed", activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            val toastCount = ShadowToast.shownToastCount()
            release.countDown()
            await { !DiagnosticLogActions.busy }
            acknowledgeRecoveredIfNeeded(other, toastCount)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("the retained outcome never needs a Toast", toastCount, ShadowToast.shownToastCount())
            assertEquals("the accepted worker must not run twice", 1, operations.get())
            assertFalse(retained.exists()); assertTrue(report.exists())
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(other); requireNotNull(next).pause().stop().destroy() }
            next = null
            compose.runOnUiThread {
                if (paused) { controller.resume(); paused = false }
                DiagnosticLogActions.hostResumed(activity)
            }
            assertTrue("a still-live source window must not be stranded busy", source.isShowing)
            probe.attach(source)
            await { !probe.node("clear").config.contains(SemanticsProperties.Disabled) }
            probe.click("clear")
            await { operations.get() == 2 && probe.count("clear-feedback") == 1 }
            probe.assertText(activity.getString(R.string.settings_capture_clear_retained_success))
            assertTrue(DiagnosticLogActions.runWhenIdle {})
            probe.click("close")
            await { !source.isShowing }
        } finally {
            release.countDown()
            await { !DiagnosticLogActions.busy }
            probe.close(logs)
            next?.let { controller -> compose.runOnUiThread {
                DiagnosticLogActions.hostPaused(controller.get()); controller.pause().stop().destroy()
            } }
            if (paused) compose.runOnUiThread { controller.resume(); DiagnosticLogActions.hostResumed(activity) }
        }
    }

    @Test(timeout = 25_000) fun pausedClearSourceIsUsableAfterAnotherHostReceivesTheResult() {
        clearRemainsUsableAfterHandoff(pauseSource = true)
    }

    @Test(timeout = 25_000) fun simultaneousClearSourceIsUsableAfterAnotherHostReceivesTheResult() {
        clearRemainsUsableAfterHandoff(pauseSource = false)
    }

    @Test(timeout = 25_000) fun closingClearSourceKeepsItsCompletedResultUntilAHostAcknowledgesIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val operations = AtomicInteger()
        var paused = false
        val logs = DiagnosticLogDialog(activity, prepareClear = { completion ->
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR, sharePrepared = completion) { context, action ->
                operations.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                DiagnosticLogActions.execute(context, action)
            }
        })
        try {
            val source = probe.show(logs)
            probe.click("clear")
            await { entered.count == 0L && DiagnosticLogActions.busy }
            probe.close(logs)
            await { !source.isShowing }
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(activity); controller.pause() }
            paused = true
            val toastCount = ShadowToast.shownToastCount()
            release.countDown()
            await { !DiagnosticLogActions.busy }
            assertFalse("no host can consume a result while the source is paused", DiagnosticLogActions.runWhenIdle {})
            assertEquals(1, operations.get()); assertFalse(retained.exists()); assertTrue(report.exists())
            compose.runOnUiThread { controller.resume(); paused = false; DiagnosticLogActions.hostResumed(activity) }
            acknowledgeRecoveredIfNeeded(activity, toastCount)
            assertTrue("explicitly closing the recovered result acknowledges it", DiagnosticLogActions.runWhenIdle {})
            assertFalse("the retired source stays closed", source.isShowing)
        } finally {
            release.countDown()
            await { !DiagnosticLogActions.busy }
            probe.close(logs)
            if (paused) compose.runOnUiThread { controller.resume(); DiagnosticLogActions.hostResumed(activity) }
        }
    }

    @Test fun capturedClearActionCannotRunAfterDialogIsDismissedAndReopened() {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val oldCalls = AtomicInteger()
        val newCalls = AtomicInteger()
        val factory = { catalog: androidx.a2ui.compose.ui.A2uiCatalog, handler: A2uiActionInterceptor ->
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction && action.eventName == "diagnostic_log_clear" && !captured.isCompleted) {
                        captured.complete(Unit)
                        return withContext(NonCancellable) {
                            release.await()
                            try { handler.onInterceptAction(action) } finally { processed.incrementAndGet() }
                        }
                    }
                    return handler.onInterceptAction(action)
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
        val old = A2uiDiagnosticLogDialog(activity, debug = false,
            onAction = { action -> if (action == DiagnosticLogAction.RETRY_CLEAR) oldCalls.incrementAndGet(); false },
            onDismissed = {}, processorFactory = factory)
        var fresh: A2uiDiagnosticLogDialog? = null
        try {
            lateinit var firstDialog: ComponentDialog
            compose.runOnUiThread { firstDialog = old.show() }
            probe.attach(firstDialog)
            probe.click("clear")
            await { captured.isCompleted }
            compose.runOnUiThread { old.dismiss() }
            await { !firstDialog.isShowing }
            fresh = A2uiDiagnosticLogDialog(activity, debug = false,
                onAction = { action -> if (action == DiagnosticLogAction.RETRY_CLEAR) newCalls.incrementAndGet(); false },
                onDismissed = {}, processorFactory = factory)
            lateinit var secondDialog: ComponentDialog
            compose.runOnUiThread { secondDialog = requireNotNull(fresh).show() }
            probe.attach(secondDialog)
            release.complete(Unit)
            await { processed.get() == 1 }
            assertEquals("the captured old action must not clear anything", 0, oldCalls.get())
            assertEquals("the old action must not reach the replacement", 0, newCalls.get())
            assertTrue(retained.exists()); assertTrue(report.exists())
            probe.click("clear")
            await { newCalls.get() == 1 }
            assertEquals(0, oldCalls.get())
        } finally {
            release.complete(Unit)
            compose.runOnUiThread { old.dismiss(); fresh?.dismiss() }
        }
    }

    @Test fun busyRetryShowsFeedbackAndKeepsDialogOpen() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var started = false
        val logs = DiagnosticLogDialog(activity)
        try {
            val dialog = probe.show(logs)
            started = DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.SAVE,
                execute = { _, _ -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); null })
            assertTrue(started); assertTrue(entered.await(2, TimeUnit.SECONDS))
            probe.click("clear")
            await { probe.count("clear-feedback") == 1 }
            probe.assertText(activity.getString(R.string.settings_capture_clear_retained_busy))
            assertTrue(dialog.isShowing); assertTrue(retained.exists())
            val button = probe.node("clear"); val feedback = probe.node("clear-feedback")
            assertTrue("feedback follows its trigger", feedback.positionInWindow.y >= button.positionInWindow.y + button.size.height - 1f)
            probe.scrollTo("clear-feedback")
            val visible = probe.node("clear-feedback")
            val decor = requireNotNull(dialog.window).decorView
            val origin = IntArray(2); compose.runOnUiThread { decor.getLocationInWindow(origin) }
            assertTrue("feedback is not clipped by Compose ancestors", visible.boundsInWindow.width + 1f >= visible.size.width &&
                visible.boundsInWindow.height + 1f >= visible.size.height)
            assertTrue("feedback fits horizontally in the actual window", visible.positionInWindow.x >= origin[0] - 1f &&
                visible.positionInWindow.x + visible.size.width <= origin[0] + decor.width + 1f)
            assertTrue("feedback fits vertically in the actual window", visible.positionInWindow.y >= origin[1] - 1f &&
                visible.positionInWindow.y + visible.size.height <= origin[1] + decor.height + 1f)
        } finally {
            release.countDown()
            if (started) await { !DiagnosticLogActions.busy && DiagnosticLogActions.runWhenIdle {} }
            probe.close(logs)
        }
    }

    @Test fun debugDialogDoesNotOfferRetainedClearOrDeleteAnything() {
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
        val actions = mutableListOf<DiagnosticLogAction>()
        val logs = DiagnosticLogDialog(activity, perform = { actions += it })
        try {
            probe.show(logs)
            assertEquals(0, probe.count("clear"))
            assertTrue(retained.exists()); assertTrue(report.exists()); assertTrue(RawTraffic.enabled); assertTrue(actions.isEmpty())
        } finally { probe.close(logs) }
    }

    @Test fun inactiveCaptureShowsClearEvenIfPreferenceSaysDebug() {
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
        RawTraffic.configure(File(app.filesDir, "logs/raw-traffic-inactive-dialog.tsv.zst"), false, compressed = true)
        val logs = DiagnosticLogDialog(activity)
        try {
            probe.show(logs)
            assertEquals(1, probe.count("clear"))
            assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
            assertFalse(RawTraffic.enabled); assertTrue(retained.exists())
        } finally { probe.close(logs) }
    }
}
