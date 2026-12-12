package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.content.ContextWrapper
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticRetainedClearTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private val app get() = RuntimeEnvironment.getApplication()
    private val logs get() = File(app.filesDir, "logs")
    private lateinit var controller: ActivityController<Activity>
    private val activity get() = controller.get()
    private val retained get() = File(logs, "raw-traffic-retained-test.tsv.zst")
    private val savedReport get() = File(app.filesDir, "diagnostic-reports/saved-test.zip")

    @Before fun setup() {
        DiagnosticLogs.resetForTest()
        app.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.STANDARD)
        logs.mkdirs()
        retained.writeText("retained test capture")
        savedReport.parentFile!!.mkdirs()
        savedReport.writeText("saved test report")
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        DiagnosticLogActions.hostResumed(activity)
    }

    @After fun cleanup() {
        await { !DiagnosticLogActions.busy }
        AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.STANDARD)
        RawTraffic.clear()
        DiagnosticLogs.resetForTest()
        savedReport.delete()
        DiagnosticLogActions.hostPaused(activity)
        controller.pause().stop().destroy()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.yield()
        }
        fail("Timed out waiting for diagnostic action completion")
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun acknowledgeFailure(message: Int) {
        await { !DiagnosticLogActions.busy }
        val dialog = outcomeProbe.dialog()
        outcomeProbe.assertMessage(dialog, activity.getString(message))
        try {
            assertFalse("A result must be acknowledged before another action starts",
                DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.RETRY_CLEAR))
        } finally {
            outcomeProbe.close(dialog)
        }
        assertFalse(dialog.isShowing)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun acknowledgeClearSuccess() {
        await { !DiagnosticLogActions.busy }
        val dialog = outcomeProbe.dialog()
        var context = dialog.context
        while (context !== activity && context is ContextWrapper && context.baseContext !== context) {
            context = context.baseContext
        }
        assertSame("the result must belong to the resumed host", activity, context)
        outcomeProbe.assertMessage(dialog, activity.getString(R.string.settings_capture_clear_retained_success))
        assertFalse("success remains pending until explicitly acknowledged", DiagnosticLogActions.runWhenIdle {})
        outcomeProbe.close(dialog)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("explicit close acknowledges the outcome", DiagnosticLogActions.runWhenIdle {})
    }

    @Test fun retryActuallyClearsOnlyRetainedCapturesWithoutStartingDebug() {
        assertNull(DiagnosticLogActions.execute(app, DiagnosticLogAction.RETRY_CLEAR))
        assertFalse(retained.exists())
        assertTrue(savedReport.exists())
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
        assertFalse(RawTraffic.enabled)
    }

    @Test fun unverifiablePrivateRootIsUnavailableAndDoesNotDeleteCapture() {
        for (failure in listOf(IOException("synthetic I/O failure"), SecurityException("synthetic denial"),
            UnsupportedOperationException("synthetic unsupported operation"))) {
            val root = object : File(app.filesDir, "synthetic-unverifiable-root") {
                override fun getCanonicalFile(): File = throw failure
            }
            val context = object : ContextWrapper(app) {
                override fun getFilesDir(): File = root
            }
            try {
                DiagnosticLogActions.clearRetainedWhenSafe(context)
                fail("Unverifiable app-private root must not be treated as cleared")
            } catch (_: CaptureStateUnavailable) { }
            assertTrue(retained.exists())
            assertTrue(savedReport.exists())
        }
    }

    @Test fun standardPreferenceCannotOverrideAnActuallyActiveCapture() {
        val active = File(logs, "raw-traffic-active-test.tsv.zst")
        RawTraffic.configure(active, true, compressed = true)
        val session = RawTraffic.activeSessionId()
        val before = retained.readBytes()
        try {
            DiagnosticLogActions.execute(app, DiagnosticLogAction.RETRY_CLEAR)
            fail("An active capture must not be cleared")
        } catch (_: CaptureStillActive) { }
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
        assertTrue(RawTraffic.enabled)
        assertEquals(session, RawTraffic.activeSessionId())
        assertArrayEquals(before, retained.readBytes())
        assertTrue(savedReport.exists())
    }

    @Test fun retryDuringAnActiveCaptureShowsRefusalWithoutDeletingFiles() {
        val active = File(logs, "raw-traffic-active-toast.tsv.zst")
        RawTraffic.configure(active, true, compressed = true)
        DiagnosticLogActions.perform(activity, DiagnosticLogAction.RETRY_CLEAR)
        acknowledgeFailure(R.string.settings_capture_clear_retained_active)
        assertTrue(RawTraffic.enabled)
        assertTrue(retained.exists())
        assertTrue(savedReport.exists())
    }

    @Test fun debugPreferenceWithActiveCaptureIsRefused() {
        AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.DEBUG)
        val before = retained.readBytes()
        try {
            DiagnosticLogActions.execute(app, DiagnosticLogAction.RETRY_CLEAR)
            fail("The user must stop debug capture first")
        } catch (_: CaptureStillActive) { }
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(app))
        assertTrue(RawTraffic.enabled)
        assertArrayEquals(before, retained.readBytes())
    }

    @Test fun debugPreferenceWithInactiveCaptureDoesNotPreventExplicitClear() {
        AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.DEBUG)
        RawTraffic.configure(File(logs, "raw-traffic-inactive-test.tsv.zst"), false, compressed = true)
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(app))
        assertFalse(RawTraffic.enabled)
        assertNull(DiagnosticLogActions.execute(app, DiagnosticLogAction.RETRY_CLEAR))
        assertFalse(retained.exists())
        assertTrue(savedReport.exists())
        assertFalse(RawTraffic.enabled)
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(app))
    }

    @Test fun unavailableCaptureStateReportsNoCleanupAndPreservesFiles() {
        val monitor = RawTraffic::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(RawTraffic)
        val fileField = RawTraffic::class.java.getDeclaredField("file").apply { isAccessible = true }
        val original = synchronized(monitor) {
            val previous = fileField.get(RawTraffic)
            fileField.set(RawTraffic, null)
            previous
        }
        try {
            DiagnosticLogActions.perform(activity, DiagnosticLogAction.RETRY_CLEAR)
            acknowledgeFailure(R.string.settings_capture_clear_retained_unavailable)
            assertTrue(retained.exists())
            assertTrue(savedReport.exists())
            assertFalse(RawTraffic.enabled)
            assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
        } finally { synchronized(monitor) { fileField.set(RawTraffic, original) } }
    }

    @Test fun captureConfigurationLockProtectsPreferenceCommitAsWellAsStart() {
        val worker = Executors.newFixedThreadPool(2)
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        val enableThread = AtomicReference<Thread>()
        try {
            val holder = worker.submit {
                DiagnosticLogs.withCaptureConfiguration {
                    acquired.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(acquired.await(2, TimeUnit.SECONDS))
            val enable = worker.submit {
                enableThread.set(Thread.currentThread())
                attempting.countDown()
                AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.DEBUG)
            }
            assertTrue(attempting.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (enableThread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.BLOCKED, enableThread.get()?.state)
            assertFalse(enable.isDone)
            assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
            assertFalse(RawTraffic.enabled)
            release.countDown()
            holder.get(2, TimeUnit.SECONDS)
            enable.get(2, TimeUnit.SECONDS)
            assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(app))
            assertTrue(RawTraffic.enabled)
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    @Test fun busyRejectsOtherEntryUntilRetryFinishesAndReportsSuccess() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val snapshots = mutableListOf<Boolean>()
        val registration = DiagnosticLogActions.observeBusy { snapshots += it }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR,
                execute = { context, action ->
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    DiagnosticLogActions.execute(context, action)
                })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(DiagnosticLogActions.busy)
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.STOP,
                execute = { _, _ -> attempts.incrementAndGet(); null })
            assertEquals(0, attempts.get())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(false, true), snapshots)
            release.countDown()
            acknowledgeClearSuccess()
            assertEquals(listOf(false, true, false), snapshots)
            assertFalse(retained.exists())
            assertTrue(savedReport.exists())
            assertFalse(RawTraffic.enabled)
            assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
        } finally {
            release.countDown()
            await { !DiagnosticLogActions.busy }
            registration.close()
        }
    }

    @Test fun failureReportsFailureAndAllowsTheNextExplicitRetry() {
        val attempts = AtomicInteger()
        DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.RETRY_CLEAR,
            execute = { _, _ -> attempts.incrementAndGet(); throw IllegalStateException("test failure") })
        acknowledgeFailure(R.string.settings_capture_clear_retained_failed)
        assertEquals(1, attempts.get())
        assertTrue(retained.exists())
        assertFalse(RawTraffic.enabled)
        DiagnosticLogActions.perform(activity, DiagnosticLogAction.RETRY_CLEAR)
        acknowledgeClearSuccess()
        assertFalse(retained.exists())
        assertTrue(savedReport.exists())
        assertFalse(RawTraffic.enabled)
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(app))
    }
}
