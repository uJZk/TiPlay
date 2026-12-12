package com.shilapi.xcertplay

import android.app.Activity
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticAllActionOutcomeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val probe by lazy { DiagnosticSavedComposeProbe(compose) }
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private lateinit var previousMode: CarPlayRunMode
    @Before fun usePhoneMode() {
        val app = RuntimeEnvironment.getApplication()
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
    }
    private fun texts(view: View): List<String> = (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
        (if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList())
    private fun buttons(view: View): List<Button> = if (view is Button) listOf(view)
        else if (view is ViewGroup) (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) } else emptyList()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun awaitWorker() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (DiagnosticLogActions.busy && System.nanoTime() < deadline) Thread.yield()
        assertFalse("worker must finish", DiagnosticLogActions.busy)
        idle()
    }
    private fun closeDialog(activity: Activity, expected: Int) {
        val dialog = outcomeProbe.dialog()
        outcomeProbe.assertMessage(dialog, activity.getString(expected))
        outcomeProbe.close(dialog)
        idle()
    }

    private fun acknowledgeClearSuccess(activity: Activity) {
        val dialog = outcomeProbe.dialog()
        var context = dialog.context
        while (context !== activity && context is ContextWrapper && context.baseContext !== context) {
            context = context.baseContext
        }
        assertSame("the result must belong to the resumed host", activity, context)
        outcomeProbe.assertMessage(dialog, activity.getString(R.string.settings_capture_clear_retained_success))
        assertFalse("success remains pending until explicitly acknowledged", DiagnosticLogActions.runWhenIdle {})
        outcomeProbe.close(dialog)
        idle()
        assertTrue("explicit close acknowledges the outcome", DiagnosticLogActions.runWhenIdle {})
    }

    @After fun clearUnacknowledgedResultFromFailedTest() {
        try {
            awaitWorker()
            val controller = probe.startHost()
            val host = controller.get()
            try {
                if (DiagnosticLogActions.presentPending(host)) {
                    idle()
                    if (DiagnosticLogActions.presentPending(host)) {
                        idle()
                        val dialog = requireNotNull(ShadowDialog.getShownDialogs().lastOrNull { it.isShowing })
                        assertTrue(dialog.isShowing)
                        if (dialog is ComponentDialog) {
                            outcomeProbe.await { outcomeProbe.hasTag(dialog, "diagnostic-error-dialog") || outcomeProbe.hasTag(dialog, "diagnostic-result-dialog") }
                            if (outcomeProbe.hasTag(dialog, "diagnostic-error-dialog")) outcomeProbe.close(dialog)
                            else probe.click(dialog, "close")
                        } else buttons(requireNotNull(dialog.window).decorView).single { it.tag == R.string.close }.performClick()
                        assertFalse(DiagnosticLogActions.presentPending(host))
                    }
                }
            } finally {
                DiagnosticLogActions.hostPaused(host)
                controller.pause().stop().destroy()
            }
        } finally {
            if (::previousMode.isInitialized) {
                AirPlayPersistence.saveRunMode(RuntimeEnvironment.getApplication(), previousMode)
            }
        }
    }

    @Test(timeout = 15000) fun saveAndShareRemainAvailableAfterHostRecreation() {
        for (action in listOf(DiagnosticLogAction.SAVE, DiagnosticLogAction.SHARE)) {
            val oldController = probe.startHost()
            val old = oldController.get()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/synthetic.zip"), mimeType = "application/zip")
            var nextController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
            try {
                DiagnosticLogActions.hostResumed(old)
                DiagnosticLogActions.performTrackedForTest(old, action) { _, _, checkpoint ->
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    checkpoint(report)
                    report
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                DiagnosticLogActions.hostPaused(old)
                oldController.pause().stop().destroy()
                release.countDown()
                awaitWorker()
                assertFalse("pending saved result prevents replacement", DiagnosticLogActions.runWhenIdle { fail("must not run") })
                nextController = probe.startHost()
                val next = nextController.get()
                DiagnosticLogActions.hostResumed(next)
                idle()
                val dialog = probe.savedDialog()
                assertTrue(dialog.isShowing)
                probe.assertText(dialog, report.uri.toString())
                assertNull("a recreated host must not automatically share", shadowOf(next).nextStartedActivity)
                probe.click(dialog, "close")
                idle()
            } finally {
                release.countDown()
                awaitWorker()
                nextController?.let { DiagnosticLogActions.hostPaused(it.get()); it.pause().stop().destroy() }
                if (!old.isDestroyed) { DiagnosticLogActions.hostPaused(old); oldController.pause().stop().destroy() }
            }
        }
    }

    @Test(timeout = 15000) fun successfulRetryIsDeliveredOnceWhenAnotherHostResumes() {
        val firstController = probe.startHost()
        val first = firstController.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.RETRY_CLEAR) { _, _, _ ->
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); null
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
            release.countDown()
            awaitWorker()
            // A pending outcome proves that no host consumed this success.
            assertFalse("success must remain pending before a live host resumes",
                DiagnosticLogActions.runWhenIdle { fail("must not run before delivery") })
            idle()
            secondController = probe.startHost()
            val second = secondController.get()
            DiagnosticLogActions.hostResumed(second)
            idle()
            acknowledgeClearSuccess(second)
            assertFalse("success is not delivered twice", DiagnosticLogActions.presentPending(second))
        } finally {
            release.countDown()
            awaitWorker()
            secondController?.let { DiagnosticLogActions.hostPaused(it.get()); it.pause().stop().destroy() }
            if (!first.isDestroyed) { DiagnosticLogActions.hostPaused(first); firstController.pause().stop().destroy() }
        }
    }

    @Test(timeout = 15000) fun previouslyPausedLiveFixtureDoesNotConsumeAnotherHostsResult() {
        val priorController = probe.startHost()
        val prior = priorController.get()
        val firstController = probe.startHost()
        val first = firstController.get()
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            // An earlier reflection-based fixture may remain alive after teardown,
            // but its diagnostic host has explicitly been paused.
            DiagnosticLogActions.hostResumed(prior)
            DiagnosticLogActions.hostPaused(prior)
            assertFalse(prior.isFinishing)
            assertFalse(prior.isDestroyed)
            DiagnosticLogActions.hostResumed(first)
            assertTrue(DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.RETRY_CLEAR) { _, _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                null
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
            release.countDown()
            awaitWorker()
            assertFalse("paused earlier host must not consume a later result", DiagnosticLogActions.runWhenIdle {})
            secondController = probe.startHost()
            val second = secondController.get()
            DiagnosticLogActions.hostResumed(second)
            idle()
            acknowledgeClearSuccess(second)
        } finally {
            release.countDown()
            awaitWorker()
            secondController?.let { DiagnosticLogActions.hostPaused(it.get()); it.pause().stop().destroy() }
            if (!first.isDestroyed) { DiagnosticLogActions.hostPaused(first); firstController.pause().stop().destroy() }
            DiagnosticLogActions.hostPaused(prior)
            priorController.pause().stop().destroy()
        }
    }

    @Test(timeout = 10000) fun cancelledRetryAfterSideEffectReportsUnknownAndAllowsExplicitRetryAfterAcknowledgement() {
        val controller = probe.startHost()
        val activity = controller.get()
        val sideEffect = AtomicBoolean()
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.RETRY_CLEAR) { _, _, _ ->
                sideEffect.set(true)
                throw CancellationException("synthetic")
            }
            awaitWorker()
            assertTrue(sideEffect.get())
            assertFalse(DiagnosticLogActions.runWhenIdle { fail("unknown result must not be overwritten") })
            closeDialog(activity, R.string.settings_capture_clear_retained_unknown)
            assertTrue(DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR, execute = { _, _ -> null }))
            awaitWorker()
            acknowledgeClearSuccess(activity)
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10000) fun contextFailureIsRecoverableAndCancellationAndErrorsStillPropagate() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            DiagnosticLogActions.hostResumed(activity)
            val failure = IllegalStateException("synthetic context failure")
            val invoked = AtomicBoolean()
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.SAVE,
                contextProvider = { throw failure },
            ) { _, _, _ -> invoked.set(true); null }
            assertFalse(invoked.get())
            assertFalse(DiagnosticLogActions.busy)
            idle()
            assertFalse(DiagnosticLogActions.runWhenIdle { fail("failure must remain visible") })
            closeDialog(activity, R.string.settings_logs_action_failed)
            assertTrue(DiagnosticLogActions.runWhenIdle {})

            for (error in listOf(CancellationException("synthetic"), InterruptedException("synthetic"), AssertionError("synthetic"))) {
                try {
                    DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.SAVE,
                        contextProvider = { throw error },
                    ) { _, _, _ -> fail("operation must not run"); null }
                    fail("cancellation, interruption, and errors must escape")
                } catch (actual: Throwable) { assertSame(error, actual) }
                if (error is InterruptedException) assertTrue("interrupt flag restored", Thread.interrupted())
                assertFalse(DiagnosticLogActions.busy)
                idle()
                closeDialog(activity, if (error is CancellationException || error is InterruptedException)
                    R.string.settings_report_cancelled else R.string.settings_logs_action_failed)
                assertTrue(DiagnosticLogActions.runWhenIdle {})
            }
        } finally {
            Thread.interrupted()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10000) fun changedAndThreadStartFailuresReleaseBusyRetainFailureAndRethrow() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            DiagnosticLogActions.hostResumed(activity)
            for (failChanged in listOf(true, false)) {
                val failure = IllegalStateException("synthetic start failure")
                val invoked = AtomicBoolean()
                try {
                    DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.SAVE,
                        changed = { if (failChanged) throw failure },
                        startWorker = { if (!failChanged) throw failure else it.start() },
                    ) { _, _, _ -> invoked.set(true); null }
                    fail("original exception must escape")
                } catch (actual: IllegalStateException) { assertSame(failure, actual) }
                assertFalse(invoked.get())
                assertFalse(DiagnosticLogActions.busy)
                idle()
                assertFalse(DiagnosticLogActions.runWhenIdle { fail("failure must not be overwritten") })
                closeDialog(activity, R.string.settings_logs_action_failed)
                assertTrue(DiagnosticLogActions.runWhenIdle {})
            }
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10000) fun interruptionAndFatalRetryPreserveUnknownAndReleaseBusy() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            DiagnosticLogActions.hostResumed(activity)
            for (fatal in listOf(false, true)) {
                val thread = AtomicReference<Thread>()
                val thrown = AssertionError("synthetic fatal")
                val caught = AtomicReference<Throwable>()
                val uncaught = CountDownLatch(1)
                val entered = CountDownLatch(1)
                assertTrue("retry must be admitted before checking its worker",
                    DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.RETRY_CLEAR,
                        uncaught = Thread.UncaughtExceptionHandler { _, error -> caught.set(error); uncaught.countDown() },
                    ) { _, _, _ ->
                        thread.set(Thread.currentThread())
                        entered.countDown()
                        if (fatal) throw thrown else throw InterruptedException("synthetic interruption")
                    })
                assertTrue("retry worker must start", entered.await(5, TimeUnit.SECONDS))
                if (fatal) { assertTrue(uncaught.await(5, TimeUnit.SECONDS)); assertSame(thrown, caught.get()) }
                awaitWorker()
                thread.get().join(5000)
                if (!fatal) assertTrue(thread.get().isInterrupted)
                assertFalse(DiagnosticLogActions.busy)
                closeDialog(activity, R.string.settings_capture_clear_retained_unknown)
            }
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }
}
