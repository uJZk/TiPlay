package com.shilapi.xcertplay

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.widget.TextView
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.diagnostics.RetainedCaptureClearResult
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.IOException
import java.io.Closeable
import java.nio.file.Files
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException

internal enum class DiagnosticLogAction(val stops: Boolean = false, val shares: Boolean = false) {
    SAVE, SHARE(shares = true), STOP_EXPORT(stops = true), STOP_SHARE(stops = true, shares = true), STOP(stops = true), RETRY_CLEAR
}

internal class CaptureStillActive : IllegalStateException()
internal class CaptureStateUnavailable : IllegalStateException()

/** The report is already usable; capture cleanup failed and its original error remains available. */
internal class DiagnosticCleanupAfterExportFailed(
    val report: DiagnosticExportStore.SavedReport,
    cause: Exception,
) : IOException("Diagnostic report saved but capture cleanup failed", cause)

/** A lifecycle-safe cleanup category. It intentionally does not represent the original cause. */
internal class DiagnosticRecoveredCleanupFailure(val report: DiagnosticExportStore.SavedReport) :
    IOException("Diagnostic cleanup failed")

/** A live switch can own a retained STOP result without the coordinator owning a View. */
internal interface DiagnosticSwitchPresenter {
    fun canPresentStop(): Boolean
    fun presentStop(outcomeId: Long, @androidx.annotation.StringRes message: Int, persistent: Boolean, acknowledge: () -> Unit): Boolean
    fun retireStop()
    fun revealStop(outcomeId: Long): Boolean = false
}

/** Optional failure feedback owned by the still-visible action that requested a share. */
internal interface DiagnosticShareFailureReceiver {
    fun showAutomaticShareFailure(): Boolean
    fun presentNoReportFailure(@androidx.annotation.StringRes message: Int, outcomeId: Long,
        acknowledge: () -> Unit, release: () -> Unit): Dialog? = null
    fun retireNoReportFailure(outcomeId: Long) = Unit
    fun retireExportSourceForSavedReport() = Unit
}

/** The original live clear control may display the retained success inline. */
internal interface DiagnosticClearSuccessReceiver {
    fun showClearSuccess(): Boolean
}

/** One serialized path for save/share/stop; exported files are independent of capture cleanup. */
internal object DiagnosticLogActions {
    @Volatile var busy = false
        private set

    private class BusyObserver(private val listener: (Boolean) -> Unit) {
        private var closed = false
        @Synchronized fun deliver(value: Boolean) { if (!closed) listener(value) }
        @Synchronized fun close() { closed = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val busyObservers = mutableMapOf<Long, BusyObserver>()
    private var nextObserverId = 0L
    private val outcomes = DiagnosticOutcomeCoordinator()
    private class SwitchRegistration(activity: Activity, presenter: DiagnosticSwitchPresenter) {
        val activity = WeakReference(activity)
        val presenter = WeakReference(presenter)
    }
    private val switchPresenters = mutableListOf<WeakReference<SwitchRegistration>>()
    private var displayedSwitch = WeakReference<SwitchRegistration>(null)
    private var displayedSwitchHost = 0L
    private var displayedSwitchOutcome = 0L
    private var switchDisplayGeneration = 0L

    /** The page owns this registration and closes it on detach. */
    @Synchronized fun registerSwitch(activity: Activity, presenter: DiagnosticSwitchPresenter): Closeable {
        val registration = SwitchRegistration(activity, presenter)
        switchPresenters.removeAll { it.get() == null }
        switchPresenters.add(WeakReference(registration))
        mainHandler.post { deliverOutcome() }
        return Closeable {
            synchronized(this) {
                val presenter = registration.presenter.get()
                if (presenter != null) switchRetired(presenter) else releaseSwitchPresentation(registration)
                switchPresenters.removeAll { it.get() == null || it.get() === registration }
            }
        }
    }

    @Synchronized fun switchReady(activity: Activity, requestedOutcomeId: Long? = null): Boolean {
        if (requestedOutcomeId != null && outcomes.pendingId(DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) != requestedOutcomeId)
            return false
        val alreadyDisplayed = displayedSwitch.get()
        if (requestedOutcomeId != null && alreadyDisplayed?.activity?.get() === activity &&
            displayedSwitchHost == currentHostToken && displayedSwitchOutcome == requestedOutcomeId) {
            alreadyDisplayed.presenter.get()?.revealStop(requestedOutcomeId)
            return true
        }
        val targetReady = switchPresenters.any { it.get()?.let { entry ->
            entry.activity.get() === activity && entry.presenter.get()?.canPresentStop() == true
        } == true }
        if (requestedOutcomeId != null && targetReady && resumedHosts.any { it.get() === activity } && currentHost.get() !== activity) {
            // A user explicitly requested this result in another resumed window.
            // Revoke the old presentation without acknowledging its lease.
            releaseSwitchPresentation(displayedSwitch.get())
            outcomes.release(currentHostToken)
            currentHost = WeakReference(activity)
            currentHostToken = outcomes.newHost()
            hostResumed = true
        }
        val current = currentHost.get()
        val currentCanPresent = switchPresenters.any { it.get()?.let { entry ->
            entry.activity.get() === current && entry.presenter.get()?.canPresentStop() == true
        } == true }
        if (current !== activity && !currentCanPresent && resumedHosts.any { it.get() === activity }) hostResumed(activity)
        mainHandler.post { deliverOutcome() }
        return true
    }

    @Synchronized fun switchRetired(presenter: DiagnosticSwitchPresenter) {
        val registration = displayedSwitch.get()
        if (registration?.presenter?.get() === presenter) {
            releaseSwitchPresentation(registration)
            val fallback = resumedHosts.asReversed().firstNotNullOfOrNull { weak ->
                val host = weak.get() ?: return@firstNotNullOfOrNull null
                if (host === currentHost.get()) return@firstNotNullOfOrNull null
                val ready = switchPresenters.any { it.get()?.let { entry ->
                    entry.activity.get() === host && entry.presenter.get() !== presenter &&
                        entry.presenter.get()?.canPresentStop() == true
                } == true }
                host.takeIf { ready }
            }
            if (fallback != null) hostResumed(fallback)
        }
    }

    private fun releaseSwitchPresentation(registration: SwitchRegistration?) {
        if (registration == null || displayedSwitch.get() !== registration) return
        outcomes.release(displayedSwitchHost, displayedSwitchOutcome)
        switchDisplayGeneration++
        displayedSwitch.clear()
        displayedSwitchHost = 0L
        displayedSwitchOutcome = 0L
        registration.presenter.get()?.retireStop()
    }

    private fun acknowledgeSwitch(registration: SwitchRegistration, token: Long, id: Long, generation: Long) {
        synchronized(this) {
            if (displayedSwitch.get() !== registration || displayedSwitchHost != token ||
                displayedSwitchOutcome != id || switchDisplayGeneration != generation) return
            if (!outcomes.acknowledge(token, id)) return
            displayedSwitch.clear()
            displayedSwitchHost = 0L
            displayedSwitchOutcome = 0L
            switchDisplayGeneration++
            // A pending result disables the switch until it has been acknowledged.
            busyObservers.keys.forEach { postBusy(it, busy) }
        }
    }
    private var currentHost = WeakReference<Activity>(null)
    // Weak entries let another simultaneously resumed window take over after pause.
    private val resumedHosts = mutableListOf<WeakReference<Activity>>()
    private var currentHostToken = 0L
    private var hostResumed = false
    private var originToken = 0L
    private var originEligible = false
    private var autoShared = false
    private var displayedHostToken = 0L
    private var displayedOutcomeId = 0L
    private var displayedDialog = WeakReference<Dialog>(null)
    // A leased inline message shares its source window; handoff retires only the message.
    private var displayedInlineRetire: (() -> Unit)? = null
    private var completionCallback = WeakReference<((Result<DiagnosticExportStore.SavedReport?>) -> Unit)>(null)

    /** Main-thread snapshots, ordered with transitions; caller owns the registration. */
    @Synchronized fun observeBusy(listener: (Boolean) -> Unit): Closeable {
        val id = nextObserverId++
        val observer = BusyObserver(listener)
        busyObservers[id] = observer
        postBusy(id, busy)
        return Closeable {
            val removed = synchronized(this) { busyObservers.remove(id) }
            removed?.close()
        }
    }

    private fun postBusy(id: Long, value: Boolean) {
        mainHandler.post {
            val observer = synchronized(this) { busyObservers[id] }
            observer?.deliver(value)
        }
    }

    @Synchronized private fun transitionBusy(value: Boolean) {
        if (busy == value) return
        busy = value
        busyObservers.keys.forEach { postBusy(it, value) }
    }

    @Synchronized fun hasPendingSwitchOutcome(): Boolean =
        outcomes.hasPending(DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH)
    @Synchronized fun pendingSwitchOutcomeId(): Long? =
        outcomes.pendingId(DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH)

    /** Serialize synchronous capture enable with every asynchronous log action. */
    @Synchronized fun runWhenIdle(operation: () -> Unit): Boolean {
        if (busy || outcomes.hasPending()) {
            if (outcomes.hasPending()) mainHandler.post { deliverOutcome() }
            return false
        }
        operation()
        return true
    }

    fun perform(activity: Activity, action: DiagnosticLogAction, changed: () -> Unit = {},
                sharePrepared: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null) {
        tryPerform(activity, action, changed, sharePrepared)
    }

    @Synchronized fun tryPerform(activity: Activity, action: DiagnosticLogAction, changed: () -> Unit = {},
                                 sharePrepared: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null): Boolean {
        if (busy || outcomes.hasPending()) {
            if (outcomes.hasPending()) mainHandler.post { deliverOutcome() }
            return false
        }
        startTracked(activity, action, changed, sharePrepared) { context, selected, onSaved ->
            execute(context, selected, onSaved = onSaved)
        }
        return true
    }

    @Synchronized fun tryStopFromSwitch(activity: Activity, changed: () -> Unit = {}): Boolean {
        if (busy || outcomes.hasPending()) {
            if (outcomes.hasPending()) mainHandler.post { deliverOutcome() }
            return false
        }
        startTracked(activity, DiagnosticLogAction.STOP, changed, null,
            target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { context, selected, onSaved ->
            execute(context, selected, onSaved = onSaved)
        }
        return true
    }

    /** Per-call executor seam for tests; concurrency and completion behavior stay shared. */
    @Synchronized internal fun performForTest(
        activity: Activity, action: DiagnosticLogAction, changed: () -> Unit = {},
        sharePrepared: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null,
        execute: (Context, DiagnosticLogAction) -> DiagnosticExportStore.SavedReport?,
    ): Boolean {
        if (busy || outcomes.hasPending()) return false
        startTracked(activity, action, changed, sharePrepared) { context, selected, onSaved ->
            execute(context, selected).also { if (it != null) onSaved(it) }
        }
        return true
    }

    /** Checkpoint-aware seam for deterministic lifecycle and cancellation tests. */
    @Synchronized internal fun performTrackedForTest(
        activity: Activity, action: DiagnosticLogAction,
        sharePrepared: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null,
        uncaught: Thread.UncaughtExceptionHandler? = null,
        changed: () -> Unit = {},
        startWorker: (Thread) -> Unit = { it.start() },
        contextProvider: (Activity) -> Context = { it.applicationContext },
        target: DiagnosticOutcomeCoordinator.Target = DiagnosticOutcomeCoordinator.Target.DEFAULT,
        operation: (Context, DiagnosticLogAction, (DiagnosticExportStore.SavedReport) -> Unit) -> DiagnosticExportStore.SavedReport?,
    ): Boolean {
        if (busy || outcomes.hasPending()) return false
        startTracked(activity, action, changed, sharePrepared, uncaught, startWorker, contextProvider, target, operation)
        return true
    }

    /** Activity attachment is weak; an operation never owns a screen or its callbacks. */
    @Synchronized fun hostResumed(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        resumedHosts.removeAll { entry ->
            val existing = entry.get()
            existing == null || existing === activity || existing.isFinishing || existing.isDestroyed
        }
        resumedHosts.add(WeakReference(activity))
        // Multiple activities can be resumed simultaneously. Do not steal a
        // visible result just because another window also resumed.
        if (currentHost.get() !== activity && hostResumed &&
            (displayedDialog.get()?.isShowing == true || displayedSwitch.get()?.presenter?.get()?.canPresentStop() == true)) return
        if (currentHost.get() !== activity) {
            releaseSwitchPresentation(displayedSwitch.get())
            outcomes.release(currentHostToken)
            currentHost = WeakReference(activity)
            currentHostToken = outcomes.newHost()
        }
        hostResumed = true
        mainHandler.post { deliverOutcome() }
    }

    @Synchronized fun hostPaused(activity: Activity) {
        resumedHosts.removeAll { entry ->
            val existing = entry.get()
            existing == null || existing === activity || existing.isFinishing || existing.isDestroyed
        }
        if (currentHost.get() !== activity) return
        hostResumed = false
        releaseSwitchPresentation(displayedSwitch.get())
        outcomes.release(currentHostToken)
        if (originToken == currentHostToken) originEligible = false
        // Another window can already be resumed and may not receive onResume again.
        val fallback = resumedHosts.asReversed().firstNotNullOfOrNull { it.get() }
        if (fallback != null) {
            // A paused split-screen window can still be visible; retire its view
            // without acknowledging before handing the result to another window.
            if (displayedHostToken == currentHostToken) {
                val retire = displayedInlineRetire
                if (retire != null) retire() else displayedDialog.get()?.dismiss()
            }
            currentHost = WeakReference(fallback)
            currentHostToken = outcomes.newHost()
            hostResumed = true
            mainHandler.post { deliverOutcome() }
        }
    }

    /** A dismissed origin must not cause an automatic chooser after completion. */
    @Synchronized fun discardShareCallback(callback: (Result<DiagnosticExportStore.SavedReport?>) -> Unit) {
        if (completionCallback.get() === callback) {
            completionCallback.clear()
            originEligible = false
        }
    }

    /** Returns true when an unacknowledged result owns the diagnostic UI. */
    fun presentPending(activity: Activity): Boolean {
        if (!outcomes.hasPending()) return false
        // An explicit request in another window moves, but never acknowledges,
        // the current presentation. A late dismissal is guarded by outcome id.
        val (oldDialog, retireInline) = synchronized(this) {
            if (currentHost.get() !== activity && hostResumed) displayedDialog.get() to displayedInlineRetire
            else null to null
        }
        if (retireInline != null) retireInline() else oldDialog?.dismiss()
        hostResumed(activity)
        return true
    }

    @Synchronized private fun startTracked(
        activity: Activity,
        action: DiagnosticLogAction,
        changed: () -> Unit,
        sharePrepared: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)?,
        uncaught: Thread.UncaughtExceptionHandler? = null,
        startWorker: (Thread) -> Unit = { it.start() },
        contextProvider: (Activity) -> Context = { it.applicationContext },
        target: DiagnosticOutcomeCoordinator.Target = DiagnosticOutcomeCoordinator.Target.DEFAULT,
        operation: (Context, DiagnosticLogAction, (DiagnosticExportStore.SavedReport) -> Unit) -> DiagnosticExportStore.SavedReport?,
    ) {
        if (busy || outcomes.hasPending()) return
        if (currentHost.get() !== activity || !hostResumed) hostResumed(activity)
        val callback = WeakReference<((Result<DiagnosticExportStore.SavedReport?>) -> Unit)>(sharePrepared)
        val id = outcomes.tryStart(action, target) ?: return
        originToken = currentHostToken
        originEligible = true
        autoShared = false
        completionCallback = callback
        var acquiringContext = false
        try {
            transitionBusy(true)
            acquiringContext = true
            val app = contextProvider(activity)
            acquiringContext = false
            changed()
            val worker = Thread({
                var fatal: Throwable? = null
                val status = try {
                    val report = operation(app, action) { outcomes.saved(id, it) }
                    if (report != null) outcomes.saved(id, report)
                    DiagnosticOutcomeCoordinator.Status.SUCCESS
                } catch (failure: Exception) {
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                    if (failure is DiagnosticCleanupAfterExportFailed) outcomes.saved(id, failure.report)
                    when (failure) {
                        is CancellationException, is InterruptedException -> when (action) {
                            DiagnosticLogAction.RETRY_CLEAR -> DiagnosticOutcomeCoordinator.Status.CLEAR_UNKNOWN
                            DiagnosticLogAction.STOP -> DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN
                            else -> DiagnosticOutcomeCoordinator.Status.CANCELLED
                        }
                        is CaptureStillActive -> DiagnosticOutcomeCoordinator.Status.CAPTURE_ACTIVE
                        is CaptureStateUnavailable -> DiagnosticOutcomeCoordinator.Status.CAPTURE_UNAVAILABLE
                        is DiagnosticCleanupAfterExportFailed -> DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED
                        is DiagnosticArchiveUnavailable -> DiagnosticOutcomeCoordinator.Status.STORAGE_UNAVAILABLE
                        else -> if (action == DiagnosticLogAction.RETRY_CLEAR)
                            DiagnosticOutcomeCoordinator.Status.CLEAR_FAILED else DiagnosticOutcomeCoordinator.Status.FAILED
                    }
                } catch (failure: Throwable) {
                    // VM errors are not ordinary failures. Retain the checkpoint and release
                    // busy first, then preserve normal uncaught-error behavior.
                    fatal = failure
                    when (action) {
                        DiagnosticLogAction.RETRY_CLEAR -> DiagnosticOutcomeCoordinator.Status.CLEAR_UNKNOWN
                        DiagnosticLogAction.STOP -> DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN
                        else -> DiagnosticOutcomeCoordinator.Status.FAILED
                    }
                }
                synchronized(this) {
                    // Both transitions happen before anyone can start or overwrite an operation.
                    outcomes.complete(id, status)
                    // Publish the pending result and queue its delivery before exposing idle.
                    mainHandler.post { deliverOutcome() }
                    transitionBusy(false)
                }
                fatal?.let { throw it }
            }, "tiplay-log-action")
            if (uncaught != null) worker.uncaughtExceptionHandler = uncaught
            startWorker(worker)
        } catch (failure: Throwable) {
            finishFailedStart(id, failure)
            // Context failures used to be delivered as normal operation failures.
            // Keep that feedback while preserving cancellation and fatal errors.
            if (!acquiringContext || failure is CancellationException || failure is InterruptedException || failure !is Exception)
                throw failure
        }
    }

    @Synchronized private fun finishFailedStart(id: Long, failure: Throwable) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        val status = if (failure is CancellationException || failure is InterruptedException)
            DiagnosticOutcomeCoordinator.Status.CANCELLED else DiagnosticOutcomeCoordinator.Status.FAILED
        outcomes.complete(id, status)
        mainHandler.post { deliverOutcome() }
        transitionBusy(false)
    }

    private fun deliverOutcome() {
        val host: Activity
        val token: Long
        val outcome: DiagnosticOutcomeCoordinator.Outcome
        val shareAutomatically: Boolean
        val callback: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)?
        synchronized(this) {
            host = currentHost.get() ?: return
            if (!hostResumed || host.isFinishing || host.isDestroyed) return
            token = currentHostToken
            val inline = displayedSwitch.get()
            if (inline != null && displayedSwitchHost == token) return
            val existing = displayedDialog.get()
            if (displayedHostToken == token && existing?.isShowing == true) {
                val reclaimed = outcomes.claim(token)
                if (reclaimed == null || reclaimed.id == displayedOutcomeId) return
                outcome = reclaimed // A newer outcome is not the old still-closing dialog.
            } else outcome = outcomes.claim(token) ?: return
            callback = if (originToken == token) completionCallback.get() else null
            shareAutomatically = outcome.action.shares && outcome.report != null && callback != null &&
                (outcome.status == DiagnosticOutcomeCoordinator.Status.SUCCESS ||
                    outcome.status == DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED) &&
                originToken == token && originEligible && !autoShared
            if (shareAutomatically) autoShared = true
        }
        if (outcome.target == DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) {
            val registration = synchronized(this) {
                switchPresenters.removeAll { it.get() == null }
                switchPresenters.asReversed().firstNotNullOfOrNull { it.get()?.takeIf { entry ->
                    entry.activity.get() === host && entry.presenter.get()?.canPresentStop() == true
                } }
            }
            if (registration == null) {
                outcomes.release(token, outcome.id)
                // Another already-resumed window may have a visible switch even if
                // the current host resumed while this operation was still running.
                val fallback = synchronized(this) {
                    resumedHosts.asReversed().firstNotNullOfOrNull { weak ->
                        val candidate = weak.get() ?: return@firstNotNullOfOrNull null
                        if (candidate === host) return@firstNotNullOfOrNull null
                        candidate.takeIf { other -> switchPresenters.any { it.get()?.let { entry ->
                            entry.activity.get() === other && entry.presenter.get()?.canPresentStop() == true
                        } == true } }
                    }
                }
                if (fallback != null) hostResumed(fallback)
                return
            }
            val message = when (outcome.status) {
                DiagnosticOutcomeCoordinator.Status.SUCCESS -> R.string.settings_capture_cleared
                DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN -> R.string.settings_capture_stop_unknown
                DiagnosticOutcomeCoordinator.Status.CANCELLED -> R.string.settings_report_cancelled
                else -> R.string.settings_logs_action_failed
            }
            val generation = synchronized(this) {
                displayedSwitch = WeakReference(registration)
                displayedSwitchHost = token
                displayedSwitchOutcome = outcome.id
                ++switchDisplayGeneration
            }
            val shown = try {
                registration.presenter.get()?.presentStop(outcome.id, message,
                    outcome.status != DiagnosticOutcomeCoordinator.Status.SUCCESS) {
                    acknowledgeSwitch(registration, token, outcome.id, generation)
                } == true
            } catch (_: Exception) { false }
            if (!shown) synchronized(this) { releaseSwitchPresentation(registration) }
            return
        }
        val report = outcome.report
        val isWarning = outcome.status != DiagnosticOutcomeCoordinator.Status.SUCCESS
        try {
            callback?.invoke(when {
                outcome.status == DiagnosticOutcomeCoordinator.Status.CANCELLED -> Result.failure(CancellationException("Diagnostic operation cancelled"))
                report != null && outcome.status == DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED ->
                    Result.failure(DiagnosticRecoveredCleanupFailure(report))
                outcome.status == DiagnosticOutcomeCoordinator.Status.STORAGE_UNAVAILABLE -> Result.failure(DiagnosticArchiveUnavailable())
                isWarning -> Result.failure(IOException("Diagnostic operation failed"))
                else -> Result.success(report)
            })
        } catch (_: CancellationException) {
            outcomes.release(token, outcome.id)
            return
        } catch (_: Exception) {
            // The retained result remains available in the report dialog below.
        }
        if (report == null && isWarning && (outcome.action.shares || outcome.action == DiagnosticLogAction.RETRY_CLEAR ||
                outcome.action == DiagnosticLogAction.SAVE || outcome.action == DiagnosticLogAction.STOP_EXPORT)) {
            val receiver = callback as? DiagnosticShareFailureReceiver
            val ownsOrigin = synchronized(this) {
                hostResumed && currentHostToken == token && originToken == token && originEligible &&
                    completionCallback.get() === callback
            }
            var sourceDialog: Dialog? = null
            val acknowledge = {
                synchronized(this) {
                    if (displayedHostToken == token && displayedOutcomeId == outcome.id &&
                        displayedDialog.get() === sourceDialog && outcomes.acknowledge(token, outcome.id)) {
                        clearDisplayed(token, outcome.id)
                    }
                }
            }
            val release = {
                synchronized(this) {
                    outcomes.release(token, outcome.id)
                    if (displayedDialog.get() === sourceDialog) clearDisplayed(token, outcome.id)
                }
            }
            val shown = if (ownsOrigin && receiver != null) try {
                receiver.presentNoReportFailure(noReportMessage(outcome.status), outcome.id, acknowledge, release)
            } catch (_: Exception) { null } else null
            sourceDialog = shown
            if (shown != null) {
                val stillOwnsOrigin = synchronized(this) {
                    if (hostResumed && currentHostToken == token && originToken == token && originEligible &&
                        completionCallback.get() === callback) {
                        displayedHostToken = token
                        displayedOutcomeId = outcome.id
                        displayedDialog = WeakReference(shown)
                        displayedInlineRetire = { receiver?.retireNoReportFailure(outcome.id) }
                        true
                    } else false
                }
                if (stillOwnsOrigin) return
                receiver?.retireNoReportFailure(outcome.id)
            }
        }
        if (report == null && !isWarning) {
            if (outcome.action == DiagnosticLogAction.RETRY_CLEAR) {
                val receiver = callback as? DiagnosticClearSuccessReceiver
                val ownsOrigin = synchronized(this) {
                    hostResumed && currentHostToken == token && originToken == token && originEligible &&
                        completionCallback.get() === callback
                }
                val shown = ownsOrigin && receiver != null && try {
                    receiver.showClearSuccess()
                } catch (_: Exception) { false }
                val stillOwnsOrigin = synchronized(this) {
                    hostResumed && currentHostToken == token && originToken == token && originEligible &&
                        completionCallback.get() === callback
                }
                if (shown && stillOwnsOrigin) {
                    outcomes.acknowledge(token, outcome.id)
                    return
                }
            }
            val message = if (outcome.action == DiagnosticLogAction.RETRY_CLEAR)
                R.string.settings_capture_clear_retained_success else R.string.settings_capture_cleared
            if (outcome.action == DiagnosticLogAction.RETRY_CLEAR && AirPlayPersistence.isPhoneBrowserMode(host)) {
                try {
                    val dialog = A2uiDiagnosticOutcomeDialog(host, message, isError = false,
                        onAcknowledged = { outcomes.acknowledge(token, outcome.id) },
                        onDismissed = { outcomes.release(token, outcome.id); clearDisplayed(token, outcome.id) }).show()
                    val stillOwnsHost = synchronized(this) {
                        if (hostResumed && currentHostToken == token && !host.isFinishing && !host.isDestroyed) {
                            displayedHostToken = token
                            displayedOutcomeId = outcome.id
                            displayedDialog = WeakReference(dialog)
                            true
                        } else false
                    }
                    if (!stillOwnsHost) {
                        outcomes.release(token, outcome.id)
                        dialog.dismiss()
                    }
                } catch (_: Exception) {
                    outcomes.release(token, outcome.id)
                }
                return
            }
            Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
            outcomes.acknowledge(token, outcome.id)
            return
        }
        try {
            val dialog = if (report != null) {
                if (outcome.action == DiagnosticLogAction.SAVE || outcome.action == DiagnosticLogAction.STOP_EXPORT) {
                    val ownsOrigin = synchronized(this) {
                        hostResumed && currentHostToken == token && originToken == token && originEligible &&
                            completionCallback.get() === callback
                    }
                    if (ownsOrigin) (callback as? DiagnosticShareFailureReceiver)?.retireExportSourceForSavedReport()
                }
                BrowserDiagnosticResultUi.saved(host, report,
                    warning = when (outcome.status) {
                        DiagnosticOutcomeCoordinator.Status.SUCCESS -> null
                        DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED -> R.string.settings_report_cleanup_failed
                        DiagnosticOutcomeCoordinator.Status.CANCELLED -> R.string.settings_report_saved_cancelled
                        else -> R.string.settings_report_saved_incomplete
                    },
                    offerShare = outcome.action.shares,
                    onAcknowledged = { outcomes.acknowledge(token, outcome.id) },
                    onDismissed = { outcomes.release(token, outcome.id); clearDisplayed(token, outcome.id) })
            } else {
                val message = noReportMessage(outcome.status)
                if (AirPlayPersistence.isPhoneBrowserMode(host)) {
                    A2uiDiagnosticOutcomeDialog(host, message,
                        onAcknowledged = { outcomes.acknowledge(token, outcome.id) },
                        onDismissed = { outcomes.release(token, outcome.id); clearDisplayed(token, outcome.id) }).show()
                } else {
                    val text = TextView(host).apply { setText(message) }
                    DiagnosticDialogUi.show(host, R.string.diagnostics, text, listOf(
                        DiagnosticDialogUi.Action(R.string.close) { outcomes.acknowledge(token, outcome.id); true },
                    ), onDismiss = { outcomes.release(token, outcome.id); clearDisplayed(token, outcome.id) })
                }
            }
            synchronized(this) { displayedHostToken = token; displayedOutcomeId = outcome.id; displayedDialog = WeakReference(dialog) }
            // Recheck after the callback: it can dismiss the origin while presenting.
            val stillEligible = synchronized(this) {
                shareAutomatically && hostResumed && currentHostToken == token && originEligible &&
                    callback != null && completionCallback.get() === callback
            }
            if (stillEligible && report != null) {
                val receiver = callback as? DiagnosticShareFailureReceiver
                if (receiver == null) {
                    BrowserDiagnosticResultUi.share(host, report)
                } else if (!BrowserDiagnosticResultUi.tryShare(host, report)) {
                    // The chooser did not start. Do not acknowledge the saved report: retire
                    // only its presentation when the original action can display the failure.
                    val ownsPresentation = synchronized(this) {
                        hostResumed && currentHostToken == token && originEligible &&
                            completionCallback.get() === callback && displayedHostToken == token &&
                            displayedOutcomeId == outcome.id && displayedDialog.get() === dialog
                    }
                    val shown = ownsPresentation && try {
                        receiver.showAutomaticShareFailure()
                    } catch (_: Exception) { false }
                    val stillOwnsPresentation = synchronized(this) {
                        hostResumed && currentHostToken == token && originEligible &&
                            completionCallback.get() === callback && displayedHostToken == token &&
                            displayedOutcomeId == outcome.id && displayedDialog.get() === dialog
                    }
                    if (shown && stillOwnsPresentation) {
                        dialog.dismiss()
                    } else if (stillOwnsPresentation) {
                        // The action's original window has retired. The retained result can
                        // still report this page-wide failure without addressing a stale host.
                        (dialog as? DiagnosticSavedPageFeedback)?.showPageFailure(R.string.settings_logs_action_failed)
                    }
                }
            }
        } catch (_: Exception) {
            // Keep the outcome for a later, live Activity. Do not log exception details.
            outcomes.release(token, outcome.id)
        }
    }

    @androidx.annotation.StringRes
    private fun noReportMessage(status: DiagnosticOutcomeCoordinator.Status): Int = when (status) {
        DiagnosticOutcomeCoordinator.Status.CANCELLED -> R.string.settings_report_cancelled
        DiagnosticOutcomeCoordinator.Status.CLEAR_UNKNOWN -> R.string.settings_capture_clear_retained_unknown
        DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN -> R.string.settings_capture_stop_unknown
        DiagnosticOutcomeCoordinator.Status.CAPTURE_ACTIVE -> R.string.settings_capture_clear_retained_active
        DiagnosticOutcomeCoordinator.Status.CAPTURE_UNAVAILABLE -> R.string.settings_capture_clear_retained_unavailable
        DiagnosticOutcomeCoordinator.Status.CLEAR_FAILED -> R.string.settings_capture_clear_retained_failed
        DiagnosticOutcomeCoordinator.Status.STORAGE_UNAVAILABLE -> R.string.settings_logs_storage_unavailable
        else -> R.string.settings_logs_action_failed
    }

    @Synchronized private fun clearDisplayed(token: Long, id: Long) {
        if (displayedHostToken == token && displayedOutcomeId == id) {
            displayedHostToken = 0L
            displayedOutcomeId = 0L
            displayedDialog.clear()
            displayedInlineRetire = null
        }
    }

    /** Refuses to clear if a capture is running or capture configuration is unknown. */
    internal fun clearRetainedWhenSafe(context: Context) {
        DiagnosticLogs.withCaptureConfiguration {
            val directory = try {
                val files = context.filesDir
                val candidate = File(files, "logs")
                if (Files.isSymbolicLink(candidate.toPath()) || candidate.canonicalFile != File(files.canonicalFile, "logs"))
                    throw CaptureStateUnavailable()
                candidate
            } catch (_: IOException) {
                throw CaptureStateUnavailable()
            } catch (_: SecurityException) {
                throw CaptureStateUnavailable()
            } catch (_: UnsupportedOperationException) {
                throw CaptureStateUnavailable()
            }
            when (RawTraffic.clearRetainedIfDisabled(directory)) {
                RetainedCaptureClearResult.CLEARED -> Unit
                RetainedCaptureClearResult.ACTIVE -> throw CaptureStillActive()
                RetainedCaptureClearResult.UNAVAILABLE -> throw CaptureStateUnavailable()
            }
        }
    }

    internal fun execute(context: Context, action: DiagnosticLogAction,
        clearCapture: () -> Unit = { clearRetainedWhenSafe(context) },
        prepareContent: (Context, String, String, Boolean) -> DiagnosticReportContent = { ctx, name, text, debug ->
            DiagnosticReportContent.prepare(ctx, name, text, debug)
        },
        onSaved: (DiagnosticExportStore.SavedReport) -> Unit = {},
        store: (DiagnosticReportContent, Boolean) -> DiagnosticExportStore.SavedReport = { content, share ->
            if (share) DiagnosticExportStore.saveForSharing(context, content)
            else DiagnosticExportStore.saveWithoutPicker(context, content)
        },
    ): DiagnosticExportStore.SavedReport? {
        if (action == DiagnosticLogAction.RETRY_CLEAR) {
            clearRetainedWhenSafe(context)
            return null
        }
        if (action.stops) {
            RawTraffic.awaitMetadataIdle(250)
            AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.STANDARD)
        }
        if (action == DiagnosticLogAction.STOP) {
            clearCapture()
            return null
        }
        val report = buildString {
            appendLine("TiPlay Android and webpage logs")
            appendLine("--- Previous Java crash ---")
            appendLine(CrashRecord.report(context))
            appendLine("--- Recent process exits ---")
            appendLine(ProcessExitDiagnostics.report(context))
            appendLine(PhoneBrowserLocks.powerSample(context, "export"))
            DiagnosticLogSnapshot.appendTo(this, File(context.filesDir, "logs"),
                level = if (action.stops) DiagnosticLogLevel.DEBUG else DiagnosticLogLevel.STANDARD)
        }
        val name = "TiPlay-${System.currentTimeMillis()}.${if (action.stops) "zip" else "txt"}"
        var saved: DiagnosticExportStore.SavedReport? = null
        try {
            val content = prepareContent(context, name, report, action.stops)
            content.checkedCleanup().use {
                val stored = store(content, action.shares)
                saved = stored
                onSaved(stored)
            }
        } catch (failure: Exception) {
            // Once store returns, an IOException/SecurityException here is staging cleanup:
            // retain both the already saved report and the raw evidence.
            val reportAlreadySaved = saved
            if (reportAlreadySaved != null && (failure is IOException || failure is SecurityException)) {
                throw DiagnosticCleanupAfterExportFailed(reportAlreadySaved, failure)
            }
            throw failure
        }
        val completed = checkNotNull(saved)
        // Preserve capture on a failed write; clear only once a usable saved/share file exists.
        if (action.stops) {
            try { clearCapture() }
            catch (failure: CancellationException) { throw failure }
            catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
            catch (failure: Exception) { throw DiagnosticCleanupAfterExportFailed(completed, failure) }
        }
        return completed
    }
}
