package com.shilapi.xcertplay.update

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** Copies a verified APK where a file manager can reach it. */
internal object UpdateApkExport {
    private const val APK_MIME = "application/vnd.android.package-archive"
    private val DOWNLOADS_DIRECTORY = "${Environment.DIRECTORY_DOWNLOADS}/TiPlay"

    /** Only the owner can discard this newly created copy; existing exports are untouched. */
    class Saved(val path: String, val uri: Uri?, internal val discard: () -> Unit = {})

    fun copy(context: Context, apk: File, isCurrent: () -> Boolean = { true }): Saved? {
        val source = apk.inputStream()
        try {
            if (!isCurrent()) return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try { return copyToDownloads(context.contentResolver, apk, source, isCurrent) }
                catch (error: InterruptedException) { throw error }
                catch (_: Exception) { /* Some firmware has no usable Downloads provider. */ }
            }
            if (!isCurrent()) return null
            return try {
                source.channel.position(0)
                val directory = File(context.getExternalFilesDir(null) ?: return null, "update")
                copyDirectoryWorker(directory, apk, source, isCurrent)
            } catch (error: InterruptedException) { throw error }
            catch (_: Exception) { null }
        } finally { runCatching { source.close() } }
    }

    internal fun copyToDirectory(directory: File, apk: File, isCurrent: () -> Boolean,
                                 afterCopy: () -> Unit = {}): Saved? =
        apk.inputStream().use { copyDirectoryWorker(directory, apk, it, isCurrent, afterCopy) }

    private fun copyDirectoryWorker(directory: File, apk: File, source: FileInputStream, allowed: () -> Boolean,
                                    afterCopy: () -> Unit = {}): Saved? {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Update storage is unavailable")
        val stage = File.createTempFile(".update-", ".pending", directory)
        val target = File(directory, "${apk.nameWithoutExtension}-${UUID.randomUUID()}.apk")
        var moved = false
        var keep = false
        try {
            stage.outputStream().use { source.copyTo(it) }
            afterCopy()
            if (!allowed()) return null
            Files.move(stage.toPath(), target.toPath())
            moved = true
            if (!allowed()) return null
            keep = true
            return Saved(target.absolutePath, null) { target.delete() }
        } finally {
            stage.delete()
            if (moved && !keep) target.delete()
        }
    }

    private fun copyToDownloads(resolver: ContentResolver, apk: File, source: FileInputStream, allowed: () -> Boolean): Saved? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, apk.name)
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOADS_DIRECTORY)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads could not create the update")
        var keep = false
        try {
            if (!allowed()) return null
            val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Update destination is unavailable")
            output.use { source.copyTo(it) }
            if (!allowed()) return null
            // Resolve the actual filename while the item is still pending, so a
            // blocked query does not unnecessarily leave an old export visible.
            val name = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: apk.name
            if (!allowed()) return null
            val count = resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            if (count != 1) throw IOException("Downloads could not publish the update")
            if (!allowed()) return null
            keep = true
            return Saved("$DOWNLOADS_DIRECTORY/$name", uri) { resolver.delete(uri, null, null) }
        } finally {
            if (!keep) runCatching { resolver.delete(uri, null, null) }
        }
    }
}
