package com.shilapi.xcertplay

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CancellationException

/** A page owns the local-network row; Android's request belongs to the activity gate. */
internal class BrowserLocalNetworkPermission(
    private val activity: Activity,
    private val runtimeGate: FirstUseRuntimePermissionGate,
    private val launchRuntime: (FirstUseRuntimePermissionGate.Ticket, Array<String>) -> Unit,
    private val settingsBusy: () -> Boolean,
    private val acquireSettings: (Any, (Boolean) -> Unit) -> Boolean,
    private val releaseSettings: (Any) -> Unit,
    private val launchSettings: (Intent, () -> Unit) -> Unit,
    private val pageCurrent: () -> Boolean,
    private val refreshPage: () -> Unit,
    private val readState: () -> LocalNetworkPermission.State = { LocalNetworkPermission.state(activity) },
    private val readHistory: () -> LocalNetworkPermission.RequestedHistory = { LocalNetworkPermission.requestedHistory(activity) },
    private val markRequested: () -> Unit = { LocalNetworkPermission.markRequested(activity) },
    private val showRationale: () -> Boolean = { activity.shouldShowRequestPermissionRationale(LocalNetworkPermission.PERMISSION) },
) {
    private class SettingsTicket(val before: LocalNetworkPermission.State, val pageGeneration: Long,
        val fromRecoveryButton: Boolean) {
        var lostFocus = false
    }

    private val runtimeOwner = Any()
    private var runtimeTicket: FirstUseRuntimePermissionGate.Ticket? = null
    private var settingsTicket: SettingsTicket? = null
    private var disposed = false
    private var pageGeneration = 0L
    private var uncertainOutcome = false
    private var pendingSettingsResult: Pair<LocalNetworkPermission.State, Int>? = null
    private var observer: ViewTreeObserver? = null
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val focusObserver = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) deliverSettingsResult()
    }
    private val preDrawObserver = ViewTreeObserver.OnPreDrawListener { deliverSettingsResult(); true }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) deliverSettingsResult()
        else if (event == Lifecycle.Event.ON_DESTROY) dispose()
    }
    private lateinit var control: A2uiLocationPermissionView
    private lateinit var recoverySettings: A2uiLocalActionButtonView
    val view: View

    init {
        control = A2uiLocationPermissionView(activity, readSnapshot = ::snapshot,
            onAction = { intent -> if (control.currentAction() && current()) authorize(intent) },
            onStale = ::refresh,
            labelResource = R.string.settings_permission_local_network,
            surfaceId = "browser-local-network-permission",
            eventName = "request_browser_local_network_permission",
            actionTag = "browser-local-network-action",
            resultTag = "browser-local-network-result")
        recoverySettings = A2uiLocalActionButtonView(activity, LocalSettingsAction.LOCAL_NETWORK_SETTINGS,
            onAction = { openSettings(fromRecoveryButton = true) },
            buttonTag = "browser-local-network-settings-action",
            feedbackTag = "browser-local-network-settings-result")
        recoverySettings.setVisible(false)
        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(control.view, LinearLayout.LayoutParams(-1, -2))
            addView(recoverySettings.view, LinearLayout.LayoutParams(-1, -2))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    removeObserver()
                    v.viewTreeObserver.also { current ->
                        observer = current
                        current.addOnWindowFocusChangeListener(focusObserver)
                        current.addOnPreDrawListener(preDrawObserver)
                    }
                    lifecycle?.addObserver(lifecycleObserver)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    lifecycle?.removeObserver(lifecycleObserver)
                    removeObserver()
                }
            })
        }
    }

    /** A granted row stays present so the initiating button can own its result. */
    fun shouldShow(): Boolean = !disposed && readState() != LocalNetworkPermission.State.NOT_NEEDED

    fun refresh() { if (!disposed) control.refresh() }

    /** Recreated Activity: report actual current state, not the result of an old request. */
    fun reportCurrentState() {
        if (!current()) return
        if (readState() == LocalNetworkPermission.State.DENIED) {
            uncertainOutcome = true
            recoverySettings.setVisible(true)
            control.refresh()
            control.reportPermissionMessage(R.string.settings_local_network_unknown)
        } else {
            uncertainOutcome = false
            recoverySettings.setVisible(false)
            control.refresh()
            control.reportPermissionResult()
        }
    }

    private fun current(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed && pageCurrent()

    private fun snapshot(): SinglePermissionSnapshot {
        val state = readState()
        val permission = LocalNetworkPermission.PERMISSION
        return SinglePermissionSnapshot(state != LocalNetworkPermission.State.NOT_NEEDED,
            BrowserPermissionsPage.RuntimePermissionState(permission,
                state == LocalNetworkPermission.State.GRANTED,
                if (uncertainOutcome) false else readHistory().value,
                showRationale()))
    }

    private fun authorize(intent: LocationPermissionIntent) {
        if (runtimeGate.busy || settingsBusy() || settingsTicket != null) {
            control.showBusy()
            return
        }
        when (intent) {
            LocationPermissionIntent.REQUEST -> requestRuntime()
            LocationPermissionIntent.SETTINGS -> openSettings()
        }
    }

    private fun requestRuntime() {
        val permission = LocalNetworkPermission.PERMISSION
        val ticket = runtimeGate.acquire(runtimeOwner, listOf(permission)) ?: run {
            control.showBusy()
            return
        }
        runtimeTicket = ticket
        try {
            launchRuntime(ticket, arrayOf(permission))
        } catch (failure: Exception) {
            // A synchronous callback may already have consumed the ticket.
            val owned = runtimeGate.cancel(ticket)
            if (owned && runtimeTicket === ticket) runtimeTicket = null
            if (failure is CancellationException) throw failure
            if (owned && current()) control.showRequestFailure()
        }
    }

    /** Called only after the activity has consumed the shared gate result. */
    fun runtimeResult(completion: FirstUseRuntimePermissionGate.Completion): Boolean {
        val ticket = runtimeTicket ?: return false
        if (completion.ticket !== ticket || ticket.owner !== runtimeOwner) return false
        runtimeTicket = null
        if (completion.outcome == FirstUseRuntimePermissionGate.Outcome.MATCHED) {
            uncertainOutcome = false
            recoverySettings.setVisible(false)
        }
        // Record only an actual, matching Android result. Busy, canceled and failed launches
        // never roll back another Activity's same-value history write.
        if (completion.outcome == FirstUseRuntimePermissionGate.Outcome.MATCHED) {
            try { markRequested() } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (current()) control.reportPermissionFailure()
                return true
            }
        }
        if (!current()) return true
        control.refresh()
        when (completion.outcome) {
            FirstUseRuntimePermissionGate.Outcome.MATCHED -> control.reportPermissionResult()
            FirstUseRuntimePermissionGate.Outcome.CANCELLED -> control.reportPermissionCanceled()
            FirstUseRuntimePermissionGate.Outcome.MISMATCH -> control.reportPermissionFailure()
        }
        return true
    }

    private fun openSettings(fromRecoveryButton: Boolean = false) {
        if (fromRecoveryButton) {
            pendingSettingsResult = null
            control.clearReportedResult()
        }
        val ticket = SettingsTicket(readState(), pageGeneration, fromRecoveryButton)
        if (!acquireSettings(ticket, ::settingsFocusChanged)) {
            if (fromRecoveryButton) recoverySettings.showFeedback(R.string.first_use_permission_busy)
            else control.showBusy()
            return
        }
        settingsTicket = ticket
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null))
            launchSettings(intent) { finishSettings(ticket) }
        } catch (failure: Exception) {
            val owned = settingsTicket === ticket
            if (owned) {
                settingsTicket = null
                releaseSettings(ticket)
            }
            if (failure is CancellationException) throw failure
            if (owned && current()) {
                if (fromRecoveryButton) recoverySettings.showFeedback(R.string.settings_system_settings_unavailable)
                else control.showSettingsFailure()
            }
        }
    }

    /** A split-screen settings window may remain open; require a real focus round trip. */
    fun settingsFocusChanged(hasFocus: Boolean) {
        val ticket = settingsTicket ?: return
        if (!hasFocus) ticket.lostFocus = true
        else if (ticket.lostFocus) finishSettings(ticket)
    }

    private fun finishSettings(ticket: SettingsTicket) {
        if (settingsTicket !== ticket) return
        settingsTicket = null
        releaseSettings(ticket)
        if (ticket.pageGeneration != pageGeneration || !current()) return
        val after = readState()
        if (after == LocalNetworkPermission.State.GRANTED) uncertainOutcome = false
        refreshPage()
        control.refresh()
        if (after != LocalNetworkPermission.State.NOT_NEEDED && after != ticket.before) {
            if (ticket.fromRecoveryButton) {
                val message = if (after == LocalNetworkPermission.State.GRANTED) R.string.hotspot_permission_granted
                    else R.string.first_use_permission_not_granted
                pendingSettingsResult = after to message
                deliverSettingsResult()
            } else control.reportPermissionResult()
        } else if (ticket.fromRecoveryButton && uncertainOutcome && after == LocalNetworkPermission.State.DENIED) {
            // No change in settings: keep the neutral result under the button that opened it.
            pendingSettingsResult = after to R.string.settings_local_network_unknown
            deliverSettingsResult()
        }
    }

    private fun deliverSettingsResult() {
        val pending = pendingSettingsResult ?: return
        if (!current() || readState() != pending.first) { pendingSettingsResult = null; return }
        if (!activity.hasWindowFocus() || lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != true) return
        if (recoverySettings.showPersistentFeedbackWithoutReveal(pending.second) && pendingSettingsResult == pending) {
            pendingSettingsResult = null
        }
    }

    private fun removeObserver() {
        observer?.takeIf { it.isAlive }?.let { previous ->
            previous.removeOnWindowFocusChangeListener(focusObserver)
            previous.removeOnPreDrawListener(preDrawObserver)
        }
        observer = null
    }

    /** Retire presentation on actual page exit; the runtime gate still waits for Android. */
    fun retire() {
        runtimeTicket = null
        // Android may still own the settings trip even though this page left.
        // Its result/focus callback releases the host lock without reviving UI.
        pageGeneration++
        uncertainOutcome = false
        pendingSettingsResult = null
        recoverySettings.setVisible(false)
        control.retire()
    }

    fun dispose() {
        if (disposed) return
        retire()
        disposed = true
        lifecycle?.removeObserver(lifecycleObserver)
        removeObserver()
        recoverySettings.dispose()
        control.dispose()
    }
}
