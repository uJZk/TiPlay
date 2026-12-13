package com.shilapi.xcertplay

import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.Manifest
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import android.widget.*
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity

/** The editor runs on the main thread; the host may inject a deterministic scheduler for UI tests. */
internal interface BrowserEditScheduler {
    fun postDelayed(action: Runnable, delayMillis: Long)
    fun remove(action: Runnable)
}

private class HandlerBrowserEditScheduler : BrowserEditScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun postDelayed(action: Runnable, delayMillis: Long) { handler.postDelayed(action, delayMillis) }
    override fun remove(action: Runnable) { handler.removeCallbacks(action) }
}

/** One main page, one draft, and the host's existing session; native head-unit menus stay upstream. */
internal class BrowserMainSettingsMenu(
    private val activity: Activity,
    val draft: BrowserConnectionDraft,
    private val requestPermissions: (Array<String>) -> Unit,
    advanced: () -> Unit,
    about: () -> Unit,
    private val settingsChanged: () -> Unit = {},
    private val setupOnly: Boolean = false,
    private val chooseCarDevice: (String) -> Int? = { null },
    private val carBluetoothOpenSettings: (Intent) -> Unit = { activity.startActivity(it) },
    private val carPreferenceNotify: (Context, Boolean) -> Unit = { target, retry ->
        CarBluetoothConnection.selectionChanged(target, forceRetry = retry)
    },
    private val carPickerProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val browserStateSource: (() -> BrowserCarPlayReadiness.State)? = null,
    private val browserSnapshotSource: (() -> BrowserCarPlayReadiness.Snapshot)? = null,
    private val localFieldsFactory: (Activity, ComposeNetworkFieldsState, ComposeLocalHotspotAction, (Boolean) -> Unit) -> A2uiComposeNetworkFields =
        { host, state, action, ready -> A2uiComposeNetworkFields(host, NetworkFieldsRole.LOCAL_FIELDS, state,
            localAction = action, onReadyChanged = ready) },
    private val lanFieldsFactory: (Activity, ComposeNetworkFieldsState, (Boolean) -> Unit) -> A2uiComposeNetworkFields =
        { host, state, ready -> A2uiComposeNetworkFields(host, NetworkFieldsRole.LAN_FIELDS, state, onReadyChanged = ready) },
    private val editScheduler: BrowserEditScheduler = HandlerBrowserEditScheduler(),
    private val hotspotReader: (Context) -> LocalHotspotSettings.Credentials? = LocalHotspotSettings::readExplicit,
    private val hintsFactory: (Activity) -> A2uiPageHintsView = { A2uiPageHintsView(it) },
    private val openPendingDiagnostic: ((Long) -> Unit)? = null,
    private val browserTransportSource: () -> com.shilapi.xcertplay.orchestration.CarPlayTransport? = { null },
    private val usbPresence: (Context) -> Boolean? = BrowserCarPlaySettings::usbAttachedOrUnknown,
    private val carBluetoothAdapter: () -> android.bluetooth.BluetoothAdapter? = {
        activity.getSystemService(BluetoothManager::class.java)?.adapter
    },
    private val advancedActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val advancedDispatchObserved: () -> Unit = {},
    private val wifiSettingsProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val wifiSettingsDispatchObserved: () -> Unit = {},
    private val openWifiSettings: (Intent) -> Unit = { activity.startActivity(it) },
    private val languagePickerProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog))
    },
    private val languageConfirmProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val helpActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val helpDispatchObserved: () -> Unit = {},
    private val openHelp: (Intent) -> Unit = { activity.startActivity(it) },
    private val aboutActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val aboutDispatchObserved: () -> Unit = {},
    private val iphoneActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val iphoneDispatchObserved: () -> Unit = {},
    private val iphoneOpenSettings: (Intent) -> Unit = { activity.startActivity(it) },
    private val iphoneBluetoothSettingsProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val iphoneBluetoothSettingsDispatchObserved: () -> Unit = {},
    private val iphoneDeviceSource: IphonePairedDeviceSource = AndroidIphonePairedDeviceSource(activity),
    private val pairingProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val iphonePickerProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val tryRequestPermissions: ((Array<String>, BrowserPermissionOrigin) -> RuntimePermissionLaunch)? = null,
    private val onExplicitWirelessModeSelected: () -> Unit = {},
    private val localNetworkPermissionFactory: (((() -> Boolean), (() -> Unit)) -> BrowserLocalNetworkPermission)? = null,
) {
    private val ui = TiPlayNativeUi(activity)
    private val spacing = BrowserNativeSettingsUi(activity)
    private fun dp(value: Int) = ui.dp(value)
    private val content = object : LinearLayout(activity) {
        var trackingVisibility = false
        override fun setVisibility(visibility: Int) {
            if (trackingVisibility && visibility != View.VISIBLE && this.visibility == View.VISIBLE) retireHiddenFields()
            super.setVisibility(visibility)
        }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (trackingVisibility && visibility != View.VISIBLE) retireHiddenFields()
        }
    }.apply { trackingVisibility = true; orientation = LinearLayout.VERTICAL }
    val view: View = if (setupOnly) content else spacing.page(content, ::retireHiddenFields,
        onExplicitHidden = ::retireEndpointEditor)
    fun refreshSystemAppearance() {
        ui.applyWindow(activity)
        ui.refreshColors(view)
    }
    val status = A2uiReceiverStatusView(activity)
    private val hints = hintsFactory(activity)
    private var languageControl: A2uiBrowserLanguageView? = null
    private var helpControl: A2uiLocalActionButtonView? = null
    private var helpPending = false
    private var navigationDraftRevision = 0L
    private var helpAcceptedRevision: Long? = null
    private var aboutControl: A2uiLocalActionButtonView? = null
    private var aboutPending = false
    private var aboutAcceptedRevision: Long? = null
    private var aboutActionSequence = 0L
    private var aboutAcceptedSequence: Long? = null
    private var aboutVisitRevision = 0L
    private var aboutAcceptedVisit: Long? = null
    private data class DeferredAboutFailure(
        val control: A2uiLocalActionButtonView,
        val revision: Long,
        val sequence: Long,
        val visit: Long,
    )
    private var deferredAboutFailure: DeferredAboutFailure? = null
    private var advancedControl: A2uiLocalActionButtonView? = null
    private var advancedPending = false
    private var advancedObserver: ViewTreeObserver? = null
    private val advancedWindowFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) {
            retirePendingAdvanced(); retireWifiAction(); retireHelpAction(); retireAboutAction()
            if (iphoneOwner == null) retireIphoneAction()
            if (::phone.isInitialized) phone.retireBluetoothSettingsAction()
        } else {
            // Window focus arrives on the UI thread before another input event.
            deliverDeferredAboutFailure()
            deliverPendingPermissionStatus()
        }
    }
    // Focus dispatch can precede the decor or Compose binding becoming ready.
    // Observe normal draws instead of posting an unbounded retry loop.
    private val aboutFeedbackPreDraw = ViewTreeObserver.OnPreDrawListener {
        deliverDeferredAboutFailure()
        deliverPendingPermissionStatus()
        true
    }
    private val advancedLifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val advancedLifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) {
            retirePendingAdvanced(); retireWifiAction(); retireHelpAction(); retireAboutVisit(); retireIphone(); retireCarPicker()
            if (::phone.isInitialized) phone.clearBluetoothOffFeedback()
        }
    }
    private var diagnosticPendingControl: A2uiLocalActionButtonView? = null
    private var diagnosticPendingWatch: java.io.Closeable? = null
    private val hintMessages = linkedMapOf<String, String>()
    private val hintGenerations = mutableMapOf<String, Int>()
    private var problem: BrowserConnectionProblem? = null
    private val network = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val networkFields = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var networkSource: A2uiNetworkSourceView
    private var localFieldsSurface: A2uiComposeNetworkFields? = null
    private var localFieldsState: ComposeNetworkFieldsState? = null
    private var lanFieldsSurface: A2uiComposeNetworkFields? = null
    private var lanFieldsState: ComposeNetworkFieldsState? = null
    private var lanWifiSettings: A2uiLocalActionButtonView? = null
    private var wifiActionPending = false
    // A rebuilt field group invalidates callbacks from its old inputs.
    private var fieldsGeneration = 0L
    // Device APIs may become unavailable as soon as the permission changes. Keep only a
    // short-lived, local snapshot; the host validates the selected address again.
    private data class PairedBluetoothDevice(val address: String, val name: String?)
    private lateinit var carPicker: A2uiCarBluetoothPickerView
    private var carPickerOwner: Any? = null
    private val carPickerDevices = mutableMapOf<String, String>()
    private var lastNetworkBlock: BrowserConnectionEditor.Block? = null
    private val editor = BrowserConnectionEditor(
        draft = draft,
        baseline = BrowserConnectionDraft.load(activity),
        canCommit = { !activity.isDestroyed && !activity.isFinishing },
        save = { it.save(activity) },
        committed = {
            lastNetworkBlock = null
            if (::networkSource.isInitialized) networkSource.clearError()
            if (::connectionMode.isInitialized) connectionMode.clearError()
            updateActions()
        },
        settingsChanged = settingsChanged,
        validateFields = ::validateFields,
        postDelayed = editScheduler::postDelayed,
        remove = editScheduler::remove,
        readPersisted = { BrowserConnectionDraft.load(activity) },
        saveChanged = { changed, saved -> changed.save(activity, saved) },
        onBlocked = { block ->
            lastNetworkBlock = block
            showNetworkBlock(block)
        },
        onNoPending = {
            lastNetworkBlock = null
            if (::networkSource.isInitialized) networkSource.clearError()
            if (::connectionMode.isInitialized) connectionMode.clearError()
        },
    )
    private var browserReady = true
    private var browserState = BrowserCarPlayReadiness.State.READY
    private var airPlayMirrorCodecsUnsupported = false
    private var active = false
    private var carPlayStage = activity.getString(R.string.settings_carplay_preparing_status)
    private var disposed = false
    private var updateSubscription: AutoCloseable? = null
    private val receiverSubscription = AirPlayReceiverService.listenState {
        activity.runOnUiThread { if (!disposed && !activity.isDestroyed) updateActions() }
    }
    private val carBluetooth by lazy { CarBluetoothStatus(activity) { if (!disposed) updateActions() } }
    private var statusWatch: BrowserSettingsStatusWatch? = null
    private lateinit var phone: A2uiIphoneActionView
    private lateinit var iphonePicker: A2uiIphonePickerView
    private var iphoneActionPending = false
    private var iphoneOwner: Any? = null
    private var iphoneSnapshot: IphoneDeviceSession? = null
    private var phoneProjectedAddress: String? = draft.phoneAddress
    private var phoneProjectedName: String = draft.phoneName
    private var phoneRevision = 0L
    private lateinit var carPhone: A2uiLocalActionButtonView
    private var carPhoneAwaitingBluetooth = false
    private lateinit var connectionMode: A2uiCarPlayModeView
    private var bootControl: A2uiBooleanSettingView? = null
    private var refreshAddress: () -> Unit = {}
    private var refreshBrowser: () -> Unit = {}
    private var localNetworkControl: BrowserLocalNetworkPermission? = null
    private val pendingPermissionStatuses = mutableMapOf<BrowserPermissionOrigin, Boolean>()

    /** Report effective status, never an old request's claimed outcome, beneath its own button. */
    fun reportPermissionState(origin: BrowserPermissionOrigin) {
        if (disposed || activity.isFinishing || activity.isDestroyed || !view.isAttachedToWindow ||
            view.visibility != View.VISIBLE || content.visibility != View.VISIBLE) return
        if (origin == BrowserPermissionOrigin.LOCAL_NETWORK) {
            localNetworkControl?.reportCurrentState()
            return
        }
        if (origin != BrowserPermissionOrigin.CAR_BLUETOOTH && origin != BrowserPermissionOrigin.IPHONE_BLUETOOTH) return
        val granted = Build.VERSION.SDK_INT < 31 ||
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        pendingPermissionStatuses[origin] = granted
        deliverPendingPermissionStatus()
    }

    private fun deliverPendingPermissionStatus() {
        if (pendingPermissionStatuses.isEmpty()) return
        if (disposed || activity.isFinishing || activity.isDestroyed) { pendingPermissionStatuses.clear(); return }
        if (!activity.hasWindowFocus() || !view.isAttachedToWindow || !view.isShown ||
            advancedLifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != true) return
        val granted = Build.VERSION.SDK_INT < 31 ||
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val message = if (granted) R.string.hotspot_permission_granted else R.string.first_use_permission_not_granted
        for ((origin, expected) in pendingPermissionStatuses.toMap()) {
            if (expected != granted) { pendingPermissionStatuses.remove(origin); continue }
            val shown = when (origin) {
                BrowserPermissionOrigin.CAR_BLUETOOTH -> if (::carPhone.isInitialized) carPhone.showPersistentFeedbackWithoutReveal(message) else false
                BrowserPermissionOrigin.IPHONE_BLUETOOTH -> if (::phone.isInitialized) phone.showPermissionStatus(message) else false
                else -> false
            }
            if (shown && pendingPermissionStatuses[origin] == expected) pendingPermissionStatuses.remove(origin)
        }
    }
    private fun requestSharedPermissions(permissions: Array<String>, origin: BrowserPermissionOrigin): RuntimePermissionLaunch {
        val request = tryRequestPermissions
        if (request != null) return request(permissions, origin)
        // This fallback has no result callback and cannot establish permission history.
        requestPermissions(permissions)
        return RuntimePermissionLaunch.STARTED
    }
    fun localNetworkRuntimeResult(completion: FirstUseRuntimePermissionGate.Completion): Boolean =
        localNetworkControl?.runtimeResult(completion) == true
    private var pairingControl: A2uiBrowserPairingView? = null
    private var endpointControl: A2uiHotspotEndpointEditor? = null
    private fun retireEndpointEditor() {
        endpointControl?.leavePage()
        localNetworkControl?.retire()
        pendingPermissionStatuses.clear()
    }
    private var hotspotMethodControl: A2uiHotspotMethodView? = null
    private var hotspotAuthorizationCleanup: (() -> Unit)? = null
    private fun heading(id: Int, parent: LinearLayout = content) {
        val title = A2uiAboutTextView(activity, "main-heading-$id", listOf(AboutTextLine(activity.getString(id), "h3")))
        parent.addView(title.view.also(spacing::section), LinearLayout.LayoutParams(-1, -2))
    }
    private fun group(parent: LinearLayout): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        spacing.section(this)
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }
    init {
        content.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                removeAdvancedObserver()
                v.viewTreeObserver.also { observer ->
                    advancedObserver = observer
                    observer.addOnWindowFocusChangeListener(advancedWindowFocusListener)
                    observer.addOnPreDrawListener(aboutFeedbackPreDraw)
                    advancedLifecycle?.addObserver(advancedLifecycleObserver)
                }
            }
            override fun onViewDetachedFromWindow(v: View) {
                retirePendingAdvanced()
                retireHelpAction()
                retireAboutVisit()
                advancedLifecycle?.removeObserver(advancedLifecycleObserver)
                removeAdvancedObserver()
            }
        })
        if (!setupOnly) ui.applyWindow(activity)
        // Page-wide status is always the first content, including in setup.
        content.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        if (editor.restoredSelectionReplaced) {
            putHint("restored-selection", activity.getString(R.string.settings_network_restored_selection))
        }
        hints.view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                // A refresh while this view was detached can normalize its next
                // sibling as the first child; restore the correct gap on reattach.
                spacing.normalizeSpacing(content, recursive = true)
            }
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        if (!setupOnly) {
            val pendingControl = A2uiLocalActionButtonView(activity, LocalSettingsAction.DIAGNOSTIC_PENDING,
                onAction = action@{
                    val id = DiagnosticLogActions.pendingSwitchOutcomeId() ?: return@action
                    applyChanges()
                    if (openPendingDiagnostic != null) openPendingDiagnostic.invoke(id) else advanced()
                })
            diagnosticPendingControl = pendingControl
            content.addView(pendingControl.view, LinearLayout.LayoutParams(-1, -2))
            fun refreshPending() {
                if (!disposed) pendingControl.setVisible(DiagnosticLogActions.hasPendingSwitchOutcome())
            }
            diagnosticPendingWatch = DiagnosticLogActions.observeBusy { refreshPending() }
            refreshPending()
        }
        if (!setupOnly) content.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(activity).apply { setImageResource(R.drawable.ic_carplay); contentDescription = "TiPlay" },
                LinearLayout.LayoutParams(dp(32), dp(32)))
            val title = A2uiAboutTextView(activity, "main-brand", listOf(AboutTextLine("TiPlay", "h1")))
            addView(title.view.apply { setPaddingRelative(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        val session = group(content)
        if (!setupOnly) {
            session.addView(status.view)
        }
        val modeRows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        session.addView(modeRows)
        if (!setupOnly) refreshAddress = BrowserSettingsMenu.addHotspotAddress(modeRows, activity,
            onMethodChanged = { if (!disposed) { refreshAddress(); refreshBrowser(); renderNetwork() } },
            showHints = { draft.source == BrowserConnectionDraft.Source.LOCAL },
            browserConnected = { browserState != BrowserCarPlayReadiness.State.DISCONNECTED },
            newHintReporter = { newHintReporter("address") }, isCurrentPage = { !disposed },
            onAuthorizationCleanup = { hotspotAuthorizationCleanup = it },
            onMethodControl = { hotspotMethodControl = it })
        connectionMode = A2uiCarPlayModeView(activity,
            read = { if (draft.allTransports) BrowserCarPlaySettings.Mode.ALL
                else if (draft.wireless) BrowserCarPlaySettings.Mode.WIRELESS else BrowserCarPlaySettings.Mode.USB },
            choose = modeChoice@{ mode ->
                val allTransports = mode == BrowserCarPlaySettings.Mode.ALL
                val wireless = mode != BrowserCarPlaySettings.Mode.USB
                val oldAllTransports = draft.allTransports
                val oldWireless = draft.wireless
                val modeChanged = oldAllTransports != allTransports || oldWireless != wireless
                if (modeChanged) changedNavigationDraft()
                draft.allTransports = allTransports
                draft.wireless = wireless
                lastNetworkBlock = null
                // Wireless-only startup cannot fall back to USB. Preflight even
                // when the user reselects the current mode: an unchanged draft
                // otherwise returns early without checking the saved network.
                val blocked = if (mode == BrowserCarPlaySettings.Mode.WIRELESS) editor.checkChanges() else null
                if (blocked != null) {
                    lastNetworkBlock = blocked
                    showNetworkBlock(blocked)
                }
                if (blocked != null || !editor.applyChanges(validateSelected = false)) {
                    draft.allTransports = oldAllTransports
                    draft.wireless = oldWireless
                    connectionMode.refresh()
                    lastNetworkBlock?.let { connectionMode.showError(networkBlockMessage(it)) }
                    return@modeChoice
                }
                connectionMode.clearError()
                if (!modeChanged) settingsChanged()
                if (wireless) onExplicitWirelessModeSelected()
                renderNetwork(); updateActions()
            })
        session.addView(connectionMode.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        phone = A2uiIphoneActionView(activity, onChoose = action@{
            if (!iphoneActionPending || !iphonePageCurrent()) { retireIphoneAction(); return@action }
            iphoneActionPending = false
            val lease = phone.captureFeedbackLease() ?: return@action
            phone.clearFeedback()
            if (!applyChanges()) {
                lastNetworkBlock?.let { phone.showPersistentFeedback(networkBlockMessage(it), lease) }
                return@action
            }
            choosePhone(lease)
        }, processorFactory = iphoneActionProcessorFactory, onDispatch = {
            if (iphonePageCurrent()) iphoneActionPending = true else { iphoneActionPending = true; retireIphoneAction() }
            iphoneDispatchObserved()
        }, onOpenBluetoothSettings = settings@{ lease ->
            if (!iphonePageCurrent()) return@settings
            try {
                iphoneOpenSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: android.content.ActivityNotFoundException) {
                phone.showBluetoothSettingsFeedback(R.string.settings_system_settings_unavailable, lease)
            } catch (_: SecurityException) {
                phone.showBluetoothSettingsFeedback(R.string.settings_system_settings_unavailable, lease)
            }
        }, bluetoothSettingsProcessorFactory = iphoneBluetoothSettingsProcessorFactory,
            onBluetoothSettingsDispatch = iphoneBluetoothSettingsDispatchObserved)
        session.addView(phone.view, LinearLayout.LayoutParams(-1, -2))
        iphonePicker = A2uiIphonePickerView(activity, iphonePickerProcessorFactory)
        content.addView(iphonePicker.view, LinearLayout.LayoutParams(-1, -2))
        refreshPhoneLabel()
        carPhone = A2uiLocalActionButtonView(activity, LocalSettingsAction.CHOOSE_CAR_BLUETOOTH, ::chooseCarPhone)
        carPhone.view.tag = "car_bluetooth_button"
        carPhone.setLabel(carPhoneLabel())
        session.addView(carPhone.view, LinearLayout.LayoutParams(-1, -2))
        carPicker = A2uiCarBluetoothPickerView(activity, carPickerProcessorFactory)
        content.addView(carPicker.view, LinearLayout.LayoutParams(-1, -2))
        if (!setupOnly) {
            bootControl = A2uiBooleanSettingView(activity, "browser-start-on-boot",
                R.string.settings_browser_boot_connect, description = null,
                read = { AirPlayPersistence.loadAutoStartOnBoot(activity) },
                save = { AirPlayPersistence.saveAutoStartOnBoot(activity, it) },
                showChangeFeedback = true, contextualFeedback = true)
            session.addView(requireNotNull(bootControl).view, LinearLayout.LayoutParams(-1, -2))
        }
        val browser = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val details = LinearLayout(activity).apply {
            spacing.section(this)
            // Weighted columns contain Compose surfaces, which need their final width
            // rather than an additional unconstrained baseline measurement.
            isBaselineAligned = false
            orientation = if (activity.resources.configuration.screenWidthDp >= 1000 && activity.resources.configuration.fontScale <= 1.2f) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        content.addView(details)
        for (column in if (setupOnly) listOf(network) else listOf(browser, network)) {
            spacing.section(column)
            details.addView(column,
            if (details.orientation == LinearLayout.HORIZONTAL) LinearLayout.LayoutParams(0, -2, if (column === network) 2f else 1f).apply { marginEnd = if (column === browser) dp(16) else 0 }
            else LinearLayout.LayoutParams(-1, -2))
        }
        if (!setupOnly) {
            localNetworkControl = localNetworkPermissionFactory?.invoke(
                { !disposed && !activity.isFinishing && !activity.isDestroyed &&
                    view.isAttachedToWindow && view.visibility == View.VISIBLE && content.visibility == View.VISIBLE },
                { if (!disposed) refresh() },
            )
        }
        if (!setupOnly) refreshBrowser = BrowserSettingsMenu.addBrowserLink(browser, activity,
            requestLocalNetwork = { requestPermissions(arrayOf(LocalNetworkPermission.PERMISSION)) },
            localNetworkControl = localNetworkControl,
            newHintReporter = { newHintReporter("browser") },
            pairingProcessorFactory = pairingProcessorFactory,
            onPairingControl = { pairingControl = it },
            onEndpointControl = { endpointControl = it })
        heading(R.string.settings_browser_network_configuration, network)
        networkSource = A2uiNetworkSourceView(activity, read = { draft.source }, choose = sourceChoice@{ source ->
            val blocked = editor.checkChanges(validateSelected = false)
            if (blocked != null && blocked.source != source) {
                networkSource.refresh()
                networkSource.showError(networkBlockMessage(blocked), source)
                showNetworkBlock(blocked)
                return@sourceChoice
            }
            if (draft.source != source) changedNavigationDraft()
            draft.source = source
            renderNetwork()
            lastNetworkBlock = null
            if (!editor.applyChanges()) {
                lastNetworkBlock?.let { networkSource.showError(networkBlockMessage(it), source) }
            } else {
                networkSource.clearError()
            }
        })
        network.addView(networkSource.view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        network.addView(networkFields, LinearLayout.LayoutParams(-1, -2))
        renderNetwork()
        if (!setupOnly) {
            val more = group(content)
            heading(R.string.settings_browser_more, more)
            advancedControl = A2uiLocalActionButtonView(activity, LocalSettingsAction.MAIN_ADVANCED,
                onAction = action@{
                    if (!advancedPending || !advancedPageCurrent()) return@action
                    advancedPending = false
                    applyChanges()
                    advanced()
                }, processorFactory = advancedActionProcessorFactory,
                buttonTag = "browser_advanced_action", onAcceptedDispatch = {
                    // Semantics can be invoked even while another window has focus.
                    // Retire this binding immediately so an undelivered old event
                    // cannot block a later, genuinely focused click.
                    if (advancedPageCurrent()) advancedPending = true else {
                        advancedPending = false
                        advancedControl?.visibilityLost()
                    }
                    advancedDispatchObserved()
                }).also {
                it.view.tag = "browser_advanced_action"
                more.addView(it.view, LinearLayout.LayoutParams(-1, -2))
            }
            helpControl = A2uiLocalActionButtonView(activity, LocalSettingsAction.MAIN_HELP,
                onAction = action@{
                    val acceptedRevision = helpAcceptedRevision
                    if (!helpPending || acceptedRevision == null || acceptedRevision != navigationDraftRevision || !helpPageCurrent()) {
                        retireHelpAction()
                        return@action
                    }
                    helpPending = false
                    helpAcceptedRevision = null
                    val control = helpControl ?: return@action
                    val lease = control.captureFeedbackLease()
                    control.clearFeedback()
                    // Preserve the original synchronous save/notify/launch order.
                    applyChanges()
                    fun showOpenFailure() {
                        if (lease != null && acceptedRevision == navigationDraftRevision && helpControl === control && helpPageCurrent())
                            control.showPersistentFeedback(R.string.settings_help_open_failed, lease)
                    }
                    try {
                        openHelp(Intent(activity, FirstUseActivity::class.java))
                    } catch (_: ActivityNotFoundException) {
                        showOpenFailure()
                    } catch (_: SecurityException) {
                        showOpenFailure()
                    }
                }, processorFactory = helpActionProcessorFactory,
                buttonTag = "browser_help_action", feedbackTag = "browser-help-feedback",
                onAcceptedDispatch = {
                    if (helpPageCurrent()) {
                        helpAcceptedRevision = navigationDraftRevision
                        helpPending = true
                    } else {
                        helpAcceptedRevision = null
                        helpPending = false
                        helpControl?.visibilityLost()
                    }
                    helpDispatchObserved()
                }).also {
                it.view.tag = "browser_help_action"
                more.addView(it.view, LinearLayout.LayoutParams(-1, -2))
            }
            val stackTools = activity.resources.configuration.screenWidthDp < 400 || activity.resources.configuration.fontScale > 1.2f
            val tools = LinearLayout(activity).apply { orientation = if (stackTools) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
            more.addView(tools)
            languageControl = A2uiBrowserLanguageView(activity, languagePickerProcessorFactory, languageConfirmProcessorFactory).also {
                it.view.tag = "browser_language_action"
                tools.addView(it.view, LinearLayout.LayoutParams(-1, -2))
            }
            aboutControl = A2uiLocalActionButtonView(activity, LocalSettingsAction.MAIN_ABOUT,
                onAction = action@{
                    val acceptedRevision = aboutAcceptedRevision
                    val acceptedSequence = aboutAcceptedSequence
                    val acceptedVisit = aboutAcceptedVisit
                    if (!aboutPending || acceptedRevision == null || acceptedSequence == null || acceptedVisit == null ||
                        acceptedRevision != navigationDraftRevision || acceptedSequence != aboutActionSequence ||
                        acceptedVisit != aboutVisitRevision || !aboutPageCurrent()) {
                        retireAboutAction()
                        return@action
                    }
                    aboutPending = false
                    aboutAcceptedRevision = null
                    aboutAcceptedSequence = null
                    aboutAcceptedVisit = null
                    val control = aboutControl ?: return@action
                    val lease = control.captureFeedbackLease()
                    control.clearFeedback()
                    // Once accepted, preserve the original synchronous save/notify/navigation order,
                    // including when saving triggers a window focus transition.
                    applyChanges()
                    fun showOpenFailure() {
                        val failure = DeferredAboutFailure(control, acceptedRevision, acceptedSequence, acceptedVisit)
                        if (!ownsAboutFailure(failure)) return
                        val shown = aboutPageCurrent() &&
                            ((lease != null && control.showPersistentFeedback(R.string.settings_about_open_failed, lease)) ||
                                control.showPersistentFeedbackWithoutReveal(R.string.settings_about_open_failed))
                        if (!shown && ownsAboutFailure(failure)) {
                            // No scheduled reveal or retry loop. A focus callback or normal pre-draw
                            // can deliver once the original page and its button are ready.
                            deferredAboutFailure = failure
                            content.invalidate()
                        }
                    }
                    try {
                        about()
                    } catch (_: ActivityNotFoundException) {
                        showOpenFailure()
                    } catch (_: SecurityException) {
                        showOpenFailure()
                    }
                }, processorFactory = aboutActionProcessorFactory,
                buttonTag = "browser_about_action", feedbackTag = "browser-about-feedback",
                onAcceptedDispatch = {
                    // A new physical action supersedes any previous deferred failure.
                    deferredAboutFailure = null
                    aboutActionSequence++
                    if (aboutPageCurrent()) {
                        aboutAcceptedRevision = navigationDraftRevision
                        aboutAcceptedSequence = aboutActionSequence
                        aboutAcceptedVisit = aboutVisitRevision
                        aboutPending = true
                    } else {
                        aboutPending = true
                        retireAboutAction()
                    }
                    aboutDispatchObserved()
                }).also {
                it.view.tag = "browser_about_action"
                tools.addView(it.view, LinearLayout.LayoutParams(-1, -2))
            }
            for (i in 0 until tools.childCount) tools.getChildAt(i).layoutParams =
                if (stackTools) LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                else LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = if (i < tools.childCount - 1) dp(8) else 0 }
            val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
            val versionText = A2uiAboutTextView(activity, "main-version", listOf(AboutTextLine("TiPlay $version", "body")),
                bodyTopPaddingDp = 0, bodyBold = true, bodyCentered = true)
            content.addView(versionText.view, LinearLayout.LayoutParams(-1, -2))
        }
        updateActions()
        updateSubscription = com.shilapi.xcertplay.update.UpdateAvailability.listen(activity.applicationContext) {
            if (!disposed && !activity.isDestroyed) refreshUpdateHint()
        }
        // Read after registering so a change during construction is not missed.
        refreshUpdateHint()
        statusWatch = BrowserSettingsStatusWatch(view) { carBluetooth.refresh(); refreshNetwork() }
        editor.scheduleRestoredEdit()
    }
    private fun refreshPhoneLabel(owningSelection: Any? = null) {
        val address = draft.phoneAddress
        val changed = phoneProjectedAddress != address
        val nameChanged = phoneProjectedName != draft.phoneName
        phoneProjectedAddress = address
        phoneProjectedName = draft.phoneName
        if (changed || nameChanged) phoneRevision++
        if ((changed || nameChanged) && iphoneOwner != null && iphoneOwner !== owningSelection) retireIphone()
        phone.updateSelection(if (address.isNullOrBlank()) null else draft.phoneName, changed)
    }
    private fun carPhoneLabel() = activity.getString(R.string.settings_car_bluetooth_choose) + " · " +
        (CarBluetoothPreference.name(activity) ?: activity.getString(R.string.settings_car_bluetooth_none))
    private fun retireCarPicker() {
        carPickerOwner = null
        carPickerDevices.clear()
        if (::carPicker.isInitialized) carPicker.retire()
    }

    private fun chooseCarPhone() {
        if (disposed) return
        retireCarPicker()
        CarBluetoothConnection.userAction()
        carPhone.clearFeedback()
        carPhoneAwaitingBluetooth = false
        if (Build.VERSION.SDK_INT >= 31 && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            when (requestSharedPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), BrowserPermissionOrigin.CAR_BLUETOOTH)) {
                RuntimePermissionLaunch.STARTED -> Unit
                RuntimePermissionLaunch.BUSY -> carPhone.showFeedback(R.string.first_use_permission_busy)
                RuntimePermissionLaunch.FAILED -> carPhone.showFeedback(R.string.first_use_permission_launch_failed)
            }
            return
        }
        val adapter = runCatching(carBluetoothAdapter).getOrNull()
        val enabled = runCatching { adapter?.isEnabled }.getOrNull()
        if (enabled != true) {
            carPhoneAwaitingBluetooth = enabled == false
            carPhone.showFeedback(if (enabled == false) R.string.settings_car_bluetooth_enable
                else R.string.settings_car_bluetooth_access_unavailable)
            return
        }
        val draftPhone = draft.phoneAddress
        val persistedPhone = DiPlayPreferences.phoneAddress(activity)
        val devices = runCatching { requireNotNull(adapter).bondedDevices.mapNotNull { device ->
            if (device.bondState != BluetoothDevice.BOND_BONDED) null else {
                val address = device.address
                if (address.equals(draftPhone, true) || address.equals(persistedPhone, true)) null
                else PairedBluetoothDevice(address, device.name)
            }
        }.sortedBy { it.name ?: "" } }.getOrNull()
        if (devices == null) {
            carPhone.showFeedback(R.string.settings_car_bluetooth_access_unavailable)
            return
        }
        val selectedAddress = CarBluetoothPreference.address(activity)
        val options = devices.map { device ->
            val id = java.util.UUID.randomUUID().toString()
            carPickerDevices[id] = device.address
            CarBluetoothOption(id, "${device.name ?: activity.getString(R.string.paired_device)} · ${device.address.takeLast(5)}")
        }
        val token = Any()
        carPickerOwner = token
        fun current() = carPickerOwner === token && carPicker.handoffCurrent() && carPhone.view.isShown
        fun refreshCarLabelAfterFailure() {
            try {
                carPhone.setLabel(carPhoneLabel())
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The outcome remains uncertain; do not claim that the value was unchanged.
            }
        }
        val opened = carPicker.open(options,
            selectedId = options.firstOrNull { carPickerDevices[it.id]?.equals(selectedAddress, true) == true }?.id,
            allowClear = selectedAddress != null,
            onSelected = selected@{ id ->
                if (!current()) return@selected
                val address = carPickerDevices[id] ?: return@selected
                if (address.equals(draft.phoneAddress, true) || address.equals(DiPlayPreferences.phoneAddress(activity), true)) {
                    carPicker.reportSelectionFailure(id, R.string.settings_car_bluetooth_not_iphone)
                    return@selected
                }
                if (CarBluetoothPreference.address(activity) != selectedAddress) {
                    carPicker.reportSelectionUncertain(id)
                    return@selected
                }
                if (!current()) return@selected
                val error = try {
                    chooseCarDevice(address)
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    refreshCarLabelAfterFailure()
                    if (current()) carPicker.reportSelectionUncertain(id)
                    return@selected
                }
                if (error != null && current()) carPicker.reportSelectionFailure(id, error)
            },
            onClear = clear@{
                if (!current()) return@clear
                if (CarBluetoothPreference.address(activity) != selectedAddress) {
                    carPicker.reportClearUncertain()
                    return@clear
                }
                if (!current()) return@clear
                try {
                    CarBluetoothPreference.save(activity, null, null, notify = carPreferenceNotify)
                    refresh()
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    refreshCarLabelAfterFailure()
                    if (current()) carPicker.reportClearUncertain()
                }
            },
            onSettings = settings@{
                if (!current()) return@settings
                try {
                    carBluetoothOpenSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: android.content.ActivityNotFoundException) {
                    if (current()) carPicker.reportSettingsFailure(R.string.settings_system_settings_unavailable)
                } catch (_: SecurityException) {
                    if (current()) carPicker.reportSettingsFailure(R.string.settings_system_settings_unavailable)
                }
            },
            onCancelled = { if (carPickerOwner === token) retireCarPicker() },
            onDismissed = { if (carPickerOwner === token) { carPickerOwner = null; carPickerDevices.clear() } },
        )
        if (!opened) retireCarPicker()
    }

    private fun iphonePageCurrent(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && view.isAttachedToWindow && view.isShown &&
        (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) == true &&
        ::phone.isInitialized && phone.view.isAttachedToWindow && phone.view.isShown

    private fun retireIphoneAction() {
        if (!iphoneActionPending) return
        iphoneActionPending = false
        if (::phone.isInitialized) phone.visibilityLost()
    }

    private fun retireIphone() {
        iphoneOwner = null
        iphoneSnapshot?.close(); iphoneSnapshot = null
        if (::iphonePicker.isInitialized) iphonePicker.retire()
        retireIphoneAction()
    }

    private fun showIphoneFeedback(message: Int, lease: A2uiLocalActionButtonView.FeedbackLease) {
        if (message == R.string.settings_iphone_bluetooth_enable) phone.showBluetoothOffFeedback(message, lease)
        else phone.showPersistentFeedback(message, lease)
    }

    private fun iphoneFailure(result: IphoneDeviceSelection): Int = when (result) {
        IphoneDeviceSelection.PermissionMissing -> R.string.settings_iphone_bluetooth_permission
        IphoneDeviceSelection.BluetoothOff -> R.string.settings_iphone_bluetooth_enable
        IphoneDeviceSelection.NoLongerPaired -> R.string.settings_iphone_bluetooth_not_paired
        IphoneDeviceSelection.Unavailable, IphoneDeviceSelection.Expired -> R.string.settings_iphone_bluetooth_access_unavailable
        is IphoneDeviceSelection.Selected -> error("Selection is not a failure")
    }

    private fun choosePhone(lease: A2uiLocalActionButtonView.FeedbackLease) {
        if (!iphonePageCurrent()) return
        retireIphone()
        if (Build.VERSION.SDK_INT >= 31 && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            val permission = Manifest.permission.BLUETOOTH_CONNECT
            val history = activity.getSharedPreferences("tiplay_permission_requests", android.content.Context.MODE_PRIVATE)
            if (history.getBoolean(permission, false) && !activity.shouldShowRequestPermissionRationale(permission)) {
                try {
                    iphoneOpenSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${activity.packageName}")))
                } catch (_: android.content.ActivityNotFoundException) {
                    phone.showPersistentFeedback(R.string.settings_system_settings_unavailable, lease)
                } catch (_: SecurityException) {
                    phone.showPersistentFeedback(R.string.settings_system_settings_unavailable, lease)
                }
            } else {
                val result = requestSharedPermissions(arrayOf(permission), BrowserPermissionOrigin.IPHONE_BLUETOOTH)
                when (result) {
                    RuntimePermissionLaunch.STARTED -> Unit
                    RuntimePermissionLaunch.BUSY -> phone.showPersistentFeedback(R.string.first_use_permission_busy, lease)
                    RuntimePermissionLaunch.FAILED -> phone.showPersistentFeedback(R.string.first_use_permission_launch_failed, lease)
                }
            }
            return
        }
        val revision = phoneRevision
        val selectedAddress = draft.phoneAddress
        val selectedName = draft.phoneName
        val result = IphoneDeviceSession.open(iphoneDeviceSource, activity.getString(R.string.paired_device), selectedAddress)
        if (!iphonePageCurrent() || revision != phoneRevision || selectedAddress != draft.phoneAddress || selectedName != draft.phoneName) {
            if (result is IphonePickerOpen.Ready) result.session.close()
            return
        }
        when (result) {
            IphonePickerOpen.PermissionMissing -> phone.showPersistentFeedback(R.string.settings_iphone_bluetooth_permission, lease)
            IphonePickerOpen.BluetoothOff -> showIphoneFeedback(R.string.settings_iphone_bluetooth_enable, lease)
            IphonePickerOpen.Unavailable -> phone.showPersistentFeedback(R.string.settings_iphone_bluetooth_access_unavailable, lease)
            is IphonePickerOpen.Ready -> {
                val token = Any()
                iphoneOwner = token
                iphoneSnapshot = result.session
                val opened = iphonePicker.open(result.options, selectedId = result.selectedId, onSelected = selected@{ id ->
                    if (iphoneOwner !== token) return@selected
                    editor.checkChanges(validateSelected = false)?.let { block ->
                        showNetworkBlock(block)
                        iphonePicker.reportSelectionFailure(id, networkBlockMessage(block))
                        return@selected
                    }
                    val selected = iphoneSnapshot?.select(id) ?: IphoneDeviceSelection.Expired
                    if (iphoneOwner !== token || !iphonePicker.handoffCurrent()) {
                        if (iphoneOwner === token) retireIphone()
                        return@selected
                    }
                    when (selected) {
                        is IphoneDeviceSelection.Selected -> {
                            iphoneSnapshot = null
                            val previousAddress = draft.phoneAddress
                            val previousName = draft.phoneName
                            val address = selected.address
                            if (draft.phoneAddress != address) changedNavigationDraft()
                            draft.phoneAddress = address
                            val name = selected.name ?: "iPhone"
                            if (draft.phoneName != name) changedNavigationDraft()
                            draft.phoneName = name
                            refreshPhoneLabel(owningSelection = token)
                            if (iphoneOwner === token && iphonePicker.handoffCurrent() && !applyChanges()) {
                                draft.phoneAddress = previousAddress
                                draft.phoneName = previousName
                                refreshPhoneLabel(owningSelection = token)
                                lastNetworkBlock?.let { phone.showPersistentFeedback(networkBlockMessage(it), lease) }
                            }
                            if (iphoneOwner === token) retireIphone()
                        }
                        else -> iphonePicker.reportSelectionFailure(id, iphoneFailure(selected))
                    }
                }, onSettings = settings@{
                    if (iphoneOwner !== token || !iphonePicker.handoffCurrent()) return@settings
                    try {
                        iphoneOpenSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                        retireIphone()
                    } catch (_: android.content.ActivityNotFoundException) {
                        if (iphoneOwner === token) iphonePicker.reportSettingsFailure(R.string.settings_system_settings_unavailable)
                    } catch (_: SecurityException) {
                        if (iphoneOwner === token) iphonePicker.reportSettingsFailure(R.string.settings_system_settings_unavailable)
                    }
                }, onCancelled = { if (iphoneOwner === token) retireIphone() }, onDismissed = {})
                if (!opened) retireIphone()
            }
        }
    }
    private fun renderNetwork() {
        fieldsGeneration++
        wifiActionPending = false
        lanWifiSettings?.dispose()
        lanWifiSettings = null
        localFieldsSurface?.dispose()
        localFieldsSurface = null
        localFieldsState = null
        lanFieldsSurface?.dispose()
        lanFieldsSurface = null
        lanFieldsState = null
        networkFields.removeAllViews()
        networkSource.refresh()
        if (draft.source == BrowserConnectionDraft.Source.LOCAL) renderLocalFields() else renderLanFields()
    }

    private fun renderLocalFields() {
        val generation = fieldsGeneration
        var activeSurface: A2uiComposeNetworkFields? = null
        fun belongs() = !disposed && !activity.isFinishing && !activity.isDestroyed &&
            generation == fieldsGeneration && draft.source == BrowserConnectionDraft.Source.LOCAL
        fun current() = belongs() && activeSurface?.canAcceptInput() == true
        val state = ComposeNetworkFieldsState(draft.localSsid, draft.localPassword, draft.localSecurity,
            nameChanged = { value ->
                if (current()) { editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL); changedNavigationDraft(); draft.localSsid = value; updateActions(); editor.scheduleEdit() }
            },
            passwordChanged = { value ->
                if (current()) { editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL, passwordEdited = true); changedNavigationDraft(); draft.localPassword = value; updateActions(); editor.scheduleEdit() }
            },
            securityChanged = { value ->
                if (current()) {
                    if (draft.localSecurity != value) editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL)
                    if (draft.localSecurity != value) changedNavigationDraft()
                    draft.localSecurity = value; renderNetwork(); applyChanges()
                }
            },
            focusLost = { if (current()) validateFields() },
            acceptInput = ::current,
            credentialsChanged = { name, password ->
                if (current()) {
                    editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL, passwordEdited = true)
                    changedNavigationDraft()
                    draft.localSsid = name
                    draft.localPassword = password
                    updateActions()
                    editor.scheduleEdit()
                }
            },
        )
        localFieldsState = state
        val privileged = HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.ROOT
        var token: LatestSettingsProbe.Token? = null
        lateinit var surface: A2uiComposeNetworkFields
        lateinit var action: ComposeLocalHotspotAction
        action = ComposeLocalHotspotAction(if (privileged) R.string.settings_hotspot_read else R.string.open_car_hotspot_settings) {
            if (current() && surface.view.isAttachedToWindow && surface.view.isShown) {
                if (!privileged) activity.startActivity(Intent("android.settings.TETHER_SETTINGS"))
                else if (!action.busy) {
                    val beforeRevision = state.editRevision
                    action.busy = true
                    action.status = R.string.settings_hotspot_reading
                    val readHotspot = hotspotReader // Background work must not capture the page or Activity.
                    token = LocalHotspotAutofill.requestRead(activity.applicationContext, replace = true,
                        onSuperseded = { action.busy = false; action.status = null },
                        reader = { app, _ -> readHotspot(app) }) { result ->
                        token = null
                        if (belongs()) {
                            action.busy = false
                            if (current()) {
                                action.status = when {
                                    result == null -> R.string.settings_hotspot_read_unavailable
                                    result.password == null -> R.string.settings_hotspot_read_incomplete
                                    state.editRevision != beforeRevision -> R.string.settings_hotspot_read_changed
                                    state.security == ManualHotspotSecurity.OPEN && result.password.isNotEmpty() ->
                                        R.string.settings_hotspot_read_security_mismatch
                                    else -> {
                                        state.applyCredentials(result.ssid, result.password)
                                        R.string.settings_hotspot_read_success
                                    }
                                }
                            } else action.status = null
                        }
                    }
                }
            }
        }
        surface = localFieldsFactory(activity, state, action) { ready ->
            if (!ready) {
                LocalHotspotAutofill.cancelRead(token)
                token = null
                action.busy = false
            }
        }
        localFieldsSurface = surface
        activeSurface = surface
        networkFields.addView(fieldsContainer(surface), LinearLayout.LayoutParams(-1, -2))
        refreshNetwork()
        refreshAddress()
    }

    private fun renderLanFields() {
        val generation = fieldsGeneration
        var activeSurface: A2uiComposeNetworkFields? = null
        fun belongs() = !disposed && !activity.isFinishing && !activity.isDestroyed &&
            generation == fieldsGeneration && draft.source == BrowserConnectionDraft.Source.LAN
        fun current() = belongs() && activeSurface?.canAcceptInput() == true
        val state = ComposeNetworkFieldsState(draft.externalSsid, draft.externalPassword, draft.externalSecurity,
            nameChanged = { value ->
                if (current()) { editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN); changedNavigationDraft(); retirePendingWifiAction(); draft.externalSsid = value; refreshNetwork(); updateActions(); editor.scheduleEdit() }
            },
            passwordChanged = { value ->
                if (current()) { editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN, passwordEdited = true); changedNavigationDraft(); retirePendingWifiAction(); draft.externalPassword = value; updateActions(); editor.scheduleEdit() }
            },
            securityChanged = { value ->
                if (current()) {
                    if (draft.externalSecurity != value) editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN)
                    if (draft.externalSecurity != value) changedNavigationDraft()
                    draft.externalSecurity = value; renderNetwork(); applyChanges()
                }
            },
            focusLost = { if (current()) validateFields() },
            acceptInput = ::current,
        )
        lanFieldsState = state
        lateinit var wifiSettings: A2uiLocalActionButtonView
        lateinit var surface: A2uiComposeNetworkFields
        var acceptedRevision: Long? = null
        fun canOpen(): Boolean = current() && activity.hasWindowFocus() && view.isAttachedToWindow && view.isShown &&
            lanWifiSettings === wifiSettings && wifiSettings.view.isAttachedToWindow && wifiSettings.view.isShown && surface.view.isShown
        wifiSettings = A2uiLocalActionButtonView(activity, LocalSettingsAction.WIFI_SETTINGS,
            onAction = action@{
                val revision = acceptedRevision
                if (!wifiActionPending || revision == null || revision != state.editRevision || !canOpen()) {
                    retirePendingWifiAction()
                    return@action
                }
                wifiActionPending = false
                acceptedRevision = null
                val lease = wifiSettings.captureFeedbackLease()
                wifiSettings.clearFeedback()
                fun showOpenFailure() {
                    if (lease != null && revision == state.editRevision && canOpen())
                        wifiSettings.showPersistentFeedback(R.string.settings_system_settings_unavailable, lease)
                }
                try {
                    openWifiSettings(Intent(Settings.ACTION_WIFI_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    showOpenFailure()
                } catch (_: SecurityException) {
                    showOpenFailure()
                }
            }, processorFactory = wifiSettingsProcessorFactory,
            buttonTag = "browser_wifi_settings_action", feedbackTag = "browser-wifi-settings-feedback",
            onAcceptedDispatch = {
                if (canOpen()) {
                    acceptedRevision = state.editRevision
                    wifiActionPending = true
                } else {
                    acceptedRevision = null
                    wifiActionPending = false
                    wifiSettings.visibilityLost()
                }
                wifiSettingsDispatchObserved()
            })
        lanWifiSettings = wifiSettings
        wifiSettings.view.tag = "browser_wifi_settings_action"
        wifiSettings.setVisible(false)
        networkFields.addView(wifiSettings.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        surface = lanFieldsFactory(activity, state) { ready ->
            if (belongs() && lanWifiSettings === wifiSettings) {
                if (!ready) wifiActionPending = false
                wifiSettings.setVisible(ready)
                spacing.normalizeSpacing(networkFields, recursive = true)
            }
        }
        lanFieldsSurface = surface
        activeSurface = surface
        networkFields.addView(fieldsContainer(surface), networkFields.indexOfChild(wifiSettings.view), LinearLayout.LayoutParams(-1, -2))
        refreshNetwork()
        refreshAddress()
    }

    private fun retireHiddenFields() {
        languageControl?.visibilityLost()
        retireIphone()
        retireCarPicker()
        if (::phone.isInitialized) phone.clearBluetoothOffFeedback()
        retireHelpAction()
        retireAboutVisit()
        retirePendingAdvanced()
        retireWifiAction()
        if (::connectionMode.isInitialized) connectionMode.visibilityLost()
        if (::networkSource.isInitialized) networkSource.visibilityLost()
        localFieldsSurface?.visibilityLost()
        lanFieldsSurface?.visibilityLost()
        carPhoneAwaitingBluetooth = false
        if (::carPhone.isInitialized) carPhone.visibilityLost()
    }

    /** Android reports effective visibility for this view, including ancestor changes. */
    private fun fieldsContainer(surface: A2uiComposeNetworkFields): LinearLayout = object : LinearLayout(activity) {
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) surface.visibilityLost()
        }
    }.apply { addView(surface.view, LinearLayout.LayoutParams(-1, -2)) }

    fun transportSelected(wireless: Boolean) {
        if (draft.allTransports) return
        if (draft.wireless != wireless) changedNavigationDraft()
        draft.wireless = wireless
        editor.wirelessPersisted()
        connectionMode.refresh()
        renderNetwork(); updateActions()
    }
    fun refresh() {
        // Refresh the address once, using the latest connection state.
        syncBrowserState()
        bootControl?.refresh()
        carBluetooth.refresh(); refreshAddress(); refreshBrowser(); refreshNetwork(); refreshPhoneLabel(); carPhone.setLabel(carPhoneLabel()); updateActions()
    }
    fun refreshNetwork() {
        val message = if (draft.source == BrowserConnectionDraft.Source.LOCAL) {
            when (com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(activity)) {
                false -> R.string.settings_hint_hotspot_off
                null -> R.string.settings_hint_hotspot_unknown
                true -> null
            }
        } else {
            val connectivity = activity.getSystemService(ConnectivityManager::class.java)
            val wifi = connectivity?.allNetworks?.any {
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } == true
            @Suppress("DEPRECATION")
            val ssid = runCatching { activity.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid }.getOrNull()
            BrowserConnectionHints.wifi(wifi, ssid, draft.externalSsid)
        }
        val visibleMessage = message.takeUnless { active &&
            (it == R.string.settings_hint_hotspot_unknown || it == R.string.settings_hint_wifi_unknown) }
        putHint("network", visibleMessage?.let(activity::getString))
        updateActions()
    }
    /** Report a saved network configuration that cannot start the wireless transport. */
    fun showNetworkConfigurationError(message: Int?) {
        putHint("network-config", message?.let(activity::getString))
    }
    /** Automatic permission launch errors belong to the page, not another action's button. */
    fun showStartupPermissionLaunchErrors(wired: Boolean, location: Boolean) {
        putHint("startup-wired-permission", if (wired) activity.getString(R.string.settings_wired_permission_launch_failed) else null)
        putHint("startup-location-permission", if (location) activity.getString(R.string.settings_location_permission_launch_failed) else null)
    }
    fun update(stage: String, hasSession: Boolean, browserReady: Boolean = true,
        problem: BrowserConnectionProblem? = null,
        browserState: BrowserCarPlayReadiness.State = if (browserReady) BrowserCarPlayReadiness.State.READY
            else BrowserCarPlayReadiness.State.DISCONNECTED) {
        val connectionChanged = (this.browserState == BrowserCarPlayReadiness.State.DISCONNECTED) !=
            (browserState == BrowserCarPlayReadiness.State.DISCONNECTED)
        this.browserReady = browserReady
        this.browserState = browserState
        if (connectionChanged) refreshAddress()
        active = hasSession
        carPlayStage = stage
        this.problem = problem
        refreshNetwork()
    }
    private fun updateReceiverStatus() {
        val carPlayDisabled = BrowserCarPlaySettings.disabled(activity)
        val receiver = receiverStatus(if (carPlayDisabled) activity.getString(R.string.settings_carplay_disabled) else carPlayStage)
        val browser = when (browserState) {
            BrowserCarPlayReadiness.State.DISCONNECTED -> R.string.settings_browser_waiting_connection
            BrowserCarPlayReadiness.State.PROBING -> R.string.settings_browser_video_probing
            BrowserCarPlayReadiness.State.UNSUPPORTED -> if (carPlayDisabled) R.string.settings_browser_connected
                else R.string.settings_browser_video_unsupported
            BrowserCarPlayReadiness.State.READY -> null
        }
        status.text = browser?.let { activity.getString(it) + " | " + receiver } ?: receiver
    }
    private fun receiverStatus(carPlay: String): String {
        val airPlay = activity.getString(BrowserReceiverPresentation.airPlayTitle(
            AirPlayReceiverService.state, AirPlayReceiverSettings.isDisabled(activity)))
        return if (TeslaBrowserLink.airPlayActive && !BrowserCarPlaySettings.disabled(activity))
            airPlay + " | " + activity.getString(R.string.settings_carplay_waiting_airplay_status)
        else carPlay + " | " + airPlay
    }
    private fun syncBrowserState(): Boolean {
        val snapshot = browserSnapshotSource?.invoke()
            ?: browserStateSource?.invoke()?.let { BrowserCarPlayReadiness.Snapshot(it) }
            ?: return false
        val current = snapshot.state
        airPlayMirrorCodecsUnsupported = snapshot.airPlayMirrorCodecsUnsupported
        val connectionChanged = (browserState == BrowserCarPlayReadiness.State.DISCONNECTED) !=
            (current == BrowserCarPlayReadiness.State.DISCONNECTED)
        browserReady = current == BrowserCarPlayReadiness.State.READY
        browserState = current
        return connectionChanged
    }

    private fun refreshUpdateHint() {
        val installedVersion = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull()
        val update = installedVersion?.let { com.shilapi.xcertplay.update.UpdateAvailability.available(activity, it) }
        putHint("update", if (update == null) null else activity.getString(R.string.settings_update_available_version, update.tagName))
    }

    private fun updateActions() {
        if (syncBrowserState()) refreshAddress()
        updateReceiverStatus()
        refreshUpdateHint()
        putHint("debug", if (DiagnosticLogPolicy.level == DiagnosticLogLevel.DEBUG)
            activity.getString(R.string.settings_hint_debug_enabled) else null)
        val disabled = BrowserCarPlaySettings.disabled(activity)
        val currentProblem = problem?.takeIf {
            !disabled && !active && (it != BrowserConnectionProblem.FAILED || (browserReady && !TeslaBrowserLink.airPlayActive))
        }
        putHint("session", currentProblem?.message?.let(activity::getString))
        putHint("airplay-mirror", if (!AirPlayReceiverSettings.isDisabled(activity) && airPlayMirrorCodecsUnsupported)
            activity.getString(R.string.settings_airplay_mirror_codec_unavailable) else null)
        putHint("browser-open", if (browserState == BrowserCarPlayReadiness.State.DISCONNECTED)
            activity.getString(R.string.settings_hint_browser_open, activity.getString(R.string.settings_tesla_browser)) else null)
        if (phone.bluetoothSettingsOffered &&
            (Build.VERSION.SDK_INT < 31 || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)) {
            val bluetoothEnabled = try {
                activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
            } catch (_: SecurityException) { null }
            if (bluetoothEnabled == true) phone.clearBluetoothOffFeedback()
        }
        val showPhone = draft.wireless && (setupOnly || !disabled)
        if (!showPhone && (phone.view.visibility == View.VISIBLE || iphoneOwner != null)) {
            retireIphone()
            phone.clearBluetoothOffFeedback()
        }
        phone.view.visibility = if (showPhone) View.VISIBLE else View.GONE
        val showCarPhone = !disabled && !BrowserCarPlayAudioSettings.disabled(activity)
        carPhone.setVisible(showCarPhone)
        carPhone.setLabel(carPhoneLabel())
        if (!showCarPhone) { carPhoneAwaitingBluetooth = false; retireCarPicker() }
        if (carPhoneAwaitingBluetooth &&
            runCatching { carBluetoothAdapter()?.isEnabled }.getOrNull() == true) {
            carPhoneAwaitingBluetooth = false
            carPhone.clearFeedback()
        }
        val phoneMessage = if (phone.view.visibility == View.VISIBLE && !active) when {
            // Suppress the wireless hint only when the host uses wired transport
            // and the USB device used by its All-mode policy is still present.
            draft.allTransports &&
                runCatching { usbPresence(activity) }.getOrNull() == true &&
                runCatching { browserTransportSource() }.getOrNull() ==
                    com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRED -> null
            // An explicit wireless connection cannot select a paired phone while
            // Bluetooth is off. All mode may currently be using USB instead.
            !draft.allTransports && draft.phoneAddress.isNullOrBlank() &&
                (Build.VERSION.SDK_INT < 31 || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) &&
                runCatching { activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull() == false -> R.string.settings_hint_bluetooth
            draft.phoneAddress.isNullOrBlank() -> R.string.settings_hint_phone_wireless
            draft.allTransports -> null // Do not infer Bluetooth state for the current All-mode transport.
            Build.VERSION.SDK_INT >= 31 && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED -> null
            runCatching { activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull() == false -> R.string.settings_hint_bluetooth
            else -> null
        } else null
        putHint("phone", phoneMessage?.let(activity::getString))
        val bluetoothHint = if (disabled) null else if (BrowserCarPlayAudioSettings.disabled(activity))
            R.string.settings_hint_iphone_car_audio else when (carBluetooth.selectedState(CarBluetoothPreference.address(activity))) {
            CarBluetoothStatus.State.CONNECTED -> null
            CarBluetoothStatus.State.NOT_SELECTED -> R.string.settings_car_bluetooth_not_selected
            CarBluetoothStatus.State.ROUTE_UNVERIFIED -> R.string.settings_car_bluetooth_route_unknown
            CarBluetoothStatus.State.DISCONNECTED -> if (CarBluetoothConnection.attempt == CarBluetoothConnection.Attempt.FAILED)
                R.string.settings_car_bluetooth_connect_failed else if (!CarBluetoothConnection.supportsAutomaticConnection(activity, CarBluetoothPreference.address(activity)))
                R.string.settings_car_bluetooth_manual else R.string.settings_car_bluetooth_disconnected
            CarBluetoothStatus.State.UNKNOWN -> if (CarBluetoothConnection.attempt == CarBluetoothConnection.Attempt.FAILED)
                R.string.settings_car_bluetooth_connect_failed else R.string.settings_hint_car_bluetooth_unknown
            CarBluetoothStatus.State.VERIFY_AUDIO_DEVICE -> R.string.settings_hint_car_bluetooth_verify
        }
        putHint("car-bluetooth", bluetoothHint?.let(activity::getString))
        val missing = BrowserPermissionStatus.missingLabels(activity)
        putHint("permissions", if (missing.isEmpty()) null else activity.getString(
            R.string.settings_hint_permissions_missing, missing.joinToString(" / ") { activity.getString(it) },
            activity.getString(R.string.onboarding_help)))
        spacing.normalizeSpacing(content, recursive = true)
    }

    /** A rebuilt card receives a new token; old asynchronous observations cannot overwrite it. */
    private fun newHintReporter(owner: String): (String, String?) -> Unit {
        val generation = (hintGenerations[owner] ?: 0) + 1
        hintGenerations[owner] = generation
        hintMessages.keys.removeAll { it.startsWith("$owner/") }
        renderHints()
        return { cause, message ->
            if (!disposed && hintGenerations[owner] == generation) putHint("$owner/$cause", message)
        }
    }

    private fun putHint(cause: String, message: String?) {
        if (hintMessages[cause] == message) return
        if (message.isNullOrBlank()) hintMessages.remove(cause) else hintMessages[cause] = message
        renderHints()
    }

    private fun renderHints() {
        fun priority(key: String) = when {
            key == "permissions" || key == "browser/permission" || key == "browser/service" -> 0
            key == "session" -> 1
            key == "network" || key == "network-config" -> 2
            key.startsWith("address/") -> 3
            key == "browser-open" -> 5
            else -> 4
        }
        val visible = hintMessages.entries.asSequence()
            .filter { !setupOnly || it.key == "network" || it.key == "network-config" || it.key == "restored-selection" ||
                it.key == "startup-wired-permission" || it.key == "startup-location-permission" }
            .sortedBy { priority(it.key) }
            .distinctBy { it.value }
            .map { it.key to it.value }
            .toList()
        hints.update(visible)
        spacing.normalizeSpacing(content, recursive = true)
    }

    private fun networkBlockMessage(block: BrowserConnectionEditor.Block): Int = when (block) {
        is BrowserConnectionEditor.Block.Invalid -> R.string.settings_network_pending_invalid
        is BrowserConnectionEditor.Block.Conflict -> R.string.settings_network_pending_conflict
        is BrowserConnectionEditor.Block.Restored -> R.string.settings_network_restored_review
        is BrowserConnectionEditor.Block.PasswordReview -> R.string.settings_network_password_review
    }

    /** Explain a failed commit without exposing either saved or pending network values. */
    private fun showNetworkBlock(block: BrowserConnectionEditor.Block) {
        if (block.source != draft.source) {
            if (::networkSource.isInitialized) networkSource.showError(networkBlockMessage(block), block.source)
            return
        }
        val local = block.source == BrowserConnectionDraft.Source.LOCAL
        val state = (if (local) localFieldsState else lanFieldsState) ?: return
        val name = if (local) draft.localSsid else draft.externalSsid
        val nameInvalid = name.isBlank() || name.encodeToByteArray().size > 32 || '\u0000' in name
        val message = activity.getString(when (block) {
            is BrowserConnectionEditor.Block.Invalid -> block.messageRes
            is BrowserConnectionEditor.Block.Conflict -> R.string.settings_network_pending_conflict
            is BrowserConnectionEditor.Block.Restored -> R.string.settings_network_restored_review
            is BrowserConnectionEditor.Block.PasswordReview -> R.string.settings_network_password_review
        })
        if (block is BrowserConnectionEditor.Block.PasswordReview) {
            state.showErrors(null, message)
        } else if (block !is BrowserConnectionEditor.Block.Invalid || nameInvalid) {
            state.showErrors(message, null)
        } else {
            state.showErrors(null, message)
        }
    }

    private fun validateFields() {
        // USB does not require wireless settings, but edited credentials still must
        // remain visibly invalid until they can be saved safely.
        val pending = editor.checkChanges(validateSelected = false)
        if (pending != null && pending.source == draft.source) {
            showNetworkBlock(pending)
            return
        }
        val local = draft.source == BrowserConnectionDraft.Source.LOCAL
        val state = (if (local) localFieldsState else lanFieldsState) ?: return
        val name = if (local) draft.localSsid else draft.externalSsid
        val nameInvalid = name.isBlank() || name.encodeToByteArray().size > 32 || '\u0000' in name
        val message = draft.validationError()?.let(activity::getString)
        state.showErrors(if (nameInvalid) message else null, if (nameInvalid) null else message)
    }
    private fun helpPageCurrent(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && view.isAttachedToWindow && view.isShown &&
        helpControl?.view?.isAttachedToWindow == true && helpControl?.view?.isShown == true

    /** Numeric revision only: never retain or serialize draft contents for an action. */
    private fun changedNavigationDraft() {
        navigationDraftRevision++
        deferredAboutFailure = null
        if (helpPending) retireHelpAction()
        if (aboutPending) retireAboutAction()
    }

    private fun retireHelpAction() {
        helpPending = false
        helpAcceptedRevision = null
        helpControl?.visibilityLost()
    }

    private fun aboutPageCurrent(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && view.isAttachedToWindow && view.isShown &&
        aboutControl?.view?.isAttachedToWindow == true && aboutControl?.view?.isShown == true

    private fun ownsAboutFailure(failure: DeferredAboutFailure): Boolean =
        !disposed && !activity.isFinishing && !activity.isDestroyed &&
        failure.control === aboutControl && failure.revision == navigationDraftRevision &&
        failure.sequence == aboutActionSequence && failure.visit == aboutVisitRevision &&
        view.isAttachedToWindow && view.isShown && failure.control.view.isAttachedToWindow &&
        failure.control.view.isShown && advancedLifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun deliverDeferredAboutFailure() {
        val failure = deferredAboutFailure ?: return
        if (!ownsAboutFailure(failure)) {
            if (deferredAboutFailure === failure) deferredAboutFailure = null
            return
        }
        if (!aboutPageCurrent()) return
        val shown = failure.control.showPersistentFeedbackWithoutReveal(R.string.settings_about_open_failed)
        if (shown && deferredAboutFailure === failure) deferredAboutFailure = null
    }

    private fun retireAboutAction() {
        if (!aboutPending) return
        aboutPending = false
        aboutAcceptedRevision = null
        aboutAcceptedSequence = null
        aboutAcceptedVisit = null
        aboutControl?.visibilityLost()
    }

    private fun retireAboutVisit() {
        aboutVisitRevision++
        deferredAboutFailure = null
        retireAboutAction()
    }

    private fun advancedPageCurrent(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && view.isAttachedToWindow && view.isShown &&
        advancedControl?.view?.isAttachedToWindow == true && advancedControl?.view?.isShown == true

    private fun retirePendingAdvanced() {
        if (!advancedPending) return
        advancedPending = false
        advancedControl?.visibilityLost()
    }

    private fun retirePendingWifiAction() {
        if (!wifiActionPending) return
        wifiActionPending = false
        lanWifiSettings?.visibilityLost()
    }

    private fun retireWifiAction() {
        wifiActionPending = false
        lanWifiSettings?.visibilityLost()
    }

    private fun removeAdvancedObserver() {
        advancedObserver?.takeIf { it.isAlive }?.let { observer ->
            observer.removeOnWindowFocusChangeListener(advancedWindowFocusListener)
            observer.removeOnPreDrawListener(aboutFeedbackPreDraw)
        }
        advancedObserver = null
    }

    private fun applyChanges(): Boolean {
        lastNetworkBlock = null
        return editor.applyChanges()
    }
    fun dispose() {
        if (disposed) return
        disposed = true
        pairingControl?.dispose(); pairingControl = null
        endpointControl?.dispose(); endpointControl = null
        localNetworkControl?.dispose(); localNetworkControl = null
        hotspotMethodControl?.dispose(); hotspotMethodControl = null
        hotspotAuthorizationCleanup?.invoke(); hotspotAuthorizationCleanup = null
        retireIphone()
        if (::iphonePicker.isInitialized) iphonePicker.dispose()
        if (::phone.isInitialized) phone.dispose()
        retirePendingAdvanced()
        retireHelpAction()
        retireAboutVisit()
        advancedLifecycle?.removeObserver(advancedLifecycleObserver)
        removeAdvancedObserver()
        advancedControl?.dispose(); advancedControl = null
        helpControl?.dispose(); helpControl = null
        aboutControl?.dispose(); aboutControl = null
        languageControl?.dispose(); languageControl = null
        editor.dispose()
        diagnosticPendingWatch?.close(); diagnosticPendingWatch = null
        diagnosticPendingControl?.dispose(); diagnosticPendingControl = null
        hints.dispose()
        retireCarPicker()
        if (::carPicker.isInitialized) carPicker.dispose()
        networkSource.dispose()
        connectionMode.dispose()
        bootControl?.dispose()
        localFieldsSurface?.dispose()
        localFieldsSurface = null
        localFieldsState = null
        wifiActionPending = false
        lanWifiSettings?.dispose()
        lanWifiSettings = null
        lanFieldsSurface?.dispose()
        lanFieldsSurface = null
        lanFieldsState = null
        updateSubscription?.close(); updateSubscription = null
        carPhone.dispose()
        statusWatch?.close(); carBluetooth.close(); receiverSubscription.close()
    }
    fun applyPendingEdits() { applyChanges() }
}
