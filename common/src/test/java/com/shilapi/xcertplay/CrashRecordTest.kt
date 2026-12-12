package com.shilapi.xcertplay

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class CrashRecordTest {
    @org.junit.Before fun retainedHeadUnitProfile() { com.shilapi.xcertplay.useHeadUnitMode() }

    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun theRecordNamesTheExceptionChainAndWhereItWasThrown() {
        val cause = IllegalStateException("surface released at 192.168.1.20")
        val crash = RuntimeException("Unable to start activity\nsecond line", cause)
        crash.stackTrace = Array(20) { StackTraceElement("com.shilapi.xcertplay.DiPlayActivity", "onCreate$it", "DiPlayActivity.kt", it) }

        val record = CrashRecord.format("main", crash, 1_000L)

        val lines = record.lines()
        assertEquals("crash atEpochMs=1000 thread=main", lines[0])
        assertEquals("java.lang.RuntimeException", lines[1])
        assertEquals("  at com.shilapi.xcertplay.DiPlayActivity.onCreate0(:0)", lines[2])
        assertTrue(record.contains("  at com.shilapi.xcertplay.DiPlayActivity.onCreate17(:17)"))
        assertTrue(record.contains("  ... 2 more"))
        assertTrue(record.contains("caused by java.lang.IllegalStateException"))
        assertFalse(record.contains("second line"))
    }

    // #463: Android's startActivity frames filled the record and hid the DiPlay call that crashed.
    @Test fun ourFramesBelowTheFirstOnesAreKept() {
        val framework = Array(14) { StackTraceElement("android.app.Activity", "startActivity$it", "Activity.java", it) }
        val ours = Array(9) { StackTraceElement("com.shilapi.xcertplay.DiPlayActivity", "open$it", "DiPlayActivity.kt", it) }
        val crash = IllegalArgumentException("There is no running activity in rootTask")
        crash.stackTrace = framework + ours + StackTraceElement("android.os.Looper", "loop", "Looper.java", 1)

        val record = CrashRecord.format("main", crash, 0)

        assertTrue(record.contains("  at android.app.Activity.startActivity11(:11)"))
        assertFalse(record.contains("startActivity12"))
        assertTrue(record.contains("  ... DiPlay frames further down:"))
        assertTrue(record.contains("  at com.shilapi.xcertplay.DiPlayActivity.open0(:0)"))
        assertTrue(record.contains("  at com.shilapi.xcertplay.DiPlayActivity.open5(:5)"))
        assertFalse(record.contains("open6"))
        assertTrue(record.contains("  ... 6 more"))
    }

    @Test fun aCauseLoopEndsTheChain() {
        val first = RuntimeException("first")
        val second = IllegalStateException("second", first)
        first.initCause(second)

        assertEquals(2, CrashRecord.format("worker", first, 0).lines().count { it.startsWith("java.") || it.startsWith("caused by") })
    }

    @Test fun theReportShowsTheRedactedRecordOrSaysThereIsNone() {
        val file = File(context.filesDir, "logs/last-crash.txt")
        AtomicFile(file).delete()
        assertEquals("No crash recorded by this version.", CrashRecord.report(context))

        file.parentFile?.mkdirs()
        file.writeText(CrashRecord.format("main", IllegalStateException("surface released at 192.168.1.20"), 5L))
        val report = CrashRecord.report(context)
        assertTrue(report, report.startsWith("crash atEpochMs=5 thread=main\njava.lang.IllegalStateException"))
    }

    @Test @Config(sdk = [28, 33]) fun aCrashRecordThatExistsButCannotBeOpenedIsNotReportedAsAbsent() {
        val file = File(context.filesDir, "logs/last-crash.txt")
        val atomic = AtomicFile(file)
        atomic.delete()
        file.parentFile?.mkdirs()
        try {
            // Opening a directory as a FileInputStream fails with FileNotFoundException.
            assertTrue(file.mkdir())
            assertEquals("Crash record unreadable: FileNotFoundException", CrashRecord.report(context))
        } finally { file.delete(); atomic.delete() }
        assertEquals("No crash recorded by this version.", CrashRecord.report(context))
    }

    @Test @Config(sdk = [28, 33]) fun failedReplacementPreservesThePreviousCrash() {
        val folder = Files.createTempDirectory("crash-record").toFile()
        val file = File(folder, "last-crash.txt")
        try {
            assertTrue(CrashRecord.writeRecord(file, "first crash"))
            try {
                CrashRecord.writeRecord(file, "ignored") { stream ->
                    stream.write("partial".toByteArray())
                    throw IOException("simulated storage failure")
                }
                throw AssertionError("Expected write failure")
            } catch (_: IOException) { }
            assertEquals("first crash", AtomicFile(file).openRead().bufferedReader().use { it.readText() })
            assertTrue(CrashRecord.writeRecord(file, "second crash"))
            assertEquals("second crash", AtomicFile(file).openRead().bufferedReader().use { it.readText() })
        } finally { folder.deleteRecursively() }
    }

    @Test @Config(sdk = [28, 33]) fun reportRecoversAfterAnInterruptedAtomicWrite() {
        val file = File(context.filesDir, "logs/last-crash.txt")
        val atomic = AtomicFile(file)
        atomic.delete()
        try {
            assertTrue(CrashRecord.writeRecord(file, "crash atEpochMs=1 thread=main"))
            // A process can die after startWrite but before finishWrite or failWrite.
            atomic.startWrite().use { it.write("partial".toByteArray()) }
            assertEquals("crash atEpochMs=1 thread=main", CrashRecord.report(context))
        } finally { atomic.delete() }
    }

    @Test fun failureToRecordStillDelegatesTheOriginalCrash() {
        val failure = IllegalStateException("original")
        var delegatedThread: Thread? = null
        var delegatedError: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { thread, error ->
            delegatedThread = thread
            delegatedError = error
        }
        val handler = CrashRecord.crashHandler(File("unused"), previous) { _, _ ->
            throw IOException("storage unavailable")
        }
        val thread = Thread.currentThread()
        handler.uncaughtException(thread, failure)
        assertTrue(delegatedThread === thread)
        assertTrue(delegatedError === failure)
    }

    @Test(timeout = 5_000) fun concurrentCrashDoesNotWaitForAStalledWriter() {
        val folder = Files.createTempDirectory("crash-concurrent").toFile()
        val file = File(folder, "last-crash.txt")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = Thread {
            CrashRecord.writeRecord(file, "first") { stream ->
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                stream.write("first".toByteArray())
            }
        }
        try {
            writer.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(CrashRecord.writeRecord(file, "second"))
        } finally {
            release.countDown()
            writer.join(2_000)
            folder.deleteRecursively()
        }
    }

}
