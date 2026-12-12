package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ScrollView
import androidx.core.widget.NestedScrollView
import androidx.annotation.StringRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentState
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor

/** Only these host-owned actions can be represented by this local button. */
internal enum class LocalSettingsAction(val surfaceId: String, val eventName: String, @param:StringRes val label: Int) {
    BACK("advanced-back", "navigate_back", R.string.back),
    ABOUT_BACK("about-back", "navigate_back", R.string.back),
    ONBOARDING_CONTINUE("onboarding-continue", "continue_setup", R.string.onboarding_continue),
    MAIN_ADVANCED("browser-main-advanced", "open_advanced", R.string.settings_advanced),
    MAIN_HELP("browser-main-help", "open_help", R.string.onboarding_help),
    MAIN_ABOUT("browser-main-about", "open_about", R.string.about),
    WIFI_SETTINGS("browser-wifi-settings", "open_wifi_settings", R.string.settings_external_ap_wifi),
    FORGET_AIRPLAY("advanced-forget-airplay", "forget_airplay", R.string.settings_forget_airplay_devices),
    DIAGNOSTIC_PENDING("diagnostic-pending", "open_pending_diagnostic", R.string.settings_diagnostic_pending),
    LOCAL_NETWORK_PERMISSION("local-network-permission", "allow_local_network", R.string.settings_browser_local_network_allow),
    LOCAL_NETWORK_SETTINGS("local-network-settings", "open_local_network_settings", R.string.settings_local_network_open_settings),
    CHOOSE_IPHONE("main-iphone", "choose_iphone", R.string.choose_iphone),
    IPHONE_BLUETOOTH_SETTINGS("iphone-bluetooth-settings", "open_iphone_bluetooth_settings", R.string.settings_car_bluetooth_open_settings),
    CHOOSE_CAR_BLUETOOTH("main-car-bluetooth", "choose_car_bluetooth", R.string.settings_car_bluetooth_choose),
    UPDATE_INSTALL("about-update-install", "install_update", R.string.settings_update_install_retry),
    HOTSPOT_SHIZUKU("hotspot-authorization-shizuku", "authorize_hotspot_shizuku", R.string.settings_hotspot_shizuku_allow),
    HOTSPOT_VPN("hotspot-authorization-vpn", "authorize_hotspot_vpn", R.string.settings_hotspot_vpn_allow),
}

/** A locally handled, single-purpose A2UI action; it never exports an event or model. */
internal class A2uiLocalActionButtonView(
    private val activity: Activity,
    private val action: LocalSettingsAction,
    private val onAction: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val feedbackScheduler: LocalFeedbackScheduler = MainThreadFeedbackScheduler(),
    private val feedbackTimeoutMillis: (Activity) -> Long = ::recommendedFeedbackTimeout,
    private val postReveal: (View, Runnable) -> Unit = { host, task -> host.post(task) },
    private val buttonTag: String? = null,
    private val buttonSuffix: @Composable () -> Unit = {},
    private val feedbackTag: String = "local-action-feedback",
    private val onAcceptedDispatch: () -> Unit = {},
    private val onBindingReady: () -> Unit = {},
    private val beforeLocalDispatch: () -> Boolean = { true },
) {
    private val inlineFeedback = LocalInlineFeedback(activity, { view }, { !disposed && actionLifecycleReady() },
        { activeBinding === it }, feedbackScheduler, feedbackTimeoutMillis, postReveal, feedbackTag)
    private var pendingClick: LocalInlineFeedback.ClickViewport? = null
    private var actionInFlight = false
    private var actionEnabled by mutableStateOf(true)
    private var actionRevision = 0L
    private var pendingActionRevision: Long? = null
    private var deliveringAction = false
    private var activeBinding: Any? = null
    private var bindingEpoch by mutableStateOf(0L)
    private var displayedLabel by mutableStateOf(activity.getString(action.label))
    private var disposed by mutableStateOf(false)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val feedbackAction = action == LocalSettingsAction.FORGET_AIRPLAY || action == LocalSettingsAction.LOCAL_NETWORK_PERMISSION ||
        action == LocalSettingsAction.LOCAL_NETWORK_SETTINGS ||
        action == LocalSettingsAction.CHOOSE_CAR_BLUETOOTH || action == LocalSettingsAction.UPDATE_INSTALL ||
        action == LocalSettingsAction.MAIN_ADVANCED || action == LocalSettingsAction.MAIN_HELP ||
        action == LocalSettingsAction.MAIN_ABOUT ||
        action == LocalSettingsAction.WIFI_SETTINGS || action == LocalSettingsAction.CHOOSE_IPHONE ||
        action == LocalSettingsAction.IPHONE_BLUETOOTH_SETTINGS ||
        action == LocalSettingsAction.ONBOARDING_CONTINUE || action == LocalSettingsAction.HOTSPOT_SHIZUKU ||
        action == LocalSettingsAction.HOTSPOT_VPN
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (feedbackAction && event == Lifecycle.Event.ON_PAUSE) visibilityLost()
    }

    val view: ComposeView = ComposeView(activity).apply {
        val hostView = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (feedbackAction) lifecycle?.addObserver(lifecycleObserver)
                inlineFeedback.attach(v)
            }
            override fun onViewDetachedFromWindow(v: View) {
                lifecycle?.removeObserver(lifecycleObserver)
                inlineFeedback.detach()
                if (activeBinding != null) bindingEpoch++
                activeBinding = null
                pendingClick = null
                actionInFlight = false
            }
        })
        setContent {
            if (!disposed) {
                val epoch = bindingEpoch
                val catalog = remember(activity, epoch) { backButtonCatalog(activity,
                    beforeDispatch = if (feedbackAction) ({ buttonAction ->
                        val event = buttonAction["event"] as? Map<*, *>
                        if (event?.get("name") == action.eventName) beforeLocalDispatch() && beginAction(epoch) else true
                    }) else null,
                    buttonEnabled = { actionEnabled }, buttonTag = buttonTag,
                    buttonSuffix = buttonSuffix,
                    onAcceptedDispatch = onAcceptedDispatch,
                    footer = { inlineFeedback.Content() }) }
                val binding = remember(catalog, bindingEpoch) { Any() }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == this@A2uiLocalActionButtonView.action.surfaceId &&
                                action.componentId == "root" && action.eventName == this@A2uiLocalActionButtonView.action.eventName && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (activeBinding === binding) {
                                        try {
                                            if (!disposed && actionEnabled && (!feedbackAction || pendingActionRevision == actionRevision) &&
                                                hostView.isAttachedToWindow && hostView.isShown && !activity.isFinishing &&
                                                !activity.isDestroyed && actionLifecycleReady()) {
                                                deliveringAction = true
                                                onAction()
                                            }
                                        } finally {
                                            deliveringAction = false
                                            if (activeBinding === binding) {
                                                actionInFlight = false; pendingClick = null; pendingActionRevision = null
                                            }
                                        }
                                    }
                                }
                            }
                            // Both allowed and rejected actions remain local to this surface.
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    if (!disposed) {
                        activeBinding = binding
                        onBindingReady()
                    }
                    onDispose { if (activeBinding === binding) activeBinding = null }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(action.surfaceId, catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateDataModelMessage(action.surfaceId, "/label", displayedLabel))
                    processor.processMessage(A2uiUpdateComponentsMessage(action.surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "Button", properties = mapOf(
                            "child" to "label", "action" to mapOf("event" to mapOf("name" to action.eventName)),
                        )),
                        A2uiComponentPayload(id = "label", type = "Text", properties = mapOf(
                            "text" to mapOf("path" to "/label"),
                        )),
                    )))
                    // Subscribe after creating the surface; snapshotFlow emits the latest value even
                    // when several labels changed before the actor processed the first messages.
                    snapshotFlow { displayedLabel }.collect { currentLabel ->
                        processor.processMessage(A2uiUpdateDataModelMessage(action.surfaceId, "/label", currentLabel))
                    }
                }
                // A new processor must never render a surface retained from an old
                // StateFlow collector during an otherwise immediate hide/show transition.
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        surfaces.firstOrNull()?.let { current -> A2uiSurface(current) }
                    }
                }
            }
        }
    }

    private fun actionLifecycleReady(): Boolean = !feedbackAction ||
        lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    /** Show a local, short-lived result directly below this action. */
    fun showFeedback(@StringRes message: Int) {
        if (!disposed && activeBinding != null && view.isAttachedToWindow && view.isShown &&
            !activity.isFinishing && !activity.isDestroyed && actionLifecycleReady()) {
            val click = pendingClick
            pendingClick = null
            inlineFeedback.show(message, click)
        }
    }

    internal data class FeedbackLease(val binding: Any, val click: LocalInlineFeedback.ClickViewport?)

    /** Only the callback handling this physical click can capture its viewport. */
    fun captureFeedbackLease(): FeedbackLease? {
        val binding = activeBinding ?: return null
        if (!deliveringAction || disposed) return null
        return FeedbackLease(binding, pendingClick)
    }

    fun showPersistentFeedback(@StringRes message: Int, lease: FeedbackLease, acknowledged: (() -> Unit)? = null): Boolean {
        if (activeBinding !== lease.binding || disposed || !view.isAttachedToWindow || !view.isShown ||
            activity.isFinishing || activity.isDestroyed || !actionLifecycleReady()) return false
        inlineFeedback.show(message, lease.click, persistent = true, acknowledged = acknowledged)
        return true
    }

    /** A same-visit result delivered after focus returns must not scroll the page. */
    fun showPersistentFeedbackWithoutReveal(@StringRes message: Int, acknowledged: (() -> Unit)? = null): Boolean {
        if (activeBinding == null || disposed || !view.isAttachedToWindow || !view.isShown ||
            activity.isFinishing || activity.isDestroyed || !actionLifecycleReady()) return false
        inlineFeedback.show(message, click = null, persistent = true, acknowledged = acknowledged)
        return true
    }

    /** Replace the local label only when it changes; queued actions retain their original binding. */
    fun setLabel(value: String) {
        if (disposed || displayedLabel == value) return
        displayedLabel = value
        visibilityLost()
    }

    fun clearFeedback() { inlineFeedback.clearFeedback() }

    /** Reject a pending event without replacing the focused surface. */
    fun invalidatePendingAction() { if (!disposed) actionRevision++ }

    /** Disable in semantics as well as dispatch; keep the attached button surface. */
    fun setEnabled(enabled: Boolean) {
        if (disposed || actionEnabled == enabled) return
        actionRevision++
        actionEnabled = enabled
        // A revoked event may never leave the SDK actor. Retire its binding before
        // allowing another click; never reset a callback currently executing here.
        if (enabled && actionInFlight && !deliveringAction) {
            actionInFlight = false
            pendingActionRevision = null
            pendingClick = null
            activeBinding = null
            bindingEpoch++
        }
    }

    /** Capture in the common onClick path, before the A2UI event is dispatched. */
    private fun beginAction(epoch: Long): Boolean {
        if (epoch != bindingEpoch || !actionEnabled || actionInFlight || disposed || !view.isAttachedToWindow || !view.isShown || !actionLifecycleReady()) return false
        val binding = activeBinding ?: return false
        actionInFlight = true
        pendingActionRevision = actionRevision
        pendingClick = inlineFeedback.captureClickViewport(binding)
        return true
    }

    /** Clear the result and invalidate a queued action when an ancestor is hidden. */
    fun visibilityLost() {
        pendingClick = null
        pendingActionRevision = null
        actionInFlight = false
        inlineFeedback.reset()
        if (disposed || activeBinding == null) return
        activeBinding = null
        bindingEpoch++
    }

    /** A hidden surface retires its binding, so queued actions cannot cross visible periods. */
    fun setVisible(visible: Boolean) {
        if (disposed) return
        val next = if (visible) View.VISIBLE else View.GONE
        if (view.visibility == next) return
        bindingEpoch++
        activeBinding = null
        pendingClick = null
        pendingActionRevision = null
        actionInFlight = false
        inlineFeedback.reset()
        view.visibility = next
        view.disposeComposition()
        if (visible && view.isAttachedToWindow) view.createComposition()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        lifecycle?.removeObserver(lifecycleObserver)
        inlineFeedback.detach()
        activeBinding = null
        pendingClick = null
        pendingActionRevision = null
        actionInFlight = false
        inlineFeedback.reset()
        view.visibility = View.GONE
        view.disposeComposition()
    }
}

/** Retains the established return-button interface and its isolated action identity. */
internal class A2uiBackButtonView(
    activity: Activity,
    onBack: () -> Unit,
    processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private val delegate = A2uiLocalActionButtonView(activity, LocalSettingsAction.BACK, onBack, processorFactory)
    val view: ComposeView = delegate.view
    fun dispose() = delegate.dispose()
}

internal fun backButtonCatalog(
    activity: Activity,
    materialButton: A2uiBasicCatalogV1.Button = MaterialA2uiBasicCatalogV1Defaults.button,
    beforeDispatch: ((Map<String, Any?>) -> Boolean)? = null,
    buttonEnabled: () -> Boolean = { true },
    buttonTag: String? = null,
    buttonSuffix: @Composable () -> Unit = {},
    onAcceptedDispatch: () -> Unit = {},
    footer: @Composable () -> Unit = {},
): A2uiCatalog {
    return materialA2uiBasicCatalogV1(
        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
        functions = A2uiBasicCatalogV1.Functions(activity),
        button = object : A2uiBasicCatalogV1.Button {
            @Composable override fun A2uiComponentScope.TypedContent(
                childId: String, variant: A2uiBasicCatalogV1.Button.Variant,
                action: Map<String, Any?>, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
            ) {
                Column {
                    if (beforeDispatch == null) {
                        with(materialButton) {
                            this@TypedContent.TypedContent(childId, variant, action, accessibility, checks,
                                modifier.fillMaxWidth().heightIn(min = 48.dp))
                        }
                    } else {
                        val child = observeA2uiComponentState(childId)
                        val accessibilityText = listOfNotNull(accessibility?.label, accessibility?.description)
                            .filter { it.isNotBlank() }.joinToString(", ")
                        val buttonModifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .then(if (buttonTag == null) Modifier else Modifier.testTag(buttonTag))
                            .then(if (accessibilityText.isEmpty()) Modifier else Modifier.semantics { contentDescription = accessibilityText })
                        Button(onClick = {
                            if (beforeDispatch(action)) {
                                onAcceptedDispatch()
                                dispatchAction(action)
                            }
                        },
                            enabled = buttonEnabled() && child is A2uiComponentState.Success && checks.all { it.condition },
                            modifier = buttonModifier) {
                            if (child is A2uiComponentState.Success) {
                                A2uiComponent(child.component)
                                buttonSuffix()
                            }
                        }
                    }
                    footer()
                }
            }
        },
    )
}
