package com.shilapi.xcertplay.update

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class UpdateApkExportIsolationTest {
    @Test(timeout = 10000) fun newerPublicationSurvivesAnOlderCopyCompletingLast() {
        val root = Files.createTempDirectory("synthetic-update").toFile()
        val oldInput = File(root, "one").apply { mkdir() }.resolve("release.apk").apply { writeText("old-synthetic") }
        val newInput = File(root, "two").apply { mkdir() }.resolve("release.apk").apply { writeText("new-synthetic") }
        val publicDir = File(root, "exports")
        val copied = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val old = UpdateDownloadAttempt.begin()
        try {
            val oldResult = worker.submit<UpdateApkExport.Saved?> {
                UpdateApkExport.copyToDirectory(publicDir, oldInput, { UpdateDownloadAttempt.isCurrent(old) }) {
                    copied.countDown(); check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(copied.await(5, TimeUnit.SECONDS))
            val newer = UpdateDownloadAttempt.begin()
            try {
                val saved = requireNotNull(UpdateApkExport.copyToDirectory(publicDir, newInput,
                    { UpdateDownloadAttempt.isCurrent(newer) }))
                assertEquals("new-synthetic", File(saved.path).readText())
                release.countDown()
                assertNull(oldResult.get(5, TimeUnit.SECONDS))
                assertEquals("new-synthetic", File(saved.path).readText())
                assertEquals(listOf(File(saved.path).name), publicDir.listFiles()!!.map { it.name })
            } finally { UpdateDownloadAttempt.invalidate(newer) }
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            root.deleteRecursively()
        }
    }

    @Test fun invalidatedOwnerRemovesOnlyItsOwnStage() {
        val root = Files.createTempDirectory("synthetic-update").toFile()
        val input = File(root, "release.apk").apply { writeText("synthetic") }
        val output = File(root, "exports").apply { mkdir() }
        val retained = File(output, "existing.apk").apply { writeText("keep") }
        val old = UpdateDownloadAttempt.begin()
        try {
            val saved = UpdateApkExport.copyToDirectory(output, input,
                { UpdateDownloadAttempt.isCurrent(old) },
                afterCopy = { UpdateDownloadAttempt.invalidate(old) })
            assertNull(saved)
            assertEquals("keep", retained.readText())
            assertEquals(listOf(retained.name), output.listFiles()!!.map { it.name })
        } finally { root.deleteRecursively() }
    }
}
