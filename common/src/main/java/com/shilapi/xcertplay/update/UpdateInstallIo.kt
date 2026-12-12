package com.shilapi.xcertplay.update

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One unqueued worker bounds potentially blocking reads from external providers. */
internal object UpdateInstallIo {
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        SynchronousQueue<Runnable>(), { task -> Thread(task, "diplay-update-install").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())

    fun execute(task: Runnable) { executor.execute(task) }

    fun sameContent(context: Context, uri: Uri, verified: File): Boolean = try {
        val copy = context.contentResolver.openInputStream(uri)?.use { UpdateChecksums.sha256Hex(it) }
        copy != null && copy == UpdateChecksums.sha256Hex(verified)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }
}
