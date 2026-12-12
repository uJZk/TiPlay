package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.Button
import android.widget.Toast
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CancellationException

/** Closing the window leaves any unfinished capture intact. */
internal class DiagnosticLogDialog(
    private val activity: Activity,
    private val changed: () -> Unit = {},
    private val perform: (DiagnosticLogAction) -> Unit = { DiagnosticLogActions.perform(activity, it, changed) },
    private val prepareShare: (DiagnosticLogAction, (Result<DiagnosticExportStore.SavedReport?>) -> Unit) -> Boolean =
        { action, completed -> DiagnosticLogActions.tryPerform(activity, action, changed, completed) },
    private val shareAgain: (DiagnosticExportStore.SavedReport) -> Unit = { BrowserDiagnosticResultUi.launchShare(activity, it) },
    private val performRetry: () -> Boolean = {
        DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.RETRY_CLEAR, changed)
    },
    private val prepareClear: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit) -> Boolean = { completed ->
        DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.RETRY_CLEAR, changed, completed)
    },
) {
    companion object {
        private var restartPromptClaimed = false
        fun captureStartedInForeground() { restartPromptClaimed = true }
        fun claimRestartPrompt(): Boolean {
            if (restartPromptClaimed || !RawTraffic.enabled) return false
            restartPromptClaimed = true
            return true
        }
    }
    private var dialog: AlertDialog? = null
    private var phoneDialog: A2uiDiagnosticLogDialog? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var sharedReport: DiagnosticExportStore.SavedReport? = null
    private var preparingShare = false
    // Keep the completion alive while this dialog is visible; the worker retains it only weakly.
    private var shareCompletion: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null
    private var clearCompletion: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null
    private var dialogEpoch = 0L
    private var phoneShareAttempt: Any? = null
    private var phoneClearAttempt: Any? = null
    private val update = object : Runnable {
        override fun run() {
            if (dialog?.isShowing != true && phoneDialog?.isShowing != true || activity.isDestroyed) return
            val seconds = ((System.currentTimeMillis() - RawTraffic.startedAtMillis) / 1000).coerceAtLeast(0)
            val text = activity.getString(R.string.settings_capture_progress, seconds / 60, seconds % 60,
                RawTraffic.compressedBytes / 1024) + "\n" +
                activity.getString(if ((RawTraffic.integrity()["failures"] as? Number)?.toLong() == 0L)
                    R.string.settings_capture_background_hint else R.string.settings_capture_storage_failed)
            phoneDialog?.setStatus(text) ?: run { status.text = text }
            handler.postDelayed(this, 1000)
        }
    }
    fun show() {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true ||
            phoneDialog?.isShowing == true || DiagnosticLogActions.busy) return
        if (DiagnosticLogActions.presentPending(activity)) return
        val epoch = ++dialogEpoch
        sharedReport = null
        preparingShare = false
        val debug = RawTraffic.enabled
        if (debug) restartPromptClaimed = true
        if (AirPlayPersistence.isPhoneBrowserMode(activity)) {
            showPhone(epoch, debug)
            return
        }
        val ui = TiPlayNativeUi(activity)
        status = TextView(activity).apply {
            val padding = ui.dp(24)
            setPadding(padding, padding, padding, padding)
            if (!debug) setText(R.string.settings_standard_log_description)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
        }
        if (debug) content.addView(ui.label(activity.getString(R.string.settings_debug_mode_description)).apply {
            setPadding(ui.dp(24), 0, ui.dp(24), ui.dp(16))
        })
        else {
            content.addView(ui.label(activity.getString(R.string.settings_capture_clear_retained_description)).apply {
                setPadding(ui.dp(24), 0, ui.dp(24), ui.dp(16))
            })
            content.addView(Button(activity).apply {
                setText(R.string.settings_capture_clear_retained)
                isAllCaps = false
                minHeight = ui.dp(48)
                setOnClickListener {
                    if (dialog?.isShowing == true) {
                        if (performRetry()) dialog?.dismiss()
                        else Toast.makeText(activity, R.string.settings_capture_clear_retained_busy, Toast.LENGTH_SHORT).show()
                    }
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val actions = if (debug) listOf(
            R.string.settings_capture_stop_export to DiagnosticLogAction.STOP_EXPORT,
            R.string.settings_capture_stop_share to DiagnosticLogAction.STOP_SHARE,
            R.string.close to null,
        ) else listOf(
            R.string.save to DiagnosticLogAction.SAVE,
            R.string.share to DiagnosticLogAction.SHARE,
            R.string.close to null,
        )
        dialog = DiagnosticDialogUi.show(activity, R.string.settings_view_logs, content,
            actions.map { (title, selected) ->
                DiagnosticDialogUi.Action(title) {
                    when {
                        selected == null -> true
                        selected.shares -> {
                            val saved = sharedReport
                            if (saved != null) {
                                try { shareAgain(saved) } catch (_: Throwable) {
                                    Toast.makeText(activity, R.string.settings_logs_action_failed, Toast.LENGTH_LONG).show()
                                }
                            }
                            else if (!preparingShare && !DiagnosticLogActions.busy) {
                                preparingShare = true
                                lateinit var completion: (Result<DiagnosticExportStore.SavedReport?>) -> Unit
                                completion = completion@{ result ->
                                    if (dialogEpoch != epoch || shareCompletion !== completion) return@completion
                                    shareCompletion = null
                                    preparingShare = false
                                    val cleanupFailure = result.exceptionOrNull()
                                    val cleanupReport = when (cleanupFailure) {
                                        is DiagnosticCleanupAfterExportFailed -> cleanupFailure.report
                                        is DiagnosticRecoveredCleanupFailure -> cleanupFailure.report
                                        else -> null
                                    }
                                    (result.getOrNull() ?: cleanupReport)?.let { report ->
                                        sharedReport = report
                                        if (dialog?.isShowing == true) {
                                            handler.removeCallbacks(update)
                                            status.setText(if (cleanupReport == null) R.string.diagnostic_report_saved else R.string.settings_report_cleanup_failed)
                                            dialog?.window?.decorView?.findViewWithTag<Button>(title)
                                                ?.setText(R.string.settings_report_share_again)
                                            if (debug) dialog?.window?.decorView
                                                ?.findViewWithTag<Button>(R.string.settings_capture_stop_export)?.isEnabled = false
                                        }
                                    }
                                }
                                shareCompletion = completion
                                try {
                                    if (!prepareShare(selected, completion) && shareCompletion === completion) {
                                        shareCompletion = null
                                        preparingShare = false
                                    }
                                } catch (error: Throwable) {
                                    if (shareCompletion === completion) {
                                        shareCompletion = null
                                        preparingShare = false
                                    }
                                    throw error
                                }
                            }
                            false
                        }
                        else -> { perform(selected); true }
                    }
                }
            }, onDismiss = {
                // A prior window can deliver its dismissal after a newer one has opened.
                if (dialogEpoch == epoch) {
                    dialogEpoch++
                    shareCompletion?.let(DiagnosticLogActions::discardShareCallback)
                    shareCompletion = null
                    preparingShare = false
                    handler.removeCallbacks(update)
                }
            })
        if (debug) handler.post(update)
    }

    private fun showPhone(epoch: Long, debug: Boolean) {
        lateinit var presentation: A2uiDiagnosticLogDialog
        var clearBusyRegistration: java.io.Closeable? = null
        var clearAcceptedAttempt: Any? = null
        var clearBusyAttempt: Any? = null
        var exportAcceptedAttempt: Any? = null
        var exportBusyAttempt: Any? = null
        fun current(): Boolean = dialogEpoch == epoch && phoneDialog === presentation &&
            presentation.isShowing && !activity.isFinishing && !activity.isDestroyed
        presentation = A2uiDiagnosticLogDialog(activity, debug, onAction = { selected ->
            when {
                selected == null -> true
                selected == DiagnosticLogAction.RETRY_CLEAR -> {
                    if (current() && phoneClearAttempt == null) {
                        val attempt = Any()
                        phoneClearAttempt = attempt
                        clearAcceptedAttempt = null
                        clearBusyAttempt = null
                        presentation.setClearing(true)
                        val completion = object : (Result<DiagnosticExportStore.SavedReport?>) -> Unit,
                            DiagnosticClearSuccessReceiver, DiagnosticShareFailureReceiver {
                            private var canPresent = false
                            private var canPresentFailure = false

                            override fun invoke(result: Result<DiagnosticExportStore.SavedReport?>) {
                                if (!current() || phoneClearAttempt !== attempt || clearCompletion !== this) return
                                presentation.setClearing(false)
                                canPresent = result.isSuccess
                                canPresentFailure = result.isFailure
                                clearCompletion = null
                                phoneClearAttempt = null
                                clearAcceptedAttempt = null
                                clearBusyAttempt = null
                            }

                            override fun showClearSuccess(): Boolean {
                                if (!canPresent || !current()) return false
                                canPresent = false
                                return presentation.presentClearSuccess()
                            }

                            override fun showAutomaticShareFailure() = false

                            override fun presentNoReportFailure(message: Int, outcomeId: Long,
                                acknowledge: () -> Unit, release: () -> Unit): android.app.Dialog? {
                                if (!canPresentFailure || !current()) return null
                                return presentation.presentNoReportFailure(selected, message, outcomeId, acknowledge, release)
                            }

                            override fun retireNoReportFailure(outcomeId: Long) {
                                presentation.retireNoReportFailure(outcomeId)
                            }
                        }
                        clearCompletion = completion
                        try {
                            val accepted = prepareClear(completion)
                            if (accepted && phoneClearAttempt === attempt) clearAcceptedAttempt = attempt
                            else if (!accepted && clearCompletion === completion) {
                                clearCompletion = null
                                phoneClearAttempt = null
                                presentation.setClearing(false)
                                presentation.setFeedback(selected, R.string.settings_capture_clear_retained_busy)
                            }
                        } catch (failure: Throwable) {
                            if (clearCompletion === completion) {
                                clearCompletion = null
                                phoneClearAttempt = null
                                presentation.setClearing(false)
                            }
                            throw failure
                        }
                    }
                    false
                }
                selected.shares || selected == DiagnosticLogAction.SAVE || selected == DiagnosticLogAction.STOP_EXPORT -> {
                    val exportOnly = !selected.shares
                    val saved = if (selected.shares) sharedReport else null
                    if (saved != null && current()) {
                        val attempt = Any()
                        phoneShareAttempt = attempt
                        try {
                            shareAgain(saved)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw interrupted
                        } catch (_: RuntimeException) {
                            if (current() && phoneShareAttempt === attempt)
                                presentation.setFeedback(selected, R.string.settings_logs_action_failed)
                        }
                    } else if (current() && !preparingShare && !DiagnosticLogActions.busy) {
                        preparingShare = true
                        if (exportOnly) presentation.setClearing(true) else presentation.setBusy(true)
                        val attempt = Any()
                        phoneShareAttempt = attempt
                        exportAcceptedAttempt = null
                        exportBusyAttempt = null
                        val completion = object : (Result<DiagnosticExportStore.SavedReport?>) -> Unit,
                            DiagnosticShareFailureReceiver {
                            override fun invoke(result: Result<DiagnosticExportStore.SavedReport?>) {
                                if (dialogEpoch != epoch || shareCompletion !== this || phoneShareAttempt !== attempt) return
                                shareCompletion = null
                                preparingShare = false
                                exportAcceptedAttempt = null
                                exportBusyAttempt = null
                                if (exportOnly) presentation.setClearing(false) else presentation.setBusy(false)
                                val failure = result.exceptionOrNull()
                                val cleanupReport = when (failure) {
                                    is DiagnosticCleanupAfterExportFailed -> failure.report
                                    is DiagnosticRecoveredCleanupFailure -> failure.report
                                    else -> null
                                }
                                (result.getOrNull() ?: cleanupReport)?.let { report ->
                                    if (!exportOnly) {
                                        sharedReport = report
                                        if (current()) {
                                            handler.removeCallbacks(update)
                                            presentation.setStatus(activity.getString(R.string.diagnostic_report_saved))
                                            presentation.setShareReady(true, cleanupReport != null)
                                        }
                                    }
                                }
                            }

                            override fun showAutomaticShareFailure(): Boolean {
                                if (!current() || phoneShareAttempt !== attempt || sharedReport == null) return false
                                presentation.setFeedback(selected, R.string.settings_logs_action_failed)
                                return true
                            }

                            override fun presentNoReportFailure(message: Int, outcomeId: Long,
                                acknowledge: () -> Unit, release: () -> Unit): android.app.Dialog? {
                                if (!current() || phoneShareAttempt !== attempt || (!exportOnly && sharedReport != null)) return null
                                return presentation.presentNoReportFailure(selected, message, outcomeId, acknowledge, release)
                            }

                            override fun retireNoReportFailure(outcomeId: Long) {
                                presentation.retireNoReportFailure(outcomeId)
                            }

                            override fun retireExportSourceForSavedReport() {
                                if (exportOnly && current() && phoneShareAttempt === attempt) presentation.dismiss()
                            }
                        }
                        shareCompletion = completion
                        try {
                            val accepted = prepareShare(selected, completion)
                            if (exportOnly && accepted && shareCompletion === completion) exportAcceptedAttempt = attempt
                            if (!accepted && shareCompletion === completion) {
                                shareCompletion = null
                                phoneShareAttempt = null
                                preparingShare = false
                                if (exportOnly) presentation.setClearing(false) else presentation.setBusy(false)
                                presentation.setFeedback(selected, R.string.settings_capture_clear_retained_busy)
                            }
                        } catch (error: Throwable) {
                            if (shareCompletion === completion) {
                                shareCompletion = null
                                phoneShareAttempt = null
                                preparingShare = false
                                if (exportOnly) presentation.setClearing(false) else presentation.setBusy(false)
                            }
                            throw error
                        }
                    } else if (current() && !preparingShare && DiagnosticLogActions.busy) {
                        presentation.setFeedback(selected, R.string.settings_capture_clear_retained_busy)
                    }
                    false
                }
                else -> { perform(selected); true }
            }
        }, onDismissed = {
            if (phoneDialog === presentation) phoneDialog = null
            clearBusyRegistration?.close()
            clearBusyRegistration = null
            if (dialogEpoch == epoch) {
                dialogEpoch++
                phoneShareAttempt = null
                phoneClearAttempt = null
                shareCompletion?.let(DiagnosticLogActions::discardShareCallback)
                clearCompletion?.let(DiagnosticLogActions::discardShareCallback)
                shareCompletion = null
                clearCompletion = null
                preparingShare = false
                handler.removeCallbacks(update)
            }
        })
        phoneDialog = presentation
        try { presentation.show() } catch (failure: Throwable) {
            if (phoneDialog === presentation) phoneDialog = null
            throw failure
        }
        clearBusyRegistration = DiagnosticLogActions.observeBusy { busy ->
            val exportAttempt = phoneShareAttempt
            if (exportAttempt != null && exportAcceptedAttempt === exportAttempt && current()) {
                if (busy) exportBusyAttempt = exportAttempt
                else if (exportBusyAttempt === exportAttempt) {
                    // A different resumed host owns the retained result now.
                    val stale = shareCompletion
                    shareCompletion = null
                    phoneShareAttempt = null
                    preparingShare = false
                    exportAcceptedAttempt = null
                    exportBusyAttempt = null
                    presentation.setClearing(false)
                    stale?.let(DiagnosticLogActions::discardShareCallback)
                }
            }
            val attempt = phoneClearAttempt
            if (attempt != null && clearAcceptedAttempt === attempt && current()) {
                if (busy) clearBusyAttempt = attempt
                else if (clearBusyAttempt === attempt) {
                    // A different resumed host may have consumed the retained result.
                    // Retire only this window's local busy state; never cancel or ACK it.
                    val stale = clearCompletion
                    clearCompletion = null
                    phoneClearAttempt = null
                    clearAcceptedAttempt = null
                    clearBusyAttempt = null
                    presentation.setClearing(false)
                    stale?.let(DiagnosticLogActions::discardShareCallback)
                }
            }
        }
        if (debug) handler.post(update)
    }

    fun close() {
        dialogEpoch++
        phoneShareAttempt = null
        phoneClearAttempt = null
        shareCompletion?.let(DiagnosticLogActions::discardShareCallback)
        clearCompletion?.let(DiagnosticLogActions::discardShareCallback)
        shareCompletion = null
        clearCompletion = null
        preparingShare = false
        val old = dialog
        dialog = null
        old?.dismiss()
        val oldPhone = phoneDialog
        phoneDialog = null
        oldPhone?.dismiss()
        handler.removeCallbacks(update)
    }
}
