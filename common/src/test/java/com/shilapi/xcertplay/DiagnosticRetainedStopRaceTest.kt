package com.shilapi.xcertplay

import android.net.Uri
import com.shilapi.xcertplay.diagnostics.RawTraffic
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** All capture and report artifacts belong to the Robolectric application sandbox. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticRetainedStopRaceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val logs get() = File(context.filesDir, "logs")
    private val retained get() = File(logs, "raw-traffic-synthetic-retained.tsv.zst")

    @Before fun setup() {
        DiagnosticLogs.resetForTest()
        context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
        logs.mkdirs()
        retained.writeText("synthetic capture")
    }

    @After fun cleanup() {
        Thread.interrupted()
        AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.STANDARD)
        RawTraffic.clear()
        DiagnosticLogs.resetForTest()
    }

    private fun captureFiles(): List<File> = logs.listFiles().orEmpty().filter {
        it.isFile && ((it.name.startsWith("raw-traffic-") && it.name.endsWith(".tsv.zst")) || it.name == "raw-traffic.tsv")
    }

    private fun syntheticContent(name: String): DiagnosticReportContent {
        val staged = File.createTempFile("synthetic-report-", ".zip", context.cacheDir)
        staged.writeText("synthetic report")
        return DiagnosticReportContent(name, "synthetic", staged)
    }

    @Test fun stopDoesNotClearANewCaptureStartedBeforeFinalCleanup() {
        var newSession: String? = null
        var files: Map<File, Long> = emptyMap()
        try {
            DiagnosticLogActions.execute(context, DiagnosticLogAction.STOP, clearCapture = {
                assertFalse(RawTraffic.enabled)
                AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
                newSession = requireNotNull(RawTraffic.activeSessionId())
                files = captureFiles().associateWith(File::length)
                DiagnosticLogActions.clearRetainedWhenSafe(context)
            })
            fail("A newly started capture must prevent final cleanup")
        } catch (_: CaptureStillActive) { }
        assertNotNull(newSession)
        assertTrue(RawTraffic.enabled)
        assertEquals(newSession, RawTraffic.activeSessionId())
        assertTrue(retained.exists())
        assertTrue(files.isNotEmpty())
        assertTrue(files.all { (file, bytes) -> file.exists() && file.length() >= bytes })
    }

    @Test fun exportedReportSurvivesRefusalToClearANewerCapture() {
        for (action in listOf(DiagnosticLogAction.STOP_EXPORT, DiagnosticLogAction.STOP_SHARE)) {
            AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
            val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://synthetic.test/saved"), mimeType = "application/zip")
            var newSession: String? = null
            var files: Map<File, Long> = emptyMap()
            try {
                DiagnosticLogActions.execute(context, action,
                    prepareContent = { _, name, _, _ -> syntheticContent(name) }, store = { _, sharing ->
                    assertEquals(action == DiagnosticLogAction.STOP_SHARE, sharing)
                    assertFalse(RawTraffic.enabled)
                    AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
                    newSession = requireNotNull(RawTraffic.activeSessionId())
                    files = captureFiles().associateWith(File::length)
                    saved
                })
                fail("The saved report must be returned with an explicit cleanup failure")
            } catch (failure: DiagnosticCleanupAfterExportFailed) {
                assertSame(saved, failure.report)
                assertTrue(failure.cause is CaptureStillActive)
            }
            assertNotNull(newSession)
            assertTrue(RawTraffic.enabled)
            assertEquals(newSession, RawTraffic.activeSessionId())
            assertTrue(retained.exists())
            assertTrue(files.isNotEmpty())
            assertTrue(files.all { (file, bytes) -> file.exists() && file.length() >= bytes })
        }
    }

    @Test fun cancellationAndInterruptFromCleanupAreNeverWrappedAsSavedReportFailures() {
        for (action in listOf(DiagnosticLogAction.STOP_EXPORT, DiagnosticLogAction.STOP_SHARE)) {
            for (expected in listOf(CancellationException("synthetic cancellation"), InterruptedException("synthetic interruption"))) {
                AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
                val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://synthetic.test/saved"), mimeType = "application/zip")
                try {
                    DiagnosticLogActions.execute(context, action,
                        clearCapture = { throw expected },
                        prepareContent = { _, name, _, _ -> syntheticContent(name) }, store = { _, _ -> saved })
                    fail("Cancellation and interruption must propagate")
                } catch (actual: Exception) {
                    assertSame(expected, actual)
                    assertTrue(actual !is DiagnosticCleanupAfterExportFailed)
                    if (expected is InterruptedException) assertTrue(Thread.currentThread().isInterrupted)
                } finally {
                    Thread.interrupted()
                }
                assertFalse(RawTraffic.enabled)
                assertTrue(retained.exists())
            }
        }
    }
}
