package com.shilapi.xcertplay

import android.content.ContextWrapper
import com.shilapi.xcertplay.diagnostics.RawTraffic
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DiagnosticTraceCleanupExportTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun cleanup() {
        AirPlayPersistence.saveDiagnosticLogLevel(app, DiagnosticLogLevel.STANDARD)
        RawTraffic.clear()
        DiagnosticLogs.resetForTest()
    }

    @Test fun failedTraceCleanupAbortsBeforeSaveAndPreservesCaptureWithoutRetryingAnotherRoot() {
        for (action in listOf(DiagnosticLogAction.STOP_EXPORT, DiagnosticLogAction.STOP_SHARE)) {
            for (failArchiveWrite in listOf(false, true)) {
                val root = Files.createTempDirectory("trace-cleanup-test-").toFile()
                val cache = root.resolve("cache").apply { mkdir() }
                val otherCache = root.resolve("other-cache").apply { mkdir() }
                val existingReport = root.resolve("already-exported.zip").apply { writeBytes(byteArrayOf(9, 8, 7)) }
                val context = object : ContextWrapper(app) {
                    override fun getCacheDir(): File = cache
                    override fun getExternalCacheDirs(): Array<File> = arrayOf(otherCache)
                }
                try {
                    AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.DEBUG)
                    RawTraffic.record("browser/test/in", byteArrayOf(1, 2, 3))
                    var stored = false
                    var cleared = false
                    var attempts = 0
                    assertThrows(DiagnosticTraceCleanupFailed::class.java) {
                        DiagnosticLogActions.execute(context, action,
                            clearCapture = { cleared = true },
                            prepareContent = { ctx, name, text, debug ->
                                DiagnosticReportContent.prepare(ctx, name, text, debug,
                                    openArchive = { file ->
                                        if (failArchiveWrite) throw IOException("synthetic write failure")
                                        file.outputStream()
                                    },
                                    collectTrace = { _, staging ->
                                        attempts++
                                        val dir = File(staging, "native-crash-export-test").apply { mkdir() }
                                        val trace = File(dir, "trace.bin").apply { writeBytes(byteArrayOf(4, 5, 6)) }
                                        NativeCrashDiagnostics.Capture(mapOf("native-crash/trace.bin" to trace),
                                            "synthetic", dir, deleteTree = { false })
                                    })
                            },
                            store = { _, _ -> stored = true; error("must not save") },
                        )
                    }
                    assertFalse(stored)
                    assertArrayEquals(byteArrayOf(9, 8, 7), existingReport.readBytes())
                    assertFalse(cleared)
                    assertFalse(RawTraffic.enabled)
                    assertTrue(File(app.filesDir, "logs").listFiles().orEmpty().any { it.name.endsWith(".zst") })
                    assertEquals(1, attempts)
                    val stagedFiles = listOf(cache, otherCache).flatMap { directory ->
                        directory.listFiles().orEmpty().asList()
                    }
                    assertTrue(stagedFiles.none { it.name.startsWith("diagnostic-export-") })
                } finally { root.deleteRecursively() }
            }
        }
    }
}
