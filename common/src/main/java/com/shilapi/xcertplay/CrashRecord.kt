package com.shilapi.xcertplay

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Keeps DiPlay's last uncaught exception so the next diagnostic report shows where it crashed. Android 11+ only
 * records `reason=java_crash`, which left a crash inside the DiYou launcher card without a cause (#463). The record
 * stores only validated stack metadata; older records are filtered again at export.
 */
internal object CrashRecord {
    private const val FILE = "logs/last-crash.txt"
    private const val MAX_CAUSES = 4
    private const val MAX_FRAMES = 12
    private const val MAX_OWN_FRAMES = 6
    private const val MAX_RECORD_LINES = 100
    private var installed = false
    private val fileLock = ReentrantLock()

    @Synchronized fun install(context: Context) {
        if (installed) return
        installed = true
        val file = File(context.applicationContext.filesDir, FILE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(crashHandler(file, previous))
    }

    internal fun crashHandler(
        file: File,
        previous: Thread.UncaughtExceptionHandler?,
        save: (File, String) -> Unit = { target, text -> writeRecord(target, text) },
    ) = Thread.UncaughtExceptionHandler { thread, error ->
        // Recording must never replace the crash itself or prevent delegation.
        try {
            runCatching { save(file, format(thread.name, error, System.currentTimeMillis())) }
        } finally {
            previous?.uncaughtException(thread, error)
        }
    }

    /** A concurrent crash skips recording rather than waiting for a stalled writer. */
    internal fun writeRecord(
        file: File,
        text: String,
        write: (FileOutputStream) -> Unit = { it.write(text.toByteArray(Charsets.UTF_8)) },
    ): Boolean {
        if (!fileLock.tryLock()) return false
        try {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                write(stream)
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                runCatching { atomic.failWrite(stream) }
                throw error
            }
            return true
        } finally {
            fileLock.unlock()
        }
    }

    internal fun format(threadName: String, error: Throwable, atMillis: Long): String = buildString {
        appendLine("crash atEpochMs=$atMillis thread=${safeThread(threadName)}")
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && seen.size < MAX_CAUSES && seen.add(current)) {
            appendLine((if (seen.size == 1) "" else "caused by ") + safeException(current.javaClass.name))
            val frames = current.stackTrace
            frames.take(MAX_FRAMES).forEach { appendLine("  at ${safeFrame(it.className, it.methodName, it.lineNumber)}") }
            val rest = frames.drop(MAX_FRAMES)
            val own = rest.filter(::ownFrame).take(MAX_OWN_FRAMES)
            if (own.isNotEmpty()) {
                appendLine("  ... DiPlay frames further down:")
                own.forEach { appendLine("  at ${safeFrame(it.className, it.methodName, it.lineNumber)}") }
            }
            if (rest.size > own.size) appendLine("  ... ${rest.size - own.size} more")
            current = current.cause
        }
    }

    // Thread names, exception messages and frame filenames may contain user input.
    // Symbol names retain useful locations but are still subject to the normal redactor.
    private fun safeThread(name: String): String = if (name == "main") "main" else "[other]"

    private val classNamePattern = Regex("[A-Za-z_$][A-Za-z0-9_.$]*")
    private val methodNamePattern = Regex("(?:[A-Za-z_$][A-Za-z0-9_$]*|<init>|<clinit>)")

    private fun safeException(name: String): String =
        if (name.length <= 300 && classNamePattern.matches(name)) DiagnosticRedactor.redact(name) ?: "[exception]"
        else "[exception]"

    private fun safeFrame(className: String, methodName: String, lineNumber: Int): String {
        if (className.length > 300 || methodName.length > 300 ||
            !classNamePattern.matches(className) || !methodNamePattern.matches(methodName)) return "[frame]"
        val line = if (lineNumber >= 0) ":$lineNumber" else ""
        return DiagnosticRedactor.redact("$className.$methodName($line)") ?: "[frame]"
    }

    // Parse the old on-disk format as untrusted input. Never copy arbitrary legacy text,
    // messages, thread names or filenames into either Standard or Debug reports.
    private fun safeRecord(lines: Sequence<String>): String {
        val header = Regex("^crash atEpochMs=(-?[0-9]{1,19}) thread=(.*)$")
        val exception = Regex("^(caused by )?([A-Za-z_$][A-Za-z0-9_.$]*)(?::.*)?$")
        val frame = Regex("^  at ([A-Za-z_$][A-Za-z0-9_.$]*)\\.([A-Za-z_$<>][A-Za-z0-9_$<>]*)\\((.*)\\)$")
        val count = Regex("^  \\.\\.\\. ([0-9]{1,9}) more$")
        return lines.take(MAX_RECORD_LINES).mapNotNull { line ->
            if (line.length > 1024) return@mapNotNull null
            if (line == "[exception]" || line == "caused by [exception]" || line == "  at [frame]") return@mapNotNull line
            header.matchEntire(line)?.let { match ->
                val time = match.groupValues[1].toLongOrNull() ?: return@let null
                return@mapNotNull "crash atEpochMs=$time thread=${safeThread(match.groupValues[2])}"
            }
            frame.matchEntire(line)?.let { match ->
                val location = match.groupValues[3]
                val number = location.substringAfterLast(':', "").toIntOrNull() ?: -1
                return@mapNotNull "  at ${safeFrame(match.groupValues[1], match.groupValues[2], number)}"
            }
            exception.matchEntire(line)?.let { match ->
                return@mapNotNull match.groupValues[1] + safeException(match.groupValues[2])
            }
            count.matchEntire(line)?.let { return@mapNotNull "  ... ${it.groupValues[1]} more" }
            if (line == "  ... DiPlay frames further down:") line else null
        }.mapNotNull(DiagnosticRedactor::redact).joinToString("\n")
    }

    private fun ownFrame(frame: StackTraceElement): Boolean =
        frame.className.startsWith("com.shilapi.") || frame.className.startsWith("com.shihab.")

    fun report(context: Context): String {
        val file = File(context.filesDir, FILE)
        // openRead restores an interrupted atomic write before reading the prior record.
        if (!fileLock.tryLock()) return "Crash record temporarily unavailable."
        try {
            return try {
                AtomicFile(file).openRead().bufferedReader().useLines { lines ->
                    safeRecord(lines)
                }
            } catch (_: FileNotFoundException) {
                // FileNotFoundException also covers inaccessible files and failed recovery.
                // Check both AtomicFile layouts: legacy .bak and newer .new.
                val absent = runCatching {
                    val parent = file.parentFile
                    !file.exists() && !File(file.path + ".bak").exists() &&
                        !File(file.path + ".new").exists() &&
                        (parent == null || !parent.exists() || (parent.isDirectory && parent.canRead()))
                }.getOrDefault(false)
                if (absent) "No crash recorded by this version."
                else "Crash record unreadable: FileNotFoundException"
            } catch (error: Exception) {
                "Crash record unreadable: ${error.javaClass.simpleName}"
            }
        } finally {
            fileLock.unlock()
        }
    }
}

/** Installs [CrashRecord] when the process starts, before any activity, receiver or service runs. */
class CrashRecordInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let {
            CrashRecord.install(it)
            DiagnosticLogs.initialize(it)
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
