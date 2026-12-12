package com.shilapi.xcertplay

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Private rolling metadata logs. Pending accepted writes retain their target through close. */
internal class SessionLogFile(
    val file: File,
    private val archiveCopy: DiagnosticArchiveCopy = DiagnosticArchiveCopy(),
    private val truncate: (File, String) -> Unit = { target, text -> target.writeText(text) },
    private val appendBytes: (File, ByteArray) -> Unit = { target, bytes -> target.appendBytes(bytes) },
    private val repairBoundary: (File) -> Unit = DiagnosticLineBoundary::repair,
) : Closeable {
    private val stateLock = Any()
    private var closing = false
    private var pending = 0
    private val written = AtomicLong()
    private val filtered = AtomicLong()
    private val privacyFiltered = AtomicLong()
    private val dropped = AtomicLong()
    private val writeFailures = AtomicLong()
    private val rejectedAfterClose = AtomicLong()
    @Volatile private var lastFailure = "none"
    private var reportedLoss = 0L // guarded by storageLock
    // Object-local progress. A new target or process starts a new rotation.
    private var rotationStep: Int? = null // guarded by storageLock
    private var needsBoundaryRepair = false // guarded by storageLock

    fun reset(header: String) = storageLock.withLock {
        if (synchronized(stateLock) { closing }) return@withLock
        runCatching {
            val directory = file.parentFile
            if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
                throw java.io.IOException("Diagnostic storage unavailable")
            }
            archiveCopy.cleanInterrupted(file.parentFile ?: File("."))
            rotate()
            truncate(file, "")
            finishRotation()
        }.onFailure(::recordWriteFailure)
        append(header)
    }

    fun append(line: String) {
        val safe = prepare(line) ?: return
        if (!reserve()) return
        try {
            appendReserved(safe)
        } finally {
            complete()
        }
    }

    internal fun prepare(message: String, observedAtMillis: Long = System.currentTimeMillis()): String? {
        if (com.shilapi.xcertplay.diagnostics.RawTraffic.enabled) {
            com.shilapi.xcertplay.diagnostics.RawTraffic.recordMetadataAsync("android/log", message.toByteArray(Charsets.UTF_8), observedAtMillis)
        }
        // Full Debug text lives in the realtime Zstandard journal. Rolling metadata is always safe.
        val safe = DiagnosticRedactor.redact(message)
        if (safe == null) {
            privacyFiltered.incrementAndGet()
            return null
        }
        if (!DiagnosticLogPolicy.shouldRecord(safe)) {
            filtered.incrementAndGet()
            return null
        }
        return safe
    }

    internal fun reserve(): Boolean = synchronized(stateLock) {
        if (closing) {
            rejectedAfterClose.incrementAndGet()
            return@synchronized false
        }
        pending++
        true
    }

    internal fun appendReserved(safe: String) = storageLock.withLock {
        runCatching {
            val lost = dropped.get() + writeFailures.get() + rejectedAfterClose.get()
            // Persist recovery evidence so a later process can still see earlier logging gaps.
            val marker = if (lost > reportedLoss) "LOG_INTEGRITY_LOSS queueDropped=${dropped.get()} " +
                "writeFailures=${writeFailures.get()} rejectedAfterClose=${rejectedAfterClose.get()} " +
                "coverage=partial scope=acceptedMetadata retention=rolling\n" else ""
            val bytes = (marker + safe + "\n").toByteArray(Charsets.UTF_8)
            // A boundary repair may add one byte; reserve space before deciding to rotate.
            val repairAllowance = if (needsBoundaryRepair) 1L else 0L
            if (rotationPending() || file.length() + bytes.size + repairAllowance > MAX_BYTES) {
                rotate()
                truncate(file, "LOG_CONTINUATION retention=rolling\n")
                finishRotation()
            }
            if (needsBoundaryRepair) repairBoundary(file)
            // An exception can leave a partial line, even when append reports failure.
            needsBoundaryRepair = true
            appendBytes(file, bytes)
            needsBoundaryRepair = false
            reportedLoss = lost
            written.incrementAndGet()
        }.onFailure(::recordWriteFailure)
        Unit
    }

    internal fun complete(droppedFromQueue: Boolean = false) {
        if (droppedFromQueue) dropped.incrementAndGet()
        synchronized(stateLock) { pending-- }
    }

    internal fun recordWriteFailure(error: Throwable) {
        writeFailures.incrementAndGet()
        lastFailure = error.javaClass.simpleName.filter { it.isLetterOrDigit() || it == '_' }.take(64).ifEmpty { "OTHER" }
    }

    fun integrityLine(): String {
        val (pendingCount, closingNow) = synchronized(stateLock) { pending to closing }
        val lost = dropped.get() + writeFailures.get() + rejectedAfterClose.get()
        return "LOG_INTEGRITY written=${written.get()} filtered=${filtered.get()} privacyFiltered=${privacyFiltered.get()} " +
            "queueDropped=${dropped.get()} writeFailures=${writeFailures.get()} rejectedAfterClose=${rejectedAfterClose.get()} " +
            "pending=$pendingCount closing=$closingNow coverage=${if (lost == 0L && pendingCount == 0) "complete" else "partial"} " +
            "lastWriteFailure=$lastFailure scope=acceptedMetadata retention=rolling"
    }

    // Rotation state belongs to this target and is guarded by storageLock.
    private fun rotationPending() = rotationStep != null

    private fun rotate() {
        if (rotationStep == null) {
            if (!file.exists() || file.length() == 0L) return
            rotationStep = ARCHIVE_NAMES.lastIndex
        }
        while (true) {
            val step = requireNotNull(rotationStep)
            if (step < 0) return // Copies complete; current file still needs truncation.
            if (step == 0) archiveCopy.copy(file, File(file.parentFile, ARCHIVE_NAMES.first()))
            else {
                val source = File(file.parentFile, ARCHIVE_NAMES[step - 1])
                val destination = File(file.parentFile, ARCHIVE_NAMES[step])
                if (source.exists()) archiveCopy.copy(source, destination)
            }
            // Failed copies leave this step pending; retries do not shift older archives again.
            rotationStep = step - 1
        }
    }

    private fun finishRotation() { rotationStep = null }
    /** Reject new entries; entries already accepted by the async queue can still finish. */
    override fun close() { synchronized(stateLock) { closing = true } }

    companion object {
        // Covers rotation and report snapshots across old and new target objects.
        internal val storageLock = ReentrantLock()
        const val MAX_BYTES = 512 * 1024L
        private val ARCHIVE_NAMES = listOf("previous.log") + (2..7).map { "previous-$it.log" }
        val REPORT_NAMES = ARCHIVE_NAMES.reversed() + "diplay.log"
    }
}

/** Called only under SessionLogFile.storageLock. The staging file is private and same-directory. */
internal class DiagnosticArchiveCopy(
    private val output: (File) -> OutputStream = { it.outputStream() },
    private val replace: (File, File) -> Boolean = { temporary, destination -> temporary.renameTo(destination) },
) {
    private fun staging(directory: File) = File(directory, ".tiplay-log-rotation.tmp")

    fun cleanInterrupted(directory: File) {
        val temporary = staging(directory)
        if (temporary.exists() && !temporary.delete()) throw IOException("Diagnostic rotation cleanup failed")
    }

    /** Copies are committed individually. This is not a transaction across all archive names. */
    fun copy(source: File, destination: File) {
        val temporary = staging(destination.parentFile ?: File("."))
        try {
            source.inputStream().use { input -> output(temporary).use { sink -> input.copyTo(sink) } }
            // On Android/Linux this same-directory rename replaces the target atomically.
            if (!replace(temporary, destination)) throw IOException("Diagnostic rotation replace failed")
        } finally {
            // A killed process can leave this file; reset() removes it on next initialization.
            temporary.delete()
        }
    }
}

/** Restore a line boundary after an append whose final byte is unknown. */
internal object DiagnosticLineBoundary {
    fun repair(file: File) {
        RandomAccessFile(file, "rw").use { stream ->
            val size = stream.length()
            if (size > 0) {
                stream.seek(size - 1)
                if (stream.read() != '\n'.code) {
                    stream.seek(size)
                    stream.write('\n'.code)
                }
            }
        }
    }
}
