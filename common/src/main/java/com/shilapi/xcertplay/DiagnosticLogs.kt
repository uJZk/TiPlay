package com.shilapi.xcertplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.shilapi.xcertplay.diagnostics.RawTraffic
import java.io.Closeable
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** One log target per app process, shared by UI, background CarPlay and ordinary AirPlay. */
internal object DiagnosticLogs {
    private val captureName = "raw-traffic-${java.util.UUID.randomUUID()}.tsv.zst"
    private val initializationLock = Any()
    private var holdCurrentCaptureState = false
    @Volatile private var current: SessionLogFile? = null
    private val captureObservers = CopyOnWriteArrayList<AtomicReference<(() -> Unit)?>>()
    // Reading a snapshot does not need Android UI infrastructure. Only create
    // the dispatcher when a capture-state observer actually needs notification.
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Notifies attached UI after an attempt to change actual capture state. */
    internal fun observeCaptureState(changed: () -> Unit): Closeable {
        val callback = AtomicReference<(() -> Unit)?>(changed)
        captureObservers.add(callback)
        return Closeable { callback.set(null); captureObservers.remove(callback) }
    }

    private fun notifyCaptureState() {
        captureObservers.forEach { callback ->
            mainHandler.post {
                // A reentrant preference listener may have scheduled this while an
                // outer transition still owns the lock; wait until it completes.
                synchronized(initializationLock) { }
                callback.get()?.invoke()
            }
        }
    }

    internal fun <T> withCaptureConfiguration(block: () -> T): T = synchronized(initializationLock) { block() }

    /** Ordinary initialization cannot change capture after a failed explicit transition. */
    fun initialize(context: Context, level: DiagnosticLogLevel? = null): SessionLogFile = try {
        synchronized(initializationLock) {
            if (holdCurrentCaptureState) {
                initializeLocked(context, currentCaptureLevel(), configure = false)
            } else {
                val requested = level ?: AirPlayPersistence.loadDiagnosticLogLevel(context)
                holdCurrentCaptureState = true
                var complete = false
                try {
                    val log = initializeLocked(context, requested, configure = true)
                    holdCurrentCaptureState = false
                    complete = true
                    log
                } finally {
                    if (!complete) {
                        holdCurrentCaptureState = true
                        DiagnosticLogPolicy.level = currentCaptureLevel()
                    }
                }
            }
        }
    } finally {
        notifyCaptureState()
    }

    /** A user-requested transition is the only way to release the failure hold. */
    internal fun applyCapturePreference(context: Context, level: DiagnosticLogLevel, persist: () -> Boolean) =
        applyCapturePreference(context, level, persist) { real -> real() }

    private fun applyCapturePreference(context: Context, level: DiagnosticLogLevel, persist: () -> Boolean,
                                       configure: (() -> Unit) -> Unit) {
        try {
            synchronized(initializationLock) {
                // A synchronous preference listener may re-enter ordinary initialize during commit.
                holdCurrentCaptureState = true
                var complete = false
                try {
                    check(persist())
                    configure { initializeLocked(context, level, configure = true); Unit }
                    holdCurrentCaptureState = false
                    complete = true
                } finally {
                    if (!complete) {
                        holdCurrentCaptureState = true
                        DiagnosticLogPolicy.level = currentCaptureLevel()
                    }
                }
            }
        } finally {
            notifyCaptureState()
        }
    }

    /** Per-call failure seam; production uses the same persistence and transition path. */
    internal fun saveLevelForTest(context: Context, level: DiagnosticLogLevel, configure: (() -> Unit) -> Unit) {
        applyCapturePreference(context, level, { AirPlayPersistence.commitDiagnosticLogLevel(context, level) }, configure)
    }

    private fun currentCaptureLevel() = if (RawTraffic.enabled) DiagnosticLogLevel.DEBUG else DiagnosticLogLevel.STANDARD

    /** Caller holds initializationLock; a held state must not configure RawTraffic. */
    private fun initializeLocked(context: Context, level: DiagnosticLogLevel, configure: Boolean): SessionLogFile {
        DiagnosticLogPolicy.level = level
        if (configure) {
            RawTraffic.configure(
                File(context.applicationContext.filesDir, "logs/$captureName"), level == DiagnosticLogLevel.DEBUG,
                if (level == DiagnosticLogLevel.DEBUG && !RawTraffic.enabled) {
                    val info = context.packageManager.getPackageInfo(context.packageName, 0)
                    "app=${context.packageName} version=${info.versionName} versionCode=${info.longVersionCode}\n" +
                        "sources=iphone,browser,usb scope=ingress-and-diagnostics format=zstd-tsv-base64-v1 compression=zstd-level-3 chunkBytes=49152 redaction=false proxyOnly=true"
                } else "", ingressOnly = true, compressed = true)
        }
        current?.let { return it }
        // A killed export cannot run its finally blocks; only our own abandoned cache artifacts are removed.
        DiagnosticTemporaryFiles.cleanAbandoned(context.applicationContext)
        val log = SessionLogFile(File(context.applicationContext.filesDir, "logs/diplay.log"))
        log.reset("TiPlay log started ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())} " +
            "pid=${Process.myPid()} detail=${level.key} lifecycle=process")
        current = log
        return log
    }

    fun append(message: String) = AsyncDiagnosticLog.append(current, message)

    fun integrityLine(): String = current?.integrityLine() ?: "LOG_INTEGRITY initialized=false coverage=unavailable"

    internal fun resetForTest() {
        check(AsyncDiagnosticLog.awaitIdle(2_000))
        synchronized(initializationLock) {
            current?.let {
                RawTraffic.configure(File(it.file.parentFile, captureName), false)
                it.close()
            }
            current = null
            holdCurrentCaptureState = false
            DiagnosticLogPolicy.level = DiagnosticLogLevel.STANDARD
        }
        notifyCaptureState()
    }
}
