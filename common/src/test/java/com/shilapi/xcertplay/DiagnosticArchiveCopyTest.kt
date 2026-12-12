package com.shilapi.xcertplay

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33], manifest = Config.NONE)
class DiagnosticArchiveCopyTest {
    @Test fun failedWriteCloseOrRenameKeepsBothOriginalFiles() {
        for (failure in listOf("write", "close", "rename")) {
            val dir = Files.createTempDirectory("rotation-failure").toFile()
            val source = File(dir, "previous.log").apply { writeText("newer evidence") }
            val destination = File(dir, "previous-2.log").apply { writeText("older evidence") }
            val copy = DiagnosticArchiveCopy(output = { staging ->
                val inner = staging.outputStream()
                object : OutputStream() {
                    override fun write(value: Int) {
                        inner.write(value)
                        if (failure == "write") throw IOException("simulated full disk")
                    }
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        if (failure == "write") {
                            inner.write(bytes, offset, minOf(length, 2))
                            throw IOException("simulated full disk")
                        }
                        inner.write(bytes, offset, length)
                    }
                    override fun close() {
                        inner.close()
                        if (failure == "close") throw IOException("simulated close failure")
                    }
                }
            }, replace = { staged, target -> if (failure == "rename") false else staged.renameTo(target) })
            try {
                try { copy.copy(source, destination); fail("expected $failure to fail") }
                catch (_: IOException) { }
                assertEquals("newer evidence", source.readText())
                assertEquals("older evidence", destination.readText())
                assertFalse(File(dir, ".tiplay-log-rotation.tmp").exists())
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun successfulRotationKeepsArchiveOrderAndClearsInterruptedStaging() {
        val dir = Files.createTempDirectory("rotation-success").toFile()
        val current = File(dir, "diplay.log")
        val previous = File(dir, "previous.log")
        val previous2 = File(dir, "previous-2.log")
        try {
            val stale = File(dir, ".tiplay-log-rotation.tmp").apply { writeText("partial old copy") }
            SessionLogFile(current).use { it.reset("started") }
            assertFalse(stale.exists())
            previous2.writeText("oldest")
            previous.writeText("older")
            current.writeText("x".repeat(SessionLogFile.MAX_BYTES.toInt()))
            SessionLogFile(current).use { it.append("CarPlay connected") }
            assertEquals("older", previous2.readText())
            assertEquals("x".repeat(SessionLogFile.MAX_BYTES.toInt()), previous.readText())
            assertTrue(current.readText().contains("CarPlay connected"))
            assertFalse(stale.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun replacementFailureMarksSessionIncompleteWithoutDestroyingOldHistory() {
        val dir = Files.createTempDirectory("rotation-integrity").toFile()
        val current = File(dir, "diplay.log")
        val previous = File(dir, "previous.log")
        try {
            val content = "x".repeat(SessionLogFile.MAX_BYTES.toInt())
            current.writeText(content)
            previous.writeText("older evidence")
            val copy = DiagnosticArchiveCopy(replace = { _, _ -> false })
            val log = SessionLogFile(current, copy)
            log.append("CarPlay connected")
            assertEquals(content, current.readText())
            assertEquals("older evidence", previous.readText())
            assertTrue(log.integrityLine().contains("writeFailures=1"))
            assertTrue(log.integrityLine().contains("coverage=partial"))
            log.close()
        } finally { dir.deleteRecursively() }
    }

    @Test(timeout = 5_000) fun exportDoesNotReadAnArchiveWhileRotationOwnsTheStorageLock() {
        val dir = Files.createTempDirectory("rotation-snapshot").toFile()
        val current = File(dir, "diplay.log")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        current.writeText("x".repeat(SessionLogFile.MAX_BYTES.toInt()))
        File(dir, "previous.log").writeText("prior archive")
        val copy = DiagnosticArchiveCopy(replace = { staged, target ->
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            staged.renameTo(target)
        })
        val log = SessionLogFile(current, copy)
        val worker = Thread { log.append("CarPlay connected") }
        try {
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val report = StringBuilder()
            DiagnosticLogSnapshot.appendTo(report, dir, timeoutMillis = 30)
            assertTrue(report.toString(), report.contains("historySkipped=true reason=storage-lock-unavailable"))
        } finally {
            release.countDown()
            worker.join(2_000)
            log.close()
            dir.deleteRecursively()
        }
    }


    @Test fun failedFinalCopyDoesNotShiftSevenArchivesAgainAndCanResumeOnSameTarget() {
        val dir = Files.createTempDirectory("rotation-retry-seven").toFile()
        val current = File(dir, "diplay.log")
        val full = "x".repeat(SessionLogFile.MAX_BYTES.toInt())
        fun archive(index: Int) = File(dir, if (index == 1) "previous.log" else "previous-$index.log")
        try {
            current.writeText(full)
            (1..7).forEach { archive(it).writeText("generation-$it") }
            var failing = true
            val copy = DiagnosticArchiveCopy(replace = { staged, target ->
                if (failing && target.name == "previous.log") false else staged.renameTo(target)
            })
            val firstTarget = SessionLogFile(current, copy)
            firstTarget.append("CarPlay connected")
            val afterFirstFailure = (1..7).map { archive(it).readText() }
            assertEquals(listOf("generation-1", "generation-1", "generation-2", "generation-3",
                "generation-4", "generation-5", "generation-6"), afterFirstFailure)
            repeat(3) {
                firstTarget.append("CarPlay connected")
                assertEquals(afterFirstFailure, (1..7).map { archive(it).readText() })
                assertEquals(full, current.readText())
            }
            assertTrue(firstTarget.integrityLine().contains("writeFailures=4"))
            failing = false
            firstTarget.append("CarPlay connected")
            assertTrue(current.readText(), current.readText().contains("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=4"))
            assertTrue(firstTarget.integrityLine(), firstTarget.integrityLine().contains("coverage=partial"))
            assertEquals(full, archive(1).readText())
            assertEquals((1..6).map { "generation-$it" }, (2..7).map { archive(it).readText() })
            assertTrue(current.readText().contains("CarPlay connected"))
            firstTarget.close()
        } finally { dir.deleteRecursively() }
    }

    @Test fun failureAfterCopyBeforeTruncationDoesNotRotateASecondTime() {
        val dir = Files.createTempDirectory("rotation-truncate-retry").toFile()
        val current = File(dir, "diplay.log")
        val previous = File(dir, "previous.log")
        val previous2 = File(dir, "previous-2.log")
        try {
            val full = "x".repeat(SessionLogFile.MAX_BYTES.toInt())
            current.writeText(full)
            previous.writeText("older")
            previous2.writeText("oldest")
            var failing = true
            val firstTarget = SessionLogFile(current, truncate = { target, text ->
                if (failing) {
                    target.writeText("partially truncated")
                    throw IOException("simulated close failure")
                }
                target.writeText(text)
            })
            firstTarget.append("CarPlay connected")
            assertEquals(full, previous.readText())
            assertEquals("older", previous2.readText())
            assertTrue(firstTarget.integrityLine().contains("coverage=partial"))
            failing = false
            firstTarget.append("CarPlay connected")
            assertEquals(full, previous.readText())
            assertEquals("older", previous2.readText())
            assertTrue(current.readText().contains("CarPlay connected"))
            firstTarget.close()
        } finally { dir.deleteRecursively() }
    }


    @Test fun resetOnTheSameTargetKeepsItsExistingLossCounts() {
        val dir = Files.createTempDirectory("rotation-reset-integrity").toFile()
        val log = SessionLogFile(File(dir, "diplay.log"))
        try {
            assertTrue(log.reserve())
            log.complete(droppedFromQueue = true)
            log.reset("started")
            assertTrue(log.integrityLine(), log.integrityLine().contains("queueDropped=1"))
            assertTrue(log.integrityLine(), log.integrityLine().contains("coverage=partial"))
            assertTrue(log.file.readText().contains("LOG_INTEGRITY_LOSS queueDropped=1"))
        } finally { log.close(); dir.deleteRecursively() }
    }

    @Test fun newTargetRetainsIndependentIntegrityCounters() {
        val dir = Files.createTempDirectory("rotation-independent-integrity").toFile()
        val file = File(dir, "diplay.log")
        val first = SessionLogFile(file)
        try {
            assertTrue(first.reserve())
            first.complete(droppedFromQueue = true)
            assertTrue(first.integrityLine().contains("coverage=partial"))
            first.close()
            val second = SessionLogFile(file)
            try {
                assertTrue(second.integrityLine(), second.integrityLine().contains("queueDropped=0"))
                assertTrue(second.integrityLine(), second.integrityLine().contains("coverage=complete"))
            } finally { second.close() }
        } finally { first.close(); dir.deleteRecursively() }
    }

}
