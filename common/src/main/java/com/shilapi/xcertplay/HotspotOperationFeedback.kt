package com.shilapi.xcertplay

import android.app.Activity
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.ShizukuSystem
import com.shilapi.xcertplay.network.ShizukuPermissionResult
import com.shilapi.xcertplay.network.ShizukuPermissionStart
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.network.HotspotAddressVpn
import java.io.Closeable
import java.util.UUID

/** One page's explicit operation survives a card rebuild, but a later click replaces its result. */
internal class HotspotOperationFeedback {
    enum class Target { METHOD, AUTHORIZATION }
    private var generation = 0
    private var target = Target.METHOD
    private var activeTarget: Target? = null
    private var activeOperation: Operation? = null
    private var success = false
    private var message: Int? = null
    private var relatedMethod: HotspotAddressMethod? = null
    private var methodLine: TextView? = null
    private var authorizationLine: TextView? = null
    private var authorizationSink: ((Int?) -> Unit)? = null
    private var owner: Activity? = null
    private var pageCurrent: () -> Boolean = { false }
    private var stopMethodObserver: (() -> Unit)? = null
    private var shizukuRequest: Closeable? = null
    private var shizukuServiceWatcher: Closeable? = null
    private var shizukuPending: Operation? = null
    private var shizukuAvailabilityRevision = 0L
    private var shizukuAvailabilityCheck = false
    private var shizukuAvailabilityRecheck = false
    private var vpnPending: Operation? = null
    private var vpnLauncher: ActivityResultLauncher<Intent>? = null
    val hasMessage get() = message != null
    var onChanged: (() -> Unit)? = null
    fun owns(method: HotspotAddressMethod) = hasMessage && (relatedMethod == null || relatedMethod == method)
    fun ownsAuthorization(method: HotspotAddressMethod) = activeTarget == Target.AUTHORIZATION &&
        (relatedMethod == null || relatedMethod == method)
    fun authorizationSucceeded(method: HotspotAddressMethod) = ownsAuthorization(method) && success
    fun hasIndependentRuntimeFailure(method: HotspotAddressMethod) = when (method) {
        HotspotAddressMethod.VPN -> HotspotAddressVpn.state is HotspotAddressVpn.State.Failed ||
            HotspotAddressVpn.state == HotspotAddressVpn.State.OtherVpn ||
            HotspotAddressVpn.state == HotspotAddressVpn.State.WiredCarPlayVpn ||
            (authorizationSucceeded(method) && (HotspotAddressVpn.state == HotspotAddressVpn.State.Revoked ||
                HotspotAddressVpn.state == HotspotAddressVpn.State.NeedsConsent))
        HotspotAddressMethod.SHIZUKU -> HotspotExtraAddressKeeper.state is HotspotExtraAddressKeeper.State.Failed ||
            HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.Blocked ||
            HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.ShizukuUnavailable
        else -> false
    }
    fun authorizationPending(method: HotspotAddressMethod) = ownsAuthorization(method) &&
        (shizukuPending != null || vpnPending != null)
    fun currentAuthorization(method: HotspotAddressMethod) = activeOperation.takeIf { ownsAuthorization(method) }

    inner class Operation internal constructor(private val token: Int, private val anchor: Target) {
        fun isCurrent() = token == generation
        fun show(value: Int) {
            if (token != generation) return
            target = anchor
            message = value
            success = false
            render()
        }
        fun showSuccess(value: Int) {
            if (token != generation) return
            target = anchor
            message = value
            success = true
            render()
        }
    }

    fun begin(anchor: Target, method: HotspotAddressMethod? = null): Operation {
        retireAuthorizationObservation()
        relatedMethod = method
        activeTarget = anchor
        generation++
        clear()
        return Operation(generation, anchor).also { activeOperation = it }
    }

    fun bind(method: TextView?, authorization: TextView?, onAuthorization: ((Int?) -> Unit)? = null) {
        methodLine = method
        authorizationLine = authorization
        authorizationSink = onAuthorization
        render()
    }

    fun clear() { message = null; success = false; render() }
    fun cancel() { retireAuthorizationObservation(); generation++; activeTarget = null; activeOperation = null; clear() }
    fun cancelAuthorization() { if (activeTarget == Target.AUTHORIZATION) cancel() }
    fun cancelAuthorizationUnless(method: HotspotAddressMethod) {
        if (activeTarget == Target.AUTHORIZATION && relatedMethod != null && relatedMethod != method) cancel()
    }

    /** Lives with the settings page, rather than with the rows that are rebuilt on resume. */
    fun attachPage(activity: Activity, isCurrentPage: () -> Boolean) {
        if (owner != null) return
        owner = activity
        pageCurrent = isCurrentPage
        stopMethodObserver = HotspotExtraAddressSettings.observeMethod(activity.applicationContext) { cancelAuthorization() }
    }

    fun disposePage() {
        val activity = owner ?: return
        owner = null
        pageCurrent = { false }
        stopMethodObserver?.invoke()
        stopMethodObserver = null
        methodLine = null
        authorizationLine = null
        authorizationSink = null
        onChanged = null
        cancel()
    }

    private fun retireAuthorizationObservation() {
        shizukuAvailabilityRevision++
        shizukuAvailabilityCheck = false
        shizukuAvailabilityRecheck = false
        runCatching { shizukuRequest?.close() }
        shizukuRequest = null
        runCatching { shizukuServiceWatcher?.close() }
        shizukuServiceWatcher = null
        shizukuPending = null
        vpnPending = null
        releaseVpnLauncher()
    }

    private fun current(result: Operation, method: HotspotAddressMethod): Boolean {
        val activity = owner ?: return false
        return pageCurrent() && !activity.isDestroyed && !activity.isFinishing && result.isCurrent() &&
            ownsAuthorization(method) && HotspotExtraAddressSettings.method(activity.applicationContext) == method
    }

    /** A separate registry key per launched consent prevents late replies reaching a later attempt. */
    fun startVpnAuthorization(result: Operation?) {
        val activity = owner ?: return
        if (result == null || !current(result, HotspotAddressMethod.VPN)) return
        vpnPending = result
        render()
        val app = activity.applicationContext
        HotspotExtraAddressSettings.sync(app, retry = true)
        if (!current(result, HotspotAddressMethod.VPN) || vpnPending !== result) return
        if (!vpnPermissionRelevant()) { vpnPending = null; render(); return }
        val prepared = runCatching { VpnService.prepare(app) }
        if (prepared.isFailure) { finishVpn(result, R.string.settings_hotspot_vpn_permission_check_failed, false); return }
        val consent = prepared.getOrNull()
        if (consent == null) { finishVpn(result, R.string.vpn_authorization_granted, true); return }
        // Re-evaluate the state if authorization changed while preparing the consent intent.
        if (HotspotAddressVpn.state != HotspotAddressVpn.State.NeedsConsent) {
            HotspotExtraAddressSettings.sync(app, retry = true)
            if (!current(result, HotspotAddressMethod.VPN) || vpnPending !== result) return
            if (HotspotAddressVpn.state != HotspotAddressVpn.State.NeedsConsent) { vpnPending = null; render(); return }
        }
        // Another VPN may have appeared since the first sync; do not knowingly replace it.
        if (HotspotAddressVpn.conflict(app) != HotspotAddressVpn.Conflict.NONE) {
            HotspotExtraAddressSettings.sync(app, retry = true)
            if (current(result, HotspotAddressMethod.VPN) && vpnPending === result) { vpnPending = null; render() }
            return
        }
        val registry = (activity as? ComponentActivity)?.activityResultRegistry
        if (registry == null) { finishVpn(result, R.string.settings_hotspot_vpn_no_consent_screen, false); return }
        val launcher = try {
            registry.register("hotspot-vpn-${UUID.randomUUID()}", ActivityResultContracts.StartActivityForResult()) {
                if (current(result, HotspotAddressMethod.VPN) && vpnPending === result) vpnReturned(result)
            }
        } catch (_: Exception) {
            finishVpn(result, R.string.settings_hotspot_vpn_no_consent_screen, false); return
        }
        vpnLauncher = launcher
        if (!current(result, HotspotAddressMethod.VPN) || vpnPending !== result) {
            runCatching { launcher.unregister() }
            if (vpnLauncher === launcher) vpnLauncher = null
            return
        }
        try { launcher.launch(consent) }
        catch (_: ActivityNotFoundException) { finishVpn(result, R.string.settings_hotspot_vpn_no_consent_screen, false) }
        catch (_: SecurityException) { finishVpn(result, R.string.settings_hotspot_vpn_no_consent_screen, false) }
        catch (_: IllegalStateException) { finishVpn(result, R.string.settings_hotspot_vpn_no_consent_screen, false) }
    }

    private fun vpnPermissionRelevant() = HotspotAddressVpn.state == HotspotAddressVpn.State.NeedsConsent ||
        HotspotAddressVpn.state == HotspotAddressVpn.State.Starting || HotspotAddressVpn.state == HotspotAddressVpn.State.Up ||
        HotspotAddressVpn.state is HotspotAddressVpn.State.Failed

    private fun vpnReturned(result: Operation) {
        val activity = owner ?: return
        val prepared = runCatching { VpnService.prepare(activity.applicationContext) }
        when {
            prepared.isFailure -> finishVpn(result, R.string.settings_hotspot_vpn_permission_check_failed, false)
            prepared.getOrNull() == null -> finishVpn(result, R.string.vpn_authorization_granted, true)
            else -> finishVpn(result, R.string.vpn_authorization_not_granted, false)
        }
    }

    private fun releaseVpnLauncher() {
        val launcher = vpnLauncher ?: return
        vpnLauncher = null
        runCatching { launcher.unregister() }
        // AndroidX removes the launched key only after its result callback returns.
        runCatching { Handler(Looper.getMainLooper()).post { runCatching { launcher.unregister() } } }
    }

    private fun finishVpn(result: Operation, message: Int, granted: Boolean) {
        val activity = owner ?: return
        if (!current(result, HotspotAddressMethod.VPN) || vpnPending !== result) return
        vpnPending = null
        releaseVpnLauncher()
        if (granted) {
            // A newly granted consent still needs its tunnel started; Starting/Up already did so,
            // while Failed must remain visible instead of being retried a second time by one tap.
            when (HotspotAddressVpn.state) {
                HotspotAddressVpn.State.NeedsConsent -> HotspotExtraAddressSettings.sync(activity.applicationContext)
                HotspotAddressVpn.State.Revoked -> HotspotExtraAddressSettings.sync(activity.applicationContext, retry = true)
                else -> Unit
            }
            if (current(result, HotspotAddressMethod.VPN)) result.showSuccess(message)
        } else result.show(message)
    }

    fun startShizukuAuthorization(result: Operation?) {
        val activity = owner ?: return
        if (result == null || !current(result, HotspotAddressMethod.SHIZUKU)) return
        shizukuPending = result
        render()
        Thread({
            val running = runCatching { ShizukuSystem.running() }
            val granted = if (running.getOrNull() == true) runCatching { ShizukuSystem.permissionGranted() } else null
            when {
                running.isFailure || granted?.isFailure == true -> activity.runOnUiThread {
                    finishShizuku(result, R.string.settings_hotspot_shizuku_result_unknown, false)
                }
                running.getOrNull() == false -> activity.runOnUiThread { finishShizuku(result, R.string.settings_hotspot_shizuku_not_running, false) }
                granted?.getOrNull() == true -> {
                    HotspotExtraAddressKeeper.checkNow()
                    activity.runOnUiThread { finishShizuku(result, R.string.hotspot_permission_granted, true) }
                }
                ShizukuSystem.permissionDeniedForGood() -> activity.runOnUiThread {
                    finishShizuku(result, R.string.settings_hotspot_shizuku_denied, false)
                }
                else -> {
                    val start = ShizukuSystem.requestPermissionForOwner { outcome ->
                        activity.runOnUiThread {
                            when (outcome) {
                                ShizukuPermissionResult.GRANTED -> finishShizuku(result, R.string.hotspot_permission_granted, true)
                                ShizukuPermissionResult.DENIED -> finishShizuku(result, R.string.settings_hotspot_shizuku_denied, false)
                                ShizukuPermissionResult.UNKNOWN -> finishShizuku(result, R.string.settings_hotspot_shizuku_result_unknown, false)
                            }
                        }
                    }
                    val watcher = if (start is ShizukuPermissionStart.Started) runCatching {
                        ShizukuSystem.watch {
                            activity.runOnUiThread { reconcileShizukuAvailability(HotspotExtraAddressKeeper.State.ShizukuUnavailable) }
                        }
                    }.getOrNull() else null
                    activity.runOnUiThread {
                        when (start) {
                            is ShizukuPermissionStart.Started -> {
                                if (shizukuPending === result && current(result, HotspotAddressMethod.SHIZUKU)) {
                                    shizukuRequest = start.observation
                                    shizukuServiceWatcher = watcher
                                    if (watcher == null) finishShizuku(result, R.string.settings_hotspot_shizuku_result_unknown, false)
                                    else reconcileShizukuAvailability(HotspotExtraAddressKeeper.State.ShizukuUnavailable)
                                } else {
                                    runCatching { start.observation.close() }
                                    runCatching { watcher?.close() }
                                }
                            }
                            else -> finishShizuku(result, R.string.settings_hotspot_shizuku_request_failed, false)
                        }
                    }
                }
            }
        }, "tiplay-shizuku-authorization-result").start()
    }

    private fun finishShizuku(result: Operation, message: Int?, granted: Boolean) {
        if (shizukuPending !== result || !current(result, HotspotAddressMethod.SHIZUKU)) return
        shizukuPending = null
        runCatching { shizukuRequest?.close() }
        shizukuRequest = null
        runCatching { shizukuServiceWatcher?.close() }
        shizukuServiceWatcher = null
        if (message != null) {
            if (granted) result.showSuccess(message) else result.show(message)
        } else render()
    }

    /** A keeper state is only a reason to recheck Shizuku, never a permission-denial result. */
    fun reconcileShizukuAvailability(state: HotspotExtraAddressKeeper.State) {
        val activity = owner ?: return
        val result = currentAuthorization(HotspotAddressMethod.SHIZUKU) ?: return
        val waitingForService = state == HotspotExtraAddressKeeper.State.ShizukuUnavailable && shizukuPending === result
        val serviceMayHaveReturned = state == HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded &&
            message == R.string.settings_hotspot_shizuku_not_running
        if (shizukuAvailabilityCheck) {
            if (shizukuPending === result || message == R.string.settings_hotspot_shizuku_not_running)
                shizukuAvailabilityRecheck = true
            return
        }
        if (!waitingForService && !serviceMayHaveReturned) return
        shizukuAvailabilityCheck = true
        val revision = ++shizukuAvailabilityRevision
        Thread({
            val query = runCatching { ShizukuSystem.running() }
            activity.runOnUiThread {
                if (revision != shizukuAvailabilityRevision) return@runOnUiThread
                shizukuAvailabilityCheck = false
                if (shizukuAvailabilityRecheck) {
                    shizukuAvailabilityRecheck = false
                    reconcileShizukuAvailability(if (shizukuPending === result)
                        HotspotExtraAddressKeeper.State.ShizukuUnavailable else HotspotExtraAddressKeeper.state)
                    return@runOnUiThread
                }
                if (query.isFailure) return@runOnUiThread
                val running = query.getOrThrow()
                if (!current(result, HotspotAddressMethod.SHIZUKU)) return@runOnUiThread
                if (waitingForService && !running && shizukuPending === result)
                    finishShizuku(result, R.string.settings_hotspot_shizuku_not_running, false)
                else if (serviceMayHaveReturned && running && message == R.string.settings_hotspot_shizuku_not_running)
                    cancelAuthorization()
            }
        }, "tiplay-shizuku-availability-check").start()
    }

    private fun render() {
        val selected = if (target == Target.METHOD) methodLine else authorizationLine ?: methodLine
        for (line in listOfNotNull(methodLine, authorizationLine)) {
            val value = message.takeIf { line === selected }
            line.text = value?.let(line.context::getString).orEmpty()
            line.visibility = if (value == null) View.GONE else View.VISIBLE
            (line.parent as? LinearLayout)?.let { BrowserNativeSettingsUi(line.context).normalizeSpacing(it) }
        }
        authorizationSink?.invoke(message.takeIf { target == Target.AUTHORIZATION })
        onChanged?.invoke()
    }
}
