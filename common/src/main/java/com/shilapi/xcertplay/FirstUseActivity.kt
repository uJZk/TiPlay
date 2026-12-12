package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import java.util.UUID
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.update.BackgroundUpdateScheduler

/** First-use viewport; the revision observes every actual position change synchronously. */
internal class FirstUseScrollView(context: Context) : ScrollView(context) {
    var scrollRevision: Long = 0L
        private set

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        if (l != oldl || t != oldt) scrollRevision++
        super.onScrollChanged(l, t, oldl, oldt)
    }
}

/** Check current Android permissions before handing over to the receiver host. */
class FirstUseActivity : ComponentActivity() {
    companion object {
        const val REVIEW = "review_first_use"
        private const val PREFS = "tiplay_first_use"
        private const val COMPLETED = "setup_completed"
    }

    internal var scheduleOpenUpdateCheck: (Context) -> Unit = BackgroundUpdateScheduler::schedule
    internal var permissionSummaryProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog) ->
        androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog ->
            androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog))
        }
    internal var continueActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var missingConfirmationProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var continueDispatchObserved: () -> Unit = {}
    internal var primaryActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var primaryDispatchObserved: () -> Unit = {}
    internal var primaryStalePost: (View, Runnable) -> Boolean = { host, task -> host.post(task) }
    internal var vpnActionProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var openPermissionSettings: (Intent) -> Unit = { startActivity(it) }
    private val appSettingsLaunchers = mutableSetOf<ActivityResultLauncher<Intent>>()
    internal var launchAppPermissionSettings: (Intent, () -> Unit) -> Unit = { intent, returned ->
        lateinit var launcher: ActivityResultLauncher<Intent>
        launcher = activityResultRegistry.register("first-use-settings-${UUID.randomUUID()}",
            ActivityResultContracts.StartActivityForResult()) {
            try { returned() } finally {
                appSettingsLaunchers.remove(launcher)
                launcher.unregister()
                // AndroidX removes its in-flight key after the callback returns.
                Handler(Looper.getMainLooper()).post { launcher.unregister() }
            }
        }
        appSettingsLaunchers.add(launcher)
        try {
            launcher.launch(intent)
        } catch (error: RuntimeException) {
            appSettingsLaunchers.remove(launcher)
            launcher.unregister()
            throw error
        }
    }
    internal var batteryProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var bluetoothProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var notificationProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var locationProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var nearbyProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog, interceptor ->
        androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    }
    internal var notificationDispatchObserved: () -> Unit = {}
    private val reviewing get() = intent.getBooleanExtra(REVIEW, false)
    private var permissions: BrowserPermissionsPage? = null
    private var permissionStatus: A2uiPermissionSummaryView? = null
    private var primaryAction: A2uiFirstUsePrimaryActionView? = null
    private var finishLater: A2uiLocalActionButtonView? = null
    private var vpnButton: A2uiVpnAuthorizationView? = null
    private var pendingVpnConsent: Any? = null
    private data class ConfirmationState(val runtimeMissing: Set<String>, val permissions: List<Boolean>,
        val allGranted: Boolean, val vpnRequired: Boolean, val vpnGranted: Boolean)
    private data class PrimarySnapshot(val runtime: List<BrowserPermissionsPage.RuntimeGroupState>,
        val confirmation: ConfirmationState)
    private var confirmationState: ConfirmationState? = null
    private var confirmation: A2uiMissingPermissionsConfirmationView? = null
    private var setupCompleted = false
    private val runtimePermissionGate = FirstUseRuntimePermissionGate()
    private val runtimePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val completion = runtimePermissionGate.complete(result)
        refresh()
        val primaryResult = completion != null && permissions?.runtimePermissionResult(completion) == true
        if (primaryResult) reportPrimaryPermissionResult()
    }
    internal var launchRuntimePermissions: (Array<String>) -> Unit = { runtimePermissions.launch(it) }
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val requested = pendingVpnConsent != null
        pendingVpnConsent = null
        val granted = if (requested) runCatching { prepareVpn() == null } else null
        refresh(granted?.getOrNull())
        if (requested && !isFinishing && !isDestroyed) {
            granted?.onSuccess { vpnButton?.showAuthorizationResult(it) }
                ?.onFailure { vpnButton?.showError() }
        }
    }
    internal var prepareVpn: () -> Intent? = { CarPlayVpnService.prepare(this) }
    internal var launchVpnConsent: (Intent) -> Unit = { vpnConsent.launch(it) }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_TiPlayNative)
        super.onCreate(savedInstanceState)
        if (!reviewing && getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(COMPLETED, false)) {
            // This launcher finishes before onResume; schedule before the fast redirect.
            BackgroundUpdateScheduler.scheduleSafely(applicationContext, scheduleOpenUpdateCheck)
            openMain()
            return
        }
        BrowserSettingsPolicy.activate(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) {
            BackgroundUpdateScheduler.scheduleSafely(applicationContext, scheduleOpenUpdateCheck)
        }
        val primaryResult = permissions?.resumedFromSettings() == true
        refresh()
        if (primaryResult) reportPrimaryPermissionResult()
        primaryAction?.showQueuedPermissionResult()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val settingsResult = permissions?.settingsWindowFocusChanged(hasFocus)
        if (settingsResult != null) {
            refresh(null, preserveConfirmation = true)
            if (settingsResult) reportPrimaryPermissionResult()
        }
        // Moving focus to the confirmation dialog must not close that dialog,
        // but it does revoke every click queued on the underlying page.
        if (!hasFocus) {
            primaryAction?.retire()
            finishLater?.visibilityLost()
        } else primaryAction?.showQueuedPermissionResult()
    }

    override fun onPause() {
        permissions?.settingsWindowFocusChanged(false)
        confirmationState = null
        confirmation?.dismiss()
        primaryAction?.retire()
        finishLater?.visibilityLost()
        super.onPause()
    }

    private fun render() {
        val ui = TiPlayNativeUi(this)
        val spacing = BrowserNativeSettingsUi(this)
        ui.applyWindow(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            spacing.pagePadding(this)
            setBackgroundColor(ui.background)
            ui.protectSystemInsets(this)
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun label(text: String, heading: Boolean = false): View {
            val surface = A2uiAboutTextView(this, if (heading) "first-use-help-heading" else "first-use-help-body",
                listOf(AboutTextLine(text, if (heading) "h3" else "body")), bodyTopPaddingDp = 0)
            return surface.view.also {
                if (heading) spacing.field(it)
                content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(16) })
            }
        }
        permissionStatus = A2uiPermissionSummaryView(this, permissionSummaryProcessorFactory).also {
            content.addView(it.view.also(spacing::field), LinearLayout.LayoutParams(-1, -2))
        }
        label(getString(R.string.onboarding_help), true)
        label(getString(R.string.onboarding_permissions_body))
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(controls.also(spacing::field))
        permissions = BrowserPermissionsPage(this, controls, openSettings = { openPermissionSettings(it) },
            openAppPermissionSettings = { intent, returned -> launchAppPermissionSettings(intent, returned) },
            onAppPermissionSettingsReturned = { primary ->
                refresh(null, preserveConfirmation = true)
                if (primary) reportPrimaryPermissionResult()
            },
            runtimeGate = runtimePermissionGate,
            onPrimaryResultFailure = { primaryAction?.showAsyncRequestFailure() },
            onPrimaryResultCanceled = { primaryAction?.showAsyncRequestCanceled() },
            onRuntimeRequestDispatched = { refresh() },
            batteryProcessorFactory = batteryProcessorFactory,
            bluetoothProcessorFactory = bluetoothProcessorFactory,
            notificationProcessorFactory = notificationProcessorFactory,
            notificationDispatchObserved = { notificationDispatchObserved() },
            locationProcessorFactory = locationProcessorFactory,
            nearbyProcessorFactory = nearbyProcessorFactory) { launchRuntimePermissions(it) }
        if (needsVpn()) vpnButton = A2uiVpnAuthorizationView(this, canInvoke = { needsVpn() && pendingVpnConsent == null }, request = {
            vpnButton?.clearError()
            runCatching { prepareVpn() }.onSuccess { consent ->
                if (consent != null) {
                    val ticket = Any()
                    pendingVpnConsent = ticket
                    runCatching { launchVpnConsent(consent) }.onFailure {
                        // A fake or custom launcher may deliver its callback synchronously.
                        if (pendingVpnConsent === ticket) {
                            pendingVpnConsent = null
                            vpnButton?.showError()
                        }
                    }
                } else {
                    refresh(true)
                    vpnButton?.showAuthorizationResult(true)
                }
            }.onFailure { vpnButton?.showError() }
        }, processorFactory = vpnActionProcessorFactory).also {
            controls.addView(it.view, LinearLayout.LayoutParams(-1, -2))
        }
        spacing.normalizeSpacing(content, recursive = true)
        root.addView(FirstUseScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val navigation = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ui.dp(16), 0, 0)
            tag = "onboarding_navigation"
        }
        root.addView(navigation, LinearLayout.LayoutParams(-1, -2))
        lateinit var primary: A2uiFirstUsePrimaryActionView
        primary = A2uiFirstUsePrimaryActionView(this, readSnapshot = ::readPrimarySnapshot,
            onAction = { intent ->
                when (intent) {
                    FirstUsePrimaryIntent.REQUEST -> permissions?.requestMissingPermissions(
                        stillCurrent = { primaryAction?.currentAction() == true },
                        onBusy = { primaryAction?.showBusy() },
                        onSettingsFailure = { primaryAction?.showSettingsFailure() },
                        onRequestFailure = { refresh(); primaryAction?.showAsyncRequestFailure() })
                    FirstUsePrimaryIntent.FINISH -> finishOrConfirm()
                }
            }, onStale = {
                if (primaryAction === primary && confirmation?.isShowing() != true) refresh()
            }, postStale = { host, task -> primaryStalePost(host, task) },
            processorFactory = primaryActionProcessorFactory,
            onAcceptedDispatch = { primaryDispatchObserved() })
        primaryAction = primary.also {
            it.view.tag = "onboarding_primary_action"
            navigation.addView(it.view, LinearLayout.LayoutParams(-1, -2))
        }
        finishLater = A2uiLocalActionButtonView(this, LocalSettingsAction.ONBOARDING_CONTINUE, onAction = {
            // A click may have waited in the A2UI processor while permissions were granted.
            if (finishLater?.view?.visibility == View.VISIBLE && permissions?.missingRuntimePermissions()?.isNotEmpty() == true)
                finishOrConfirm()
        }, processorFactory = continueActionProcessorFactory, onAcceptedDispatch = { continueDispatchObserved() }).also {
            it.view.tag = "onboarding_continue_action"
            navigation.addView(it.view, LinearLayout.LayoutParams(-1, -2))
        }
        BrowserNativeSettingsUi(this).normalizeSpacing(navigation)
        confirmation = A2uiMissingPermissionsConfirmationView(this, stillCurrent = {
            confirmationState?.let { it == readConfirmationState() } == true
        }, stale = {
            confirmationState = null
            refresh()
        }, confirm = {
            confirmationState = null
            completeSetup()
        }, processorFactory = missingConfirmationProcessorFactory).also {
            root.addView(it.view, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(root)
        refresh()
    }

    private fun needsVpn() = BrowserPermissionStatus.needsUsbCarPlayVpn(this)
    private fun vpnGranted() = runCatching { prepareVpn() == null }.getOrDefault(false)

    private fun reportPrimaryPermissionResult() {
        permissions?.missingRuntimePermissions()?.size?.let { primaryAction?.reportPermissionResult(it) }
    }

    private fun refresh() = refresh(null)

    private fun refresh(vpnStatus: Boolean?, preserveConfirmation: Boolean = false) {
        if (!preserveConfirmation || confirmationState != readConfirmationState()) {
            confirmationState = null
            confirmation?.dismiss()
        }
        permissions?.let { page ->
            page.refresh()
            val count = page.missingRuntimePermissions().size
            permissionStatus?.text = if (count == 0) getString(R.string.onboarding_permissions_ready)
                else getString(R.string.onboarding_permissions_missing, count)
            readPrimarySnapshotForStatus(vpnStatus)?.let { snapshot ->
                val missing = snapshot.confirmation.runtimeMissing.isNotEmpty()
                primaryAction?.publish(if (missing) R.string.onboarding_grant_missing else R.string.onboarding_finish,
                    if (missing) FirstUsePrimaryIntent.REQUEST else FirstUsePrimaryIntent.FINISH, snapshot)
            }
            finishLater?.setVisible(count > 0)
            primaryAction?.view?.parent?.let { BrowserNativeSettingsUi(this).normalizeSpacing(it as LinearLayout) }
        }
        vpnButton?.refresh(vpnStatus ?: vpnGranted())
    }

    override fun onDestroy() {
        appSettingsLaunchers.forEach { it.unregister() }
        appSettingsLaunchers.clear()
        pendingVpnConsent = null
        confirmationState = null
        confirmation?.dispose()
        confirmation = null
        primaryAction?.dispose()
        primaryAction = null
        permissions?.dispose()
        permissions = null
        finishLater?.dispose()
        finishLater = null
        vpnButton?.dispose()
        vpnButton = null
        super.onDestroy()
    }

    private fun readConfirmationState(): ConfirmationState? = readConfirmationStateForStatus(null)

    private fun readConfirmationStateForStatus(vpnStatus: Boolean?): ConfirmationState? {
        val page = permissions ?: return null
        val required = needsVpn()
        return ConfirmationState(page.missingRuntimePermissions().toSet(), page.confirmationSnapshot(), page.allGranted(),
            required, !required || (vpnStatus ?: vpnGranted()))
    }

    private fun readPrimarySnapshot(): PrimarySnapshot? = readPrimarySnapshotForStatus(null)

    private fun readPrimarySnapshotForStatus(vpnStatus: Boolean?): PrimarySnapshot? {
        if (setupCompleted || isFinishing || isDestroyed) return null
        val page = permissions ?: return null
        val runtime = page.primaryRuntimeSnapshot()
        val confirmation = readConfirmationStateForStatus(vpnStatus) ?: return null
        return PrimarySnapshot(runtime, confirmation)
    }

    private fun finishOrConfirm() {
        if (setupCompleted || isFinishing || isDestroyed || !hasWindowFocus() ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val state = readConfirmationState() ?: return
        if (!state.allGranted || !state.vpnGranted) {
            if (confirmation?.show() == true) {
                confirmationState = state
                primaryAction?.retire()
                // Neither an older click nor a duplicate may reopen this decision later.
                finishLater?.visibilityLost()
            }
        } else completeSetup()
    }

    private fun completeSetup() {
        if (setupCompleted || isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        setupCompleted = true
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(COMPLETED, true).apply()
        BrowserSettingsChanges.apply(this)
        if (reviewing) finish() else openMain()
    }

    private fun openMain() {
        startActivity(CarPlaySettingsNavigation.mainIntent(this))
        // The singleTask host has a separate affinity. Finishing its launcher root alone
        // leaves an empty, black task card on some Android launchers.
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }
}
