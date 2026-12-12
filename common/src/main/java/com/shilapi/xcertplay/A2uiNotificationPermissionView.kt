package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentState
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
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
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Values used only in process to reject an action whose meaning has changed. */
internal data class NotificationPermissionSnapshot(
    val granted: Boolean,
    val requested: Boolean,
    val rationale: Boolean,
)

/** Local notification-permission row; the Android permission and settings screens remain system-owned. */
internal class A2uiNotificationPermissionView(
    private val activity: Activity,
    private val readSnapshot: () -> NotificationPermissionSnapshot,
    private val request: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val onAcceptedDispatch: () -> Unit = {},
) {
    private data class Pending(
        val nonce: String,
        val binding: Any,
        val snapshot: NotificationPermissionSnapshot,
        val pageRevision: Long,
        val stateRevision: Long,
        val sequence: Long,
        val click: LocalInlineFeedback.ClickViewport?,
        val scrollRevision: Long?,
    )
    private data class ScrollLease(val viewport: FirstUseScrollView, val revision: Long)
    private var displayedLabel by mutableStateOf("")
    private var epoch by mutableStateOf(0L)
    private var disposed by mutableStateOf(false)
    private var initialized = false
    private var activeBinding: Any? = null
    private var pending: Pending? = null
    private var delivering: Pending? = null
    private var feedbackScroll: ScrollLease? = null
    private var pageRevision = 0L
    private var stateRevision = 0L
    private var sequence = 0L
    private var lastSnapshot: NotificationPermissionSnapshot? = null
    private var queuedResult: Triple<Int, NotificationPermissionSnapshot, Boolean>? = null
    private var observer: ViewTreeObserver? = null
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) retireWindow() else showQueuedResult()
    }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> retirePage()
            Lifecycle.Event.ON_RESUME -> showQueuedResult()
            Lifecycle.Event.ON_DESTROY -> dispose()
            else -> Unit
        }
    }

    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (initialized && visibility != View.VISIBLE) retirePage()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (initialized && !isVisible) retirePage()
        }
    }
    private val inline = LocalInlineFeedback(activity, { view }, { visiblePage() && activity.hasWindowFocus() },
        { binding -> activeBinding === binding &&
            (feedbackScroll?.let { it.viewport.scrollRevision == it.revision } ?: true) },
        tag = "notification-permission-error")
    private val resultInline = LocalInlineFeedback(activity, { view }, { visiblePage() && activity.hasWindowFocus() },
        { binding -> activeBinding === binding }, tag = "notification-permission-result")
    private val content = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(lifecycleObserver)
                inline.attach(view)
                resultInline.attach(view)
                removeFocusObserver()
                view.viewTreeObserver.also { observer = it; it.addOnWindowFocusChangeListener(focusListener) }
            }
            override fun onViewDetachedFromWindow(v: View) {
                retirePage()
                inline.detach()
                resultInline.detach()
                lifecycle?.removeObserver(lifecycleObserver)
                removeFocusObserver()
            }
        })
        setContent {
            if (!disposed) {
                val currentEpoch = epoch
                val catalog = remember(activity, currentEpoch) {
                    materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                        text = object : A2uiBasicCatalogV1.Text {
                            @androidx.compose.runtime.Composable override fun A2uiComponentScope.TypedContent(
                                text: String, variant: A2uiBasicCatalogV1.Text.Variant,
                                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?, modifier: Modifier,
                            ) {
                                with(MaterialA2uiBasicCatalogV1Defaults.text) {
                                    this@TypedContent.TypedContent(text, variant, accessibility, modifier.fillMaxWidth())
                                }
                            }
                        },
                        button = object : A2uiBasicCatalogV1.Button {
                            @androidx.compose.runtime.Composable override fun A2uiComponentScope.TypedContent(
                                childId: String, variant: A2uiBasicCatalogV1.Button.Variant,
                                action: Map<String, Any?>, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
                            ) {
                                val child = observeA2uiComponentState(childId)
                                Column {
                                    Button(onClick = {
                                        val accepted = beginAction(currentEpoch)
                                        if (accepted != null) {
                                            onAcceptedDispatch()
                                            dispatchAction(mapOf("event" to mapOf("name" to "request_notification_permission",
                                                "context" to mapOf("nonce" to accepted.nonce))))
                                        }
                                    }, enabled = child is A2uiComponentState.Success && checks.all { it.condition },
                                        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                                            .testTag("onboarding-notification-action")) {
                                        if (child is A2uiComponentState.Success) A2uiComponent(child.component)
                                    }
                                    inline.Content()
                                    resultInline.Content()
                                }
                            }
                        },
                    )
                }
                val binding = remember(catalog, currentEpoch) { Any() }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == "onboarding-notification" &&
                                action.componentId == "root" && action.eventName == "request_notification_permission" &&
                                action.context.size == 1) {
                                val nonce = action.context["nonce"] as? String
                                withContext(Dispatchers.Main.immediate) {
                                    val accepted = pending
                                    if (accepted != null && accepted.nonce == nonce && accepted.binding === binding &&
                                        activeBinding === binding) {
                                        try {
                                            if (currentPage() && accepted.pageRevision == pageRevision &&
                                                accepted.stateRevision == stateRevision &&
                                                readSnapshot() == accepted.snapshot) {
                                                delivering = accepted
                                                request()
                                            }
                                        } finally {
                                            if (delivering === accepted) delivering = null
                                            if (pending === accepted) pending = null
                                        }
                                    }
                                }
                            }
                            // This local action and its nonce are never exported.
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    if (!disposed && currentEpoch == epoch) {
                        activeBinding = binding
                    }
                    onDispose { if (activeBinding === binding) activeBinding = null }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("onboarding-notification", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateDataModelMessage("onboarding-notification", "/label", displayedLabel))
                    processor.processMessage(A2uiUpdateComponentsMessage("onboarding-notification", listOf(
                        A2uiComponentPayload("root", "Button", mapOf("child" to "label", "action" to
                            mapOf("event" to mapOf("name" to "request_notification_permission")))),
                        A2uiComponentPayload("label", "Text", mapOf("text" to mapOf("path" to "/label"))),
                    )))
                    snapshotFlow { displayedLabel }.collect { label ->
                        processor.processMessage(A2uiUpdateDataModelMessage("onboarding-notification", "/label", label))
                    }
                }
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        surfaces.firstOrNull()?.let { A2uiSurface(it) }
                    }
                }
            }
        }
    }

    init {
        view.addView(content, FrameLayout.LayoutParams(-1, -2))
        initialized = true
        refresh()
    }

    private fun visiblePage() = !disposed && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed &&
        lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    private fun currentPage() = visiblePage() && activity.hasWindowFocus()

    private fun beginAction(currentEpoch: Long): Pending? {
        val binding = activeBinding ?: return null
        if (currentEpoch != epoch || !currentPage() || pending != null) return null
        clearError()
        val nonce = UUID.randomUUID().toString()
        val snapshot = readSnapshot()
        val actionSequence = ++sequence
        val click = inline.captureClickViewport(binding)
        val accepted = Pending(nonce, binding, snapshot, pageRevision, stateRevision, actionSequence,
            click, (click?.view as? FirstUseScrollView)?.scrollRevision)
        pending = accepted
        return accepted
    }

    fun reportPermissionResult(outcome: FirstUseRuntimePermissionGate.Outcome = FirstUseRuntimePermissionGate.Outcome.MATCHED) {
        val snapshot = readSnapshot()
        val message = when (outcome) {
            FirstUseRuntimePermissionGate.Outcome.MISMATCH -> R.string.settings_logs_action_failed
            FirstUseRuntimePermissionGate.Outcome.CANCELLED -> R.string.first_use_permission_canceled
            FirstUseRuntimePermissionGate.Outcome.MATCHED -> if (snapshot.granted) R.string.hotspot_permission_granted
                else R.string.first_use_permission_not_granted
        }
        queuedResult = Triple(message, snapshot, outcome == FirstUseRuntimePermissionGate.Outcome.MISMATCH)
        showQueuedResult()
    }

    private fun showQueuedResult() {
        val (message, snapshot, isError) = queuedResult ?: return
        if (snapshot != readSnapshot()) { queuedResult = null; return }
        if (!currentPage()) return
        if (isError) inline.show(message, click = null, persistent = true)
        else resultInline.show(message, click = null, persistent = true)
        queuedResult = null
    }

    fun showBusy() {
        val accepted = delivering ?: return
        if (currentAction()) inline.show(R.string.first_use_permission_busy, accepted.click, persistent = true)
    }

    fun showRequestFailure() {
        val accepted = delivering ?: return
        if (visiblePage() && activity.hasWindowFocus() && activeBinding === accepted.binding &&
            pageRevision == accepted.pageRevision)
            inline.show(R.string.settings_logs_action_failed, accepted.click, persistent = true)
    }

    /** Called only by the synchronous action handler after both settings intents failed. */
    fun showError() {
        val accepted = delivering ?: return
        if (!currentAction()) return
        feedbackScroll = (accepted.click?.view as? FirstUseScrollView)?.let { viewport ->
            accepted.scrollRevision?.let { ScrollLease(viewport, it) }
        }
        inline.show(R.string.settings_system_settings_unavailable, accepted.click, persistent = true)
    }

    /** Revalidates the exact synchronously delivering action immediately before an external call. */
    fun currentAction(ownHistoryRecorded: Boolean = false): Boolean {
        val accepted = delivering ?: return false
        val expected = if (ownHistoryRecorded) accepted.snapshot.copy(requested = true) else accepted.snapshot
        return pending === accepted && activeBinding === accepted.binding && currentPage() &&
            accepted.pageRevision == pageRevision && accepted.stateRevision == stateRevision &&
            accepted.sequence == sequence && readSnapshot() == expected
    }

    fun clearError() {
        feedbackScroll = null
        inline.clearFeedback()
        resultInline.clearFeedback()
    }

    fun refresh() {
        if (disposed) return
        val snapshot = readSnapshot()
        if (lastSnapshot != null && lastSnapshot != snapshot) {
            stateRevision++
            pending = null
            clearError()
        }
        lastSnapshot = snapshot
        displayedLabel = activity.getString(R.string.settings_permission_notifications) + " " + if (snapshot.granted) "✓" else "✕"
    }

    private fun retireWindow() {
        if (disposed) return
        pending = null
        activeBinding = null
        feedbackScroll = null
        epoch++
        inline.reset()
        resultInline.reset()
    }

    private fun retirePage() {
        if (disposed) return
        pageRevision++
        retireWindow()
    }

    private fun removeFocusObserver() {
        observer?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        observer = null
    }

    fun dispose() {
        if (disposed) return
        retirePage()
        disposed = true
        queuedResult = null
        lifecycle?.removeObserver(lifecycleObserver)
        removeFocusObserver()
        inline.detach()
        resultInline.detach()
        content.disposeComposition()
    }
}
