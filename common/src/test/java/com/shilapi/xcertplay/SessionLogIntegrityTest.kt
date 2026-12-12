package com.shilapi.xcertplay

import java.nio.file.Files
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SessionLogIntegrityTest {
    @Test fun snapshotCanReadIntegrityWithoutAnAndroidLooper() {
        // This class runs on the plain JVM, where Looper.getMainLooper() throws.
        // Integrity collection without observers must not initialize a Handler.
        val folder = Files.createTempDirectory("tiplay-log-no-looper").toFile()
        try {
            val report = StringBuilder()
            DiagnosticLogSnapshot.appendTo(report, folder)
            assertTrue(report.toString(), report.contains("LOG_INTEGRITY "))
        } finally { folder.deleteRecursively() }
    }

    @Test fun closeRetainsAlreadyAcceptedWritesAndReportsLateRejectedEntries() {
        val folder = Files.createTempDirectory("tiplay-log-close").toFile()
        val log = SessionLogFile(folder.resolve("diplay.log"))
        try {
            log.reset("started")
            assertTrue(log.reserve())
            log.close()
            log.appendReserved("teardown finished")
            log.complete()
            log.append("late callback")
            assertTrue(log.file.readText().contains("teardown finished"))
            assertFalse(log.file.readText().contains("late callback"))
            assertTrue(log.integrityLine().contains("rejectedAfterClose=1"))
            assertTrue(log.integrityLine().contains("coverage=partial"))
        } finally { log.close(); folder.deleteRecursively() }
    }

    @Test fun overloadAndStorageFailuresRemainVisibleWithoutPrivateExceptionMessages() {
        val folder = Files.createTempDirectory("tiplay-log-failure").toFile()
        val log = SessionLogFile(folder.resolve("missing/diplay.log"))
        try {
            assertTrue(log.reserve())
            log.complete(droppedFromQueue = true)
            log.append("connection failed")
            val status = log.integrityLine()
            assertTrue(status.contains("queueDropped=1"))
            assertTrue(status.contains("writeFailures=1"))
            assertTrue(status.contains("pending=0"))
            assertTrue(status.contains("coverage=partial"))
            assertFalse(status.contains(folder.absolutePath))
        } finally { log.close(); folder.deleteRecursively() }
    }

    @Test fun policyOmissionsAndPrivacyOmissionsAreCountedSeparatelyFromLostEvidence() {
        val folder = Files.createTempDirectory("tiplay-log-filter").toFile()
        val log = SessionLogFile(folder.resolve("diplay.log"))
        val previous = DiagnosticLogPolicy.level
        try {
            DiagnosticLogPolicy.level = DiagnosticLogLevel.STANDARD
            log.reset("started")
            log.append("Browser: decoded=100 dropped=0")
            log.append("password=private")
            val status = log.integrityLine()
            assertTrue(status.contains("filtered=1"))
            assertTrue(status.contains("privacyFiltered=1"))
            assertTrue(status.contains("coverage=complete"))
        } finally { DiagnosticLogPolicy.level = previous; log.close(); folder.deleteRecursively() }
    }

    @Test fun standardExportRedactsDebugHistoryWithoutDestroyingDebugEvidence() {
        val folder = Files.createTempDirectory("tiplay-log-debug").toFile()
        val log = SessionLogFile(folder.resolve("diplay.log"))
        val previous = DiagnosticLogPolicy.level
        try {
            DiagnosticLogPolicy.level = DiagnosticLogLevel.DEBUG
            val raw = "password=private pairingCode=1234 url=http://192.168.1.2/media"
            // Simulate unredacted history produced by older app versions.
            assertTrue(log.reserve())
            log.appendReserved(raw)
            log.complete()
            DiagnosticLogPolicy.level = DiagnosticLogLevel.STANDARD
            val report = StringBuilder()
            DiagnosticLogSnapshot.appendTo(report, folder)
            assertFalse(report.toString().contains("private"))
            assertFalse(report.toString().contains("1234"))
            assertFalse(report.toString().contains("192.168.1.2"))
            assertTrue(log.file.readText().contains(raw))
            val debugReport = StringBuilder()
            DiagnosticLogSnapshot.appendTo(debugReport, folder, level = DiagnosticLogLevel.DEBUG)
            assertTrue(debugReport.toString().contains(raw))
        } finally { DiagnosticLogPolicy.level = previous; log.close(); folder.deleteRecursively() }
    }

    @Test fun recoveryPersistsEarlierLoggingGapsForTheNextProcessReport() {
        val folder = Files.createTempDirectory("tiplay-log-recovery").toFile()
        val log = SessionLogFile(folder.resolve("missing/diplay.log"))
        try {
            log.append("connection failed")
            assertTrue(log.file.parentFile.mkdirs())
            log.append("connection recovered")
            val text = log.file.readText()
            assertTrue(text.contains("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=1"))
            assertTrue(text.contains("connection recovered"))
            assertFalse(text.contains(folder.absolutePath))
        } finally { log.close(); folder.deleteRecursively() }
    }

    @Test fun standardExportRemovesPathsFromRetainedHistoricalLines() {
        val folder = Files.createTempDirectory("tiplay-log-history-path").toFile()
        val previous = DiagnosticLogPolicy.level
        try {
            DiagnosticLogPolicy.level = DiagnosticLogLevel.STANDARD
            val raw = "receiver protocol stage=FAILED error=open /storage/emulated/0/Movies/Alice Private/video.mp4"
            folder.resolve("previous.log").writeText(raw + "\n")
            val report = StringBuilder()
            DiagnosticLogSnapshot.appendTo(report, folder, level = DiagnosticLogLevel.STANDARD)
            assertTrue(report.toString(), report.contains("[path]"))
            assertFalse(report.toString(), report.contains("Alice"))
            assertFalse(report.toString(), report.contains("video.mp4"))
            assertEquals(raw + "\n", folder.resolve("previous.log").readText())
        } finally { DiagnosticLogPolicy.level = previous; folder.deleteRecursively() }
    }


    @Test fun partialLogAndMarkerWritesRecoverLineBoundariesAfterRepairAlsoFails() {
        val dir = Files.createTempDirectory("tiplay-log-partial-boundary").toFile()
        val file = dir.resolve("diplay.log")
        var writes = 0
        var failRepair = false
        val log = SessionLogFile(file, appendBytes = { target, bytes ->
            writes++
            if (writes <= 2) {
                target.appendBytes(bytes.copyOf(minOf(if (writes == 1) 8 else 12, bytes.size)))
                throw IOException("simulated partial append")
            }
            target.appendBytes(bytes)
        }, repairBoundary = { target ->
            DiagnosticLineBoundary.repair(target)
            if (failRepair) throw IOException("simulated boundary close failure")
        })
        try {
            log.append("CarPlay connected") // Partial regular line.
            log.append("CarPlay connected") // Partial integrity marker.
            failRepair = true
            log.append("CarPlay connected") // Newline written, but repair reports failure.
            assertTrue(log.integrityLine(), log.integrityLine().contains("writeFailures=3"))
            assertTrue(log.integrityLine(), log.integrityLine().contains("coverage=partial"))
            assertEquals(2, writes) // A failed boundary repair must not append the new record.
            failRepair = false
            log.append("CarPlay connected")
            val lines = file.readLines()
            assertEquals(4, lines.size)
            assertTrue(lines[1], lines[1].startsWith("LOG_INTEGR"))
            assertTrue(lines[2], lines[2].startsWith("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=3"))
            assertEquals("CarPlay connected", lines[3])
            assertFalse(file.readText().contains("\n\n"))
            assertTrue(log.integrityLine().contains("coverage=partial"))
            val report = StringBuilder()
            DiagnosticLogSnapshot.appendTo(report, dir, level = DiagnosticLogLevel.STANDARD)
            assertTrue(report.toString(), report.contains("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=3"))
        } finally { log.close(); dir.deleteRecursively() }
    }

    @Test fun failedAppendThatAlreadyEndedInNewlineDoesNotAddABlankLine() {
        val dir = Files.createTempDirectory("tiplay-log-complete-boundary").toFile()
        val file = dir.resolve("diplay.log")
        var first = true
        val log = SessionLogFile(file, appendBytes = { target, bytes ->
            target.appendBytes(bytes)
            if (first) { first = false; throw IOException("simulated close failure") }
        })
        try {
            log.append("CarPlay connected")
            log.append("CarPlay connected")
            assertFalse(file.readText().contains("\n\n"))
            assertEquals(3, file.readLines().size)
            assertTrue(file.readLines()[1].startsWith("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=1"))
            assertTrue(log.integrityLine().contains("coverage=partial"))
        } finally { log.close(); dir.deleteRecursively() }
    }


    @Test fun recoveryReservesThePossibleNewlineInTheRotationLimit() {
        val dir = Files.createTempDirectory("tiplay-log-boundary-limit").toFile()
        val file = dir.resolve("diplay.log")
        val marker = "LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=1 rejectedAfterClose=0 " +
            "coverage=partial scope=acceptedMetadata retention=rolling\n"
        val nextRecord = marker + "CarPlay connected\n"
        val oldSize = SessionLogFile.MAX_BYTES.toInt() - nextRecord.toByteArray(Charsets.UTF_8).size
        file.writeText("x".repeat(oldSize)) // Deliberately no trailing newline.
        var first = true
        val log = SessionLogFile(file, appendBytes = { target, bytes ->
            if (first) { first = false; throw IOException("simulated append failure") }
            target.appendBytes(bytes)
        })
        try {
            log.append("CarPlay connected")
            log.append("CarPlay connected")
            assertEquals(oldSize.toLong(), dir.resolve("previous.log").length())
            assertTrue(file.length() <= SessionLogFile.MAX_BYTES)
            assertTrue(file.readText().contains("LOG_INTEGRITY_LOSS queueDropped=0 writeFailures=1"))
            assertTrue(log.integrityLine().contains("coverage=partial"))
        } finally { log.close(); dir.deleteRecursively() }
    }

}
