package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R

/** Permission rows report Android's current state; grants never come from a cached UI preference. */
internal class BrowserPermissionsPage(
    private val activity: Activity,
    private val parent: LinearLayout,
    private val openSettings: (Intent) -> Unit = { activity.startActivity(it) },
    private val openAppPermissionSettings: (Intent, () -> Unit) -> Unit = { intent, _ -> openSettings(intent) },
    private val onAppPermissionSettingsReturned: (Boolean) -> Unit = {},
    private val batteryProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val bluetoothProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val notificationProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val notificationDispatchObserved: () -> Unit = {},
    private val locationProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val nearbyProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val runtimeGate: FirstUseRuntimePermissionGate = FirstUseRuntimePermissionGate(),
    private val onPrimaryResultFailure: () -> Unit = {},
    private val onPrimaryResultCanceled: () -> Unit = {},
    private val onRuntimeRequestDispatched: () -> Unit = {},
    private val request: (Array<String>) -> Unit,
) {
    private data class Row(val button: View, val granted: () -> Boolean, val update: (Boolean) -> Unit)
    private data class RuntimeGroup(val permissions: () -> List<String>, val enabled: () -> Boolean)
    internal data class RuntimePermissionState(val permission: String, val granted: Boolean,
        val requested: Boolean, val rationale: Boolean)
    internal data class RuntimeGroupState(val enabled: Boolean, val permissions: List<RuntimePermissionState>)
    private enum class PermissionRowOrigin { LOCATION, NEARBY, PRIMARY, NOTIFICATION, BLUETOOTH, MICROPHONE, LOCAL }
    private data class PendingRuntimeRequest(val origin: PermissionRowOrigin,
        val ticket: FirstUseRuntimePermissionGate.Ticket, val rowPermissions: List<String>)
    private val runtimeOwner = Any()
    private val pageAttachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            // Retire only the row presentation; Android may still owe the activity a result.
            pendingRuntimeRequest = null
            permissionSettings = null
        }
    }
    private val runtimeGroups = mutableListOf<RuntimeGroup>()
    private var bluetoothView: View? = null
    private var nearbyView: View? = null
    private var microphoneView: View? = null
    private var locationViews: List<View> = emptyList()
    private var locationControl: A2uiLocationPermissionView? = null
    private var nearbyControl: A2uiNearbyPermissionView? = null
    private var pendingRuntimeRequest: PendingRuntimeRequest? = null
    private val singlePermissionControls = mutableMapOf<PermissionRowOrigin, A2uiLocationPermissionView>()
    private data class PendingPermissionSettings(
        val origin: PermissionRowOrigin, val before: List<Pair<String, Boolean>>,
        var lostFocus: Boolean = false,
    )
    private var permissionSettings: PendingPermissionSettings? = null
    private data class PendingBatterySettings(val before: Boolean)
    private var pendingBatterySettings: PendingBatterySettings? = null
    private data class PendingBluetoothSettings(val before: Boolean?)
    private var pendingBluetoothSettings: PendingBluetoothSettings? = null
    private val rows = mutableListOf<Row>()
    private lateinit var batteryControl: A2uiVpnAuthorizationView
    private lateinit var bluetoothControl: A2uiVpnAuthorizationView
    private var notificationControl: A2uiNotificationPermissionView? = null
    private var bluetoothSettingsFailed = false
    private var lastBluetoothGranted: Boolean? = null
    private val requested = activity.getSharedPreferences("tiplay_permission_requests", Activity.MODE_PRIVATE)
    private fun granted(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothEnabled(): Boolean? {
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) return null
        return runCatching { activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull()
    }

    private fun bluetoothGranted() = !BrowserPermissionStatus.needsNearbyDevices(activity) ||
        runCatching { activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)

    init {
        parent.addOnAttachStateChangeListener(pageAttachment)
        fun permission(label: Int, permissions: () -> List<String>, enabled: () -> Boolean = { true }) {
            runtimeGroups += RuntimeGroup(permissions, enabled)
            val origin = when (label) {
                R.string.settings_permission_microphone -> PermissionRowOrigin.MICROPHONE
                R.string.settings_permission_local_network -> PermissionRowOrigin.LOCAL
                else -> error("Unsupported first-use permission row")
            }
            val key = if (origin == PermissionRowOrigin.MICROPHONE) "microphone" else "local-network"
            lateinit var control: A2uiLocationPermissionView
            control = A2uiLocationPermissionView(activity, readSnapshot = {
                val permission = permissions().single()
                SinglePermissionSnapshot(enabled(), RuntimePermissionState(permission, granted(permission),
                    requested.getBoolean(permission, false), activity.shouldShowRequestPermissionRationale(permission)))
            }, onAction = {
                if (control.currentAction()) {
                    authorize(permissions(), stillCurrent = control::currentAction,
                        origin = origin, onBusy = control::showBusy,
                        onRequestFailure = control::reportPermissionFailure,
                        onSettingsFailure = control::showSettingsFailure)
                    refresh()
                }
            }, onStale = ::refresh,
                labelResource = label, surfaceId = "onboarding-$key", eventName = "request_${key.replace('-', '_')}_permission",
                actionTag = "onboarding-$key-action", resultTag = "$key-permission-result")
            singlePermissionControls[origin] = control
            val row = control.view.apply { tag = "${key.replace('-', '_')}_permission_row" }
            parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = TiPlayNativeUi(activity).dp(8) })
            rows += Row(row, { !enabled() || permissions().all(::granted) }) { control.refresh() }
        }
        bluetoothControl = A2uiVpnAuthorizationView(activity,
            canInvoke = { BrowserPermissionStatus.needsNearbyDevices(activity) }, request = {
                bluetoothControl.clearError()
                bluetoothSettingsFailed = false
                pendingBluetoothSettings = null
                if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                    authorize(listOf(Manifest.permission.BLUETOOTH_CONNECT), origin = PermissionRowOrigin.BLUETOOTH,
                        onBusy = bluetoothControl::showBusy, onRequestFailure = bluetoothControl::showRequestFailure,
                        onSettingsFailure = { bluetoothSettingsFailure() })
                } else {
                    val pending = PendingBluetoothSettings(bluetoothEnabled())
                    pendingBluetoothSettings = pending
                    val opened = runCatching { openSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }.isSuccess
                    // A synchronous lifecycle callback may already have consumed this ticket.
                    if (!opened && pendingBluetoothSettings === pending) {
                        pendingBluetoothSettings = null
                        if (!runCatching { openSettings(Intent(Settings.ACTION_SETTINGS)) }.isSuccess) {
                            bluetoothSettingsFailure()
                        }
                    }
                }
                refresh()
            }, processorFactory = bluetoothProcessorFactory,
            labelResource = R.string.settings_permission_bluetooth,
            errorResource = R.string.settings_system_settings_unavailable,
            surfaceId = "onboarding-bluetooth", eventName = "open_bluetooth_settings",
            errorTag = "bluetooth-settings-error", clearErrorWhenGranted = false)
        bluetoothView = bluetoothControl.view.apply { tag = "bluetooth_permission_row" }
        parent.addView(bluetoothControl.view, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = TiPlayNativeUi(activity).dp(8)
        })
        BrowserPermissionStatus.runtimeGroups(activity).forEach { group ->
            if (group.label == R.string.settings_permission_notifications) {
                runtimeGroups += RuntimeGroup({ group.permissions }, group.enabled)
                val state = { !group.enabled() || group.permissions.all(::granted) }
                val control = A2uiNotificationPermissionView(activity, readSnapshot = {
                    val permission = Manifest.permission.POST_NOTIFICATIONS
                    NotificationPermissionSnapshot(granted(permission), requested.getBoolean(permission, false),
                        activity.shouldShowRequestPermissionRationale(permission))
                }, request = {
                    notificationControl?.clearError()
                    authorizeNotification()
                    refresh()
                }, processorFactory = notificationProcessorFactory, onAcceptedDispatch = notificationDispatchObserved)
                notificationControl = control
                control.view.tag = "notification_permission_row"
                parent.addView(control.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = TiPlayNativeUi(activity).dp(8) })
                rows += Row(control.view, state) { control.refresh() }
            } else if (group.label == R.string.nearby_devices) {
                runtimeGroups += RuntimeGroup({ group.permissions }, group.enabled)
                val state = { !group.enabled() || group.permissions.all(::granted) }
                lateinit var control: A2uiNearbyPermissionView
                control = A2uiNearbyPermissionView(activity, readSnapshot = { nearbySnapshot(group) },
                    onAction = { intent ->
                        if (control.currentAction()) {
                            when (intent) {
                                LocationPermissionIntent.REQUEST -> authorize(group.permissions,
                                    stillCurrent = control::currentAction,
                                    onSettingsFailure = control::showSettingsFailure, origin = PermissionRowOrigin.NEARBY,
                                    onBusy = control::showBusy, onRequestFailure = control::reportPermissionFailure)
                                LocationPermissionIntent.SETTINGS -> openPermissionSettings(
                                    PermissionRowOrigin.NEARBY, group.permissions, control::currentAction,
                                    control::showBusy, control::showSettingsFailure)
                            }
                            refresh()
                        }
                    }, onStale = ::refresh, processorFactory = nearbyProcessorFactory,
                    labelResource = R.string.nearby_devices, surfaceId = "onboarding-nearby",
                    eventName = "request_nearby_permission", actionTag = "onboarding-nearby-action",
                    resultTag = "nearby-permission-result")
                nearbyControl = control
                val row = control.view.apply { tag = "nearby_permission_row" }
                parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = TiPlayNativeUi(activity).dp(8)
                })
                rows += Row(row, state) { control.refresh() }
            } else if (group.label == R.string.settings_permission_location) {
                runtimeGroups += RuntimeGroup({ group.permissions }, group.enabled)
                val state = { !group.enabled() || group.permissions.all(::granted) }
                lateinit var control: A2uiLocationPermissionView
                control = A2uiLocationPermissionView(activity, readSnapshot = ::locationSnapshot,
                    onAction = { intent ->
                        if (control.currentAction()) {
                            when (intent) {
                                LocationPermissionIntent.REQUEST -> authorize(group.permissions,
                                    stillCurrent = control::currentAction,
                                    onSettingsFailure = control::showSettingsFailure, origin = PermissionRowOrigin.LOCATION,
                                    onBusy = control::showBusy, onRequestFailure = control::reportPermissionFailure)
                                LocationPermissionIntent.SETTINGS -> openPermissionSettings(
                                    PermissionRowOrigin.LOCATION, group.permissions, control::currentAction,
                                    control::showBusy, control::showSettingsFailure)
                            }
                            refresh()
                        }
                    }, onStale = ::refresh, processorFactory = locationProcessorFactory)
                locationControl = control
                val row = control.view.apply { tag = "location_permission_row" }
                parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = TiPlayNativeUi(activity).dp(8)
                })
                rows += Row(row, state) { control.refresh() }
                locationViews = listOf(row)
            } else permission(group.label, { group.permissions }, group.enabled)
            if (group.label == R.string.nearby_devices) nearbyView = rows.last().button
            if (group.label == R.string.settings_permission_microphone) microphoneView = rows.last().button
        }
        batteryControl = A2uiVpnAuthorizationView(activity, canInvoke = { true }, request = {
            batteryControl.clearError()
            val pending = PendingBatterySettings(BrowserPermissionStatus.batteryAllowed(activity))
            pendingBatterySettings = pending
            val opened = runCatching {
                openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                true
            }.getOrElse {
                // A synchronous lifecycle callback may already have consumed this ticket.
                pendingBatterySettings !== pending || runCatching {
                    openSettings(Intent(Settings.ACTION_SETTINGS))
                }.isSuccess
            }
            if (!opened && pendingBatterySettings === pending) {
                pendingBatterySettings = null
                batteryControl.showError()
            }
            refresh()
        }, processorFactory = batteryProcessorFactory,
            labelResource = R.string.settings_ignore_battery_optimization,
            errorResource = R.string.settings_battery_settings_unavailable,
            surfaceId = "onboarding-battery", eventName = "open_battery_settings",
            errorTag = "battery-optimization-error", clearErrorWhenGranted = false)
        parent.addView(batteryControl.view, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = TiPlayNativeUi(activity).dp(8)
        })
        refresh()
    }

    private fun needsLocation() = BrowserPermissionStatus.needsLocation(activity)

    private fun locationSnapshot(): LocationPermissionSnapshot {
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        return LocationPermissionSnapshot(needsLocation(), granted(coarse), granted(fine),
            requested.getBoolean(coarse, false), requested.getBoolean(fine, false),
            activity.shouldShowRequestPermissionRationale(coarse), activity.shouldShowRequestPermissionRationale(fine),
            BrowserPermissionStatus.locationReasons(activity))
    }

    private fun nearbySnapshot(group: BrowserPermissionStatus.Group): NearbyPermissionSnapshot =
        NearbyPermissionSnapshot(group.enabled(), group.permissions.map { permission ->
            RuntimePermissionState(permission, granted(permission), requested.getBoolean(permission, false),
                activity.shouldShowRequestPermissionRationale(permission))
        })

    /** Only the launcher gate can provide a consumed system request ticket. */
    fun runtimePermissionResult(completion: FirstUseRuntimePermissionGate.Completion): Boolean {
        val ticket = completion.ticket
        val pending = pendingRuntimeRequest ?: return false
        if (ticket.owner !== runtimeOwner || pending.ticket !== ticket) return false
        pendingRuntimeRequest = null
        when (pending.origin) {
            PermissionRowOrigin.PRIMARY -> {
                when (completion.outcome) {
                    FirstUseRuntimePermissionGate.Outcome.MATCHED -> return true
                    FirstUseRuntimePermissionGate.Outcome.CANCELLED -> onPrimaryResultCanceled()
                    FirstUseRuntimePermissionGate.Outcome.MISMATCH -> onPrimaryResultFailure()
                }
                return false
            }
            PermissionRowOrigin.LOCATION -> {
                locationControl?.refresh()
                when (completion.outcome) {
                    FirstUseRuntimePermissionGate.Outcome.MATCHED -> locationControl?.reportPermissionResult()
                    FirstUseRuntimePermissionGate.Outcome.CANCELLED -> locationControl?.reportPermissionCanceled()
                    FirstUseRuntimePermissionGate.Outcome.MISMATCH -> locationControl?.reportPermissionFailure()
                }
            }
            PermissionRowOrigin.NEARBY -> {
                val nearby = BrowserPermissionStatus.runtimeGroups(activity).firstOrNull { it.label == R.string.nearby_devices }
                if (nearby != null && nearby.enabled() && nearby.permissions == pending.rowPermissions) {
                    nearbyControl?.refresh()
                    when (completion.outcome) {
                        FirstUseRuntimePermissionGate.Outcome.MATCHED -> nearbyControl?.reportPermissionResult()
                        FirstUseRuntimePermissionGate.Outcome.CANCELLED -> nearbyControl?.reportPermissionCanceled()
                        FirstUseRuntimePermissionGate.Outcome.MISMATCH -> nearbyControl?.reportPermissionFailure()
                    }
                }
            }
            PermissionRowOrigin.NOTIFICATION -> {
                notificationControl?.refresh()
                notificationControl?.reportPermissionResult(completion.outcome)
            }
            PermissionRowOrigin.BLUETOOTH -> {
                if (!BrowserPermissionStatus.needsNearbyDevices(activity)) return false
                when (completion.outcome) {
                    FirstUseRuntimePermissionGate.Outcome.MATCHED -> bluetoothControl.showPermissionResult(granted(Manifest.permission.BLUETOOTH_CONNECT))
                    FirstUseRuntimePermissionGate.Outcome.CANCELLED -> bluetoothControl.showPermissionCanceled()
                    FirstUseRuntimePermissionGate.Outcome.MISMATCH -> bluetoothControl.showRequestFailure()
                }
            }
            PermissionRowOrigin.MICROPHONE, PermissionRowOrigin.LOCAL -> {
                singlePermissionControls[pending.origin]?.let { control ->
                    control.refresh()
                    when (completion.outcome) {
                        FirstUseRuntimePermissionGate.Outcome.MATCHED -> control.reportPermissionResult()
                        FirstUseRuntimePermissionGate.Outcome.CANCELLED -> control.reportPermissionCanceled()
                        FirstUseRuntimePermissionGate.Outcome.MISMATCH -> control.reportPermissionFailure()
                    }
                }
            }
        }
        return false
    }

    /** Opening settings is not a grant; report only a real state change on return. */
    fun resumedFromSettings(): Boolean {
        val bluetoothBefore = pendingBluetoothSettings
        pendingBluetoothSettings = null
        if (bluetoothBefore != null && bluetoothView?.isShown == true && !activity.isFinishing && !activity.isDestroyed &&
            BrowserPermissionStatus.needsNearbyDevices(activity)) {
            val bluetoothAfter = bluetoothEnabled()
            if (bluetoothBefore.before != null && bluetoothAfter != null && bluetoothBefore.before != bluetoothAfter) {
                bluetoothControl.refresh(bluetoothAfter)
                bluetoothControl.showStatusResult(bluetoothAfter, if (bluetoothAfter)
                    R.string.settings_bluetooth_enabled else R.string.settings_bluetooth_disabled)
            }
        }
        val batteryBefore = pendingBatterySettings
        pendingBatterySettings = null
        if (batteryBefore != null) {
            val batteryAfter = BrowserPermissionStatus.batteryAllowed(activity)
            if (batteryBefore.before != batteryAfter) {
                batteryControl.refresh(batteryAfter)
                batteryControl.showStatusResult(batteryAfter, if (batteryAfter)
                    R.string.settings_battery_optimization_ignored else R.string.settings_battery_optimization_applied)
            }
        }
        return false
    }

    /** A settings Activity can stay open beside us. Settle only after a real focus round trip. */
    fun settingsWindowFocusChanged(hasFocus: Boolean): Boolean? {
        val pending = permissionSettings ?: return null
        if (!hasFocus) {
            pending.lostFocus = true
            return null
        }
        return if (pending.lostFocus) finishPermissionSettings(pending) else null
    }

    /** Null means no ticket was consumed; true means the primary row owns a changed state. */
    private fun finishPermissionSettings(pending: PendingPermissionSettings): Boolean? {
        if (permissionSettings !== pending) return null
        permissionSettings = null
        if (pending.before.any { (permission, wasGranted) -> granted(permission) != wasGranted }) {
            when (pending.origin) {
                PermissionRowOrigin.PRIMARY -> return true
                PermissionRowOrigin.LOCATION -> locationControl?.let { it.refresh(); it.reportPermissionResult() }
                PermissionRowOrigin.NEARBY -> {
                    val nearby = BrowserPermissionStatus.runtimeGroups(activity).firstOrNull { it.label == R.string.nearby_devices }
                    if (nearby != null && nearby.enabled() && nearby.permissions == pending.before.map { it.first })
                        nearbyControl?.let { it.refresh(); it.reportPermissionResult() }
                }
                PermissionRowOrigin.NOTIFICATION -> notificationControl?.let { it.refresh(); it.reportPermissionResult() }
                PermissionRowOrigin.BLUETOOTH -> {
                    val allowed = granted(Manifest.permission.BLUETOOTH_CONNECT)
                    bluetoothControl.showPermissionResult(allowed)
                }
                PermissionRowOrigin.MICROPHONE, PermissionRowOrigin.LOCAL -> singlePermissionControls[pending.origin]?.let {
                    it.refresh(); it.reportPermissionResult()
                }
            }
            return false
        }
        return false
    }

    private fun bluetoothSettingsFailure() {
        bluetoothSettingsFailed = true
        bluetoothControl.showError()
    }

    /** Notification actions retain their original window and permission snapshot across each system call. */
    private fun authorizeNotification() {
        val control = notificationControl ?: return
        if (!control.currentAction()) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val hadHistory = requested.contains(permission)
        val wasRequested = requested.getBoolean(permission, false)
        val denied = !granted(permission)
        val canRequest = denied && !(wasRequested &&
            !activity.shouldShowRequestPermissionRationale(permission))
        if (!control.currentAction()) return
        if (runtimeGate.busy || permissionSettings != null) { control.showBusy(); return }
        if (canRequest) {
            val ticket = runtimeGate.acquire(runtimeOwner, listOf(permission)) ?: run { control.showBusy(); return }
            val pending = PendingRuntimeRequest(PermissionRowOrigin.NOTIFICATION, ticket, listOf(permission))
            pendingRuntimeRequest = pending
            requested.edit().putBoolean(permission, true).apply()
            if (!control.currentAction(ownHistoryRecorded = true)) {
                if (runtimeGate.cancel(ticket)) {
                    pendingRuntimeRequest = null
                    if (!wasRequested && requested.getBoolean(permission, false)) {
                        val editor = requested.edit()
                        if (hadHistory) editor.putBoolean(permission, false) else editor.remove(permission)
                        editor.apply()
                    }
                }
                return
            }
            try {
                request(arrayOf(permission))
            } catch (_: RuntimeException) {
                if (runtimeGate.cancel(ticket)) {
                    if (pendingRuntimeRequest === pending) pendingRuntimeRequest = null
                    if (!wasRequested && requested.getBoolean(permission, false)) {
                        val editor = requested.edit()
                        if (hadHistory) editor.putBoolean(permission, false) else editor.remove(permission)
                        editor.apply()
                    }
                    control.refresh()
                    control.reportPermissionResult(FirstUseRuntimePermissionGate.Outcome.MISMATCH)
                }
                return
            }
            onRuntimeRequestDispatched()
            return
        }
        openPermissionSettings(PermissionRowOrigin.NOTIFICATION, listOf(permission),
            control::currentAction, control::showBusy, control::showError)
    }

    /** One system-settings trip keeps the initiating row and the pre-launch state together. */
    private fun openPermissionSettings(origin: PermissionRowOrigin, permissions: List<String>,
        stillCurrent: () -> Boolean, onBusy: () -> Unit, onFailure: () -> Unit) {
        if (!stillCurrent()) return
        if (runtimeGate.busy || permissionSettings != null) { onBusy(); return }
        val ticket = PendingPermissionSettings(origin, permissions.distinct().map { it to granted(it) })
        permissionSettings = ticket
        val opened = runCatching {
            openAppPermissionSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}"))) {
                finishPermissionSettings(ticket)?.let(onAppPermissionSettingsReturned)
            }
        }.isSuccess
        if (opened || permissionSettings !== ticket) return
        if (!stillCurrent()) { permissionSettings = null; return }
        val fallback = runCatching {
            openAppPermissionSettings(Intent(Settings.ACTION_SETTINGS)) {
                finishPermissionSettings(ticket)?.let(onAppPermissionSettingsReturned)
            }
        }.isSuccess
        if (fallback || permissionSettings !== ticket) return
        permissionSettings = null
        if (stillCurrent()) onFailure()
    }

    private fun authorize(permissions: List<String>, stillCurrent: () -> Boolean = { true },
        origin: PermissionRowOrigin, onBusy: () -> Unit = {},
        onSettingsFailure: () -> Unit = {}, onRequestFailure: () -> Unit = {}) {
        if (!stillCurrent()) return
        if (runtimeGate.busy || permissionSettings != null) { onBusy(); return }
        val denied = permissions.filterNot(::granted)
        val requestable = denied.filterNot { requested.getBoolean(it, false) && !activity.shouldShowRequestPermissionRationale(it) }
        if (requestable.isEmpty()) {
            openPermissionSettings(origin, permissions, stillCurrent, onBusy, onSettingsFailure)
            return
        }
        // Android 12+ requires coarse and fine together even when upgrading an approximate grant.
        val batch = if (Build.VERSION.SDK_INT >= 31 && Manifest.permission.ACCESS_FINE_LOCATION in requestable)
            (requestable + Manifest.permission.ACCESS_COARSE_LOCATION + Manifest.permission.ACCESS_FINE_LOCATION).distinct() else requestable
        val ticket = runtimeGate.acquire(runtimeOwner, batch) ?: run { onBusy(); return }
        val pending = PendingRuntimeRequest(origin, ticket, permissions.toList())
        pendingRuntimeRequest = pending
        val previousHistory = requestable.associateWith {
            requested.contains(it) to requested.getBoolean(it, false)
        }
        val previousNetworkHistory = if (LocalNetworkPermission.PERMISSION in requestable)
            LocalNetworkPermission.requestedHistory(activity) else null
        requested.edit().apply { requestable.forEach { putBoolean(it, true) } }.apply()
        if (LocalNetworkPermission.PERMISSION in requestable) LocalNetworkPermission.markRequested(activity)
        try {
            request(batch.toTypedArray())
        } catch (_: RuntimeException) {
            // A synchronous callback may already have consumed the ticket.
            if (!runtimeGate.cancel(ticket)) return
            if (pendingRuntimeRequest === pending) pendingRuntimeRequest = null
            requested.edit().apply {
                previousHistory.forEach { (permission, state) ->
                    if (!state.second && requested.getBoolean(permission, false)) {
                        if (state.first) putBoolean(permission, false) else remove(permission)
                    }
                }
            }.apply()
            previousNetworkHistory?.let { LocalNetworkPermission.restoreRequestedHistory(activity, it) }
            onRequestFailure()
            return
        }
        onRuntimeRequestDispatched()
    }

    /** Read-only local ownership snapshot; never sent through the A2UI protocol. */
    fun primaryRuntimeSnapshot(): List<RuntimeGroupState> = runtimeGroups.map { group ->
        RuntimeGroupState(group.enabled(), group.permissions().map { permission ->
            RuntimePermissionState(permission, granted(permission), requested.getBoolean(permission, false),
                activity.shouldShowRequestPermissionRationale(permission))
        })
    }

    fun missingRuntimePermissions(): List<String> = runtimeGroups.filter { it.enabled() }
        .flatMap { it.permissions() }.distinct().filterNot(::granted)

    fun requestMissingPermissions(stillCurrent: () -> Boolean = { true },
        onBusy: () -> Unit = {}, onSettingsFailure: () -> Unit = {}, onRequestFailure: () -> Unit = {}) {
        if (runtimeGate.busy || permissionSettings != null) { onBusy(); return }
        val missing = missingRuntimePermissions()
        if (missing.isNotEmpty()) authorize(missing, stillCurrent = stillCurrent,
            origin = PermissionRowOrigin.PRIMARY, onBusy = onBusy,
            onSettingsFailure = onSettingsFailure, onRequestFailure = onRequestFailure)
    }

    fun allGranted(): Boolean = bluetoothGranted() && rows.all { it.granted() } && BrowserPermissionStatus.batteryAllowed(activity)

    /** Independent values prevent one missing permission from masking a change in another. */
    fun confirmationSnapshot(): List<Boolean> =
        listOf(bluetoothGranted(), BrowserPermissionStatus.batteryAllowed(activity)) + rows.map { it.granted() }

    fun dispose() {
        parent.removeOnAttachStateChangeListener(pageAttachment)
        pendingBatterySettings = null
        pendingBluetoothSettings = null
        pendingRuntimeRequest = null
        permissionSettings = null
        singlePermissionControls.values.forEach { it.dispose() }
        singlePermissionControls.clear()
        locationControl?.dispose()
        locationControl = null
        nearbyControl?.dispose()
        nearbyControl = null
        bluetoothControl.dispose(); batteryControl.dispose(); notificationControl?.dispose(); notificationControl = null
    }

    fun refresh() {
        val needsNearby = BrowserPermissionStatus.needsNearbyDevices(activity)
        bluetoothView?.visibility = if (needsNearby) View.VISIBLE else View.GONE
        nearbyView?.visibility = if (needsNearby) View.VISIBLE else View.GONE
        microphoneView?.visibility = if (BrowserPermissionStatus.needsMicrophone(activity)) View.VISIBLE else View.GONE
        val hidden = !needsLocation()
        locationViews.forEach { it.visibility = if (hidden) View.GONE else View.VISIBLE }
        rows.forEach { it.update(it.granted()) }
        val bluetoothNow = bluetoothGranted()
        if (bluetoothSettingsFailed && lastBluetoothGranted != null && lastBluetoothGranted != bluetoothNow) {
            bluetoothSettingsFailed = false
            bluetoothControl.clearError()
        }
        lastBluetoothGranted = bluetoothNow
        bluetoothControl.refresh(bluetoothNow)
        batteryControl.refresh(BrowserPermissionStatus.batteryAllowed(activity))
        BrowserNativeSettingsUi(activity).normalizeSpacing(parent, recursive = true)
    }
}
