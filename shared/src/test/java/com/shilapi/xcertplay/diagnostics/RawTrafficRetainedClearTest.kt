package com.shilapi.xcertplay.diagnostics

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.AccessDeniedException
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Tests the explicit retry against real files and the capture monitor. */
class RawTrafficRetainedClearTest {
    private val filesystem = object : RetainedCaptureFileAccess {
        override fun attributes(path: Path): BasicFileAttributes =
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        override fun entries(directory: Path): List<Path> = Files.newDirectoryStream(directory).use { it.toList() }
        override fun deleteIfExists(path: Path): Boolean = Files.deleteIfExists(path)
    }
    private lateinit var directory: File
    private val monitor = RawTraffic::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(RawTraffic)
    private val fileField = RawTraffic::class.java.getDeclaredField("file").apply { isAccessible = true }
    private val compressedField = RawTraffic::class.java.getDeclaredField("compressed").apply { isAccessible = true }
    private var originalFile: File? = null
    private var originalCompressed = false

    @Before fun setup() {
        directory = Files.createTempDirectory("raw-clear-retry").toFile()
        synchronized(monitor) {
            check(!RawTraffic.enabled) { "Prior test left capture running" }
            originalFile = fileField.get(RawTraffic) as File?
            originalCompressed = compressedField.getBoolean(RawTraffic)
            // Exercise a genuinely unconfigured process without relying on test order.
            fileField.set(RawTraffic, null)
            compressedField.setBoolean(RawTraffic, false)
        }
    }

    @After fun cleanup() {
        synchronized(monitor) {
            if (RawTraffic.enabled) RawTraffic.configure(File(directory, "current.tsv.zst"), false, compressed = true)
            fileField.set(RawTraffic, originalFile)
            compressedField.setBoolean(RawTraffic, originalCompressed)
        }
        directory.deleteRecursively()
    }

    @Test fun coldUnconfiguredRetryReportsUnavailableAndPreservesAllFiles() {
        val one = File(directory, "raw-traffic-one.tsv.zst").apply { writeText("one") }
        val two = File(directory, "raw-traffic-two.tsv.zst").apply { writeText("two") }
        val legacy = File(directory, "raw-traffic.tsv").apply { writeText("three") }
        val report = File(directory, "saved-report.zip").apply { writeText("keep") }
        val other = File(directory, "unrelated.txt").apply { writeText("keep") }
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory))
        assertTrue(one.exists())
        assertTrue(two.exists())
        assertTrue(legacy.exists())
        assertTrue(report.exists())
        assertTrue(other.exists())
        assertFalse(RawTraffic.enabled)
    }

    @Test fun configuredRetryClearsRetainedCapturesAndPreservesReports() {
        val current = File(directory, "raw-traffic-current.tsv.zst")
        val one = File(directory, "raw-traffic-one.tsv.zst").apply { writeText("one") }
        val legacy = File(directory, "raw-traffic.tsv").apply { writeText("two") }
        val report = File(directory, "saved-report.zip").apply { writeText("keep") }
        val other = File(directory, "unrelated.txt").apply { writeText("keep") }
        RawTraffic.configure(current, false, compressed = true)
        assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(directory))
        assertFalse(one.exists())
        assertFalse(legacy.exists())
        assertTrue(report.exists())
        assertTrue(other.exists())
        assertFalse(RawTraffic.enabled)
        assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(directory))
    }

    @Test fun activeCaptureIsRefusedWithoutChangingCurrentOrRetainedBytes() {
        val current = File(directory, "raw-traffic-current.tsv.zst")
        val retained = File(directory, "raw-traffic-old.tsv.zst").apply { writeText("keep") }
        RawTraffic.configure(current, true, compressed = true)
        RawTraffic.record("test/in", byteArrayOf(1, 2, 3))
        val originalSession = RawTraffic.activeSessionId()
        val currentBytes = current.readBytes()
        assertEquals(RetainedCaptureClearResult.ACTIVE, RawTraffic.clearRetainedIfDisabled(directory))
        assertTrue(RawTraffic.enabled)
        assertEquals(originalSession, RawTraffic.activeSessionId())
        assertArrayEquals(currentBytes, current.readBytes())
        assertEquals("keep", retained.readText())
    }

    @Test fun inaccessibleDirectoryIsFailureAndCanBeRetriedAfterRepair() {
        val blocked = File(directory, "logs").apply { writeText("not a directory") }
        RawTraffic.configure(File(blocked, "raw-traffic-current.tsv.zst"), false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(blocked))
        assertFalse(RawTraffic.enabled)
        assertTrue(blocked.delete())
        assertTrue(blocked.mkdir())
        val retained = File(blocked, "raw-traffic-retry.tsv.zst").apply { writeText("old") }
        assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(blocked))
        assertFalse(retained.exists())
        assertFalse(RawTraffic.enabled)
    }

    @Test fun anUnrelatedDirectoryIsUnavailableAndNeverDeleted() {
        val configured = File(directory, "configured").apply { mkdirs() }
        val other = File(directory, "other").apply { mkdirs() }
        val retained = File(other, "raw-traffic-other.tsv.zst").apply { writeText("keep") }
        RawTraffic.configure(File(configured, "raw-traffic-current.tsv.zst"), false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(other))
        assertTrue(retained.exists())
        assertFalse(RawTraffic.enabled)
    }

    @Test fun aConfiguredDirectoryNamedLikeCaptureIsUnavailableAndIsNotDeleted() {
        val target = File(directory, "raw-traffic-current.tsv.zst").apply { mkdir() }
        val retained = File(directory, "raw-traffic-old.tsv.zst").apply { writeText("keep") }
        RawTraffic.configure(target, false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory))
        assertTrue(target.isDirectory)
        assertTrue(retained.exists())
    }

    @Test fun symbolicLinkLogsDirectoryIsUnavailableAndNeverDeletesItsTarget() {
        val external = File(directory, "synthetic-external").apply { mkdir() }
        val retained = File(external, "raw-traffic-old.tsv.zst").apply { writeText("keep") }
        val link = File(directory, "logs")
        Files.createSymbolicLink(link.toPath(), external.toPath())
        RawTraffic.configure(File(link, "raw-traffic-current.tsv.zst"), false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(link))
        assertEquals("keep", retained.readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun symbolicLinkConfiguredCaptureIsUnavailableAndNeverDeletesItsTarget() {
        val external = File(directory, "synthetic-target").apply { writeText("keep") }
        val configured = File(directory, "raw-traffic-current.tsv.zst")
        Files.createSymbolicLink(configured.toPath(), external.toPath())
        RawTraffic.configure(configured, false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory))
        assertEquals("keep", external.readText())
        assertTrue(Files.isSymbolicLink(configured.toPath()))
    }

    @Test fun matchingSymlinkIsUnavailableBeforeAnyCaptureIsDeleted() {
        val retained = File(directory, "raw-traffic-old.tsv.zst").apply { writeText("synthetic") }
        val other = File(directory, "synthetic-target").apply { writeText("synthetic") }
        val link = File(directory, "raw-traffic-link.tsv.zst")
        Files.createSymbolicLink(link.toPath(), other.toPath())
        RawTraffic.configure(File(directory, "raw-traffic-current.tsv.zst"), false, compressed = true)
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory))
        assertTrue(retained.exists())
        assertTrue(other.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun partialFailureDoesNotClaimSuccessAndRetryFinishesTheClear() {
        val current = File(directory, "raw-traffic-current.tsv.zst")
        val first = File(directory, "raw-traffic-a.tsv.zst").apply { writeText("a") }
        val second = File(directory, "raw-traffic-b.tsv.zst").apply { writeText("b") }
        RawTraffic.configure(current, false, compressed = true)
        val failing = object : RetainedCaptureFileAccess by filesystem {
            override fun entries(directory: Path): List<Path> = listOf(first.toPath(), second.toPath())
            override fun deleteIfExists(path: Path): Boolean {
                if (path == second.toPath()) throw IOException("synthetic delete failure")
                return filesystem.deleteIfExists(path)
            }
        }
        assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory, failing))
        assertFalse(first.exists())
        assertTrue(second.exists())
        assertFalse(RawTraffic.enabled)
        assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(directory))
        assertFalse(second.exists())
    }

    @Test fun confirmedAbsentDirectoryIsDistinguishedFromUnknownStatus() {
        val absent = File(directory, "absent")
        RawTraffic.configure(File(absent, "raw-traffic-current.tsv.zst"), false, compressed = true)
        assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(absent))
        assertFalse(absent.exists())
    }

    @Test fun deniedOrFailedDirectoryStatusNeverDeletesOrClaimsSuccess() {
        val retained = File(directory, "raw-traffic-old.tsv.zst").apply { writeText("synthetic") }
        RawTraffic.configure(File(directory, "raw-traffic-current.tsv.zst"), false, compressed = true)
        for (failure in listOf(AccessDeniedException("synthetic"), IOException("synthetic"),
            SecurityException("synthetic"), UnsupportedOperationException("synthetic"))) {
            var deleted = false
            val inaccessible = object : RetainedCaptureFileAccess by filesystem {
                override fun attributes(path: Path): BasicFileAttributes {
                    if (path == directory.toPath()) throw failure
                    return filesystem.attributes(path)
                }
                override fun deleteIfExists(path: Path): Boolean {
                    deleted = true
                    return filesystem.deleteIfExists(path)
                }
            }
            assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory, inaccessible))
            assertFalse(deleted)
            assertTrue(retained.exists())
        }
    }

    @Test fun activeCaptureIsRejectedBeforeAnyFilesystemCheck() {
        RawTraffic.configure(File(directory, "raw-traffic-current.tsv.zst"), true, compressed = true)
        val noIo = object : RetainedCaptureFileAccess {
            override fun attributes(path: Path): BasicFileAttributes = error("unexpected stat")
            override fun entries(directory: Path): List<Path> = error("unexpected scan")
            override fun deleteIfExists(path: Path): Boolean = error("unexpected delete")
        }
        assertEquals(RetainedCaptureClearResult.ACTIVE, RawTraffic.clearRetainedIfDisabled(directory, noIo))
        assertTrue(RawTraffic.enabled)
    }

    @Test fun unscannableDirectoryAndUninspectableMatchingFileNeverDelete() {
        val retained = File(directory, "raw-traffic-old.tsv.zst").apply { writeText("synthetic") }
        RawTraffic.configure(File(directory, "raw-traffic-current.tsv.zst"), false, compressed = true)
        for (failList in listOf(true, false)) {
            var deleted = false
            val inaccessible = object : RetainedCaptureFileAccess by filesystem {
                override fun entries(directory: Path): List<Path> {
                    if (failList) throw IOException("synthetic enumeration failure")
                    return listOf(retained.toPath())
                }
                override fun attributes(path: Path): BasicFileAttributes {
                    if (!failList && path == retained.toPath()) throw AccessDeniedException("synthetic")
                    return filesystem.attributes(path)
                }
                override fun deleteIfExists(path: Path): Boolean {
                    deleted = true
                    return filesystem.deleteIfExists(path)
                }
            }
            assertEquals(RetainedCaptureClearResult.UNAVAILABLE, RawTraffic.clearRetainedIfDisabled(directory, inaccessible))
            assertFalse(deleted)
            assertTrue(retained.exists())
        }
    }

    @Test fun enableAndClearAreSerializedForBothLockOrders() {
        val retained = File(directory, "raw-traffic-retained.tsv.zst").apply { writeText("old") }
        val current = File(directory, "raw-traffic-current.tsv.zst")
        val worker = Executors.newSingleThreadExecutor()
        try {
            // The enable owns the lock first. The waiting clear must re-check enabled.
            val attemptingClear = CountDownLatch(1)
            val clearThread = AtomicReference<Thread>()
            val rejected = synchronized(monitor) {
                val future = worker.submit<RetainedCaptureClearResult> {
                    clearThread.set(Thread.currentThread())
                    attemptingClear.countDown()
                    RawTraffic.clearRetainedIfDisabled(directory)
                }
                assertTrue(attemptingClear.await(2, TimeUnit.SECONDS))
                awaitBlocked(clearThread)
                RawTraffic.configure(current, true, compressed = true)
                future
            }
            assertEquals(RetainedCaptureClearResult.ACTIVE, rejected.get(2, TimeUnit.SECONDS))
            assertTrue(RawTraffic.enabled)
            assertTrue(retained.exists())
            RawTraffic.configure(current, false, compressed = true)

            // The clear owns the lock first. An explicit later enable starts normally.
            val attemptingEnable = CountDownLatch(1)
            val enableThread = AtomicReference<Thread>()
            val enabledLater = synchronized(monitor) {
                val future = worker.submit {
                    enableThread.set(Thread.currentThread())
                    attemptingEnable.countDown()
                    RawTraffic.configure(current, true, compressed = true)
                }
                assertTrue(attemptingEnable.await(2, TimeUnit.SECONDS))
                awaitBlocked(enableThread)
                assertEquals(RetainedCaptureClearResult.CLEARED, RawTraffic.clearRetainedIfDisabled(directory))
                assertFalse(RawTraffic.enabled)
                assertFalse(retained.exists())
                future
            }
            enabledLater.get(2, TimeUnit.SECONDS)
            assertTrue(RawTraffic.enabled)
            assertNotNull(RawTraffic.activeSessionId())
        } finally {
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    private fun awaitBlocked(thread: AtomicReference<Thread>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (thread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals("The competing operation must already be waiting on the capture monitor",
            Thread.State.BLOCKED, thread.get()?.state)
    }
}
