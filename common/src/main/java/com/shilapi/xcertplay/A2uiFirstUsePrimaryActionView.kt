package com.shilapi.xcertplay

import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class FirstUsePrimaryIntent { REQUEST, FINISH }

/** One local, action-scoped first-use button. Permission data never leaves the process. */
internal class A2uiFirstUsePrimaryActionView(
    private val activity: ComponentActivity,
    private val readSnapshot: () -> Any?,
    private val onAction: (FirstUsePrimaryIntent) -> Unit,
    private val onStale: () -> Unit,
    private val postStale: (View, Runnable) -> Boolean = { host, action -> host.post(action) },
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val onAcceptedDispatch: () -> Unit = {},
) {
    private data class Display(val label: Int, val intent: FirstUsePrimaryIntent, val snapshot: Any, val revision: Long)
    private data class Pending(val nonce: String, val display: Display, val binding: Any, val page: Long,
        val click: LocalInlineFeedback.ClickViewport?)
    private data class QueuedPermissionResult(val snapshot: Any, val missing: Int, val messageOverride: Int? = null)
    private var display by mutableStateOf<Display?>(null)
    private var disposed by mutableStateOf(false)
    private var activeBinding: Any? = null
    private var pageRevision = 0L
    private var displayRevision = 0L
    private var pending: Pending? = null
    private var delivering: Pending? = null
    private var staleRefresh: Runnable? = null
    private var queuedPermissionResult: QueuedPermissionResult? = null
    private var initialized = false

    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (initialized && visibility != View.VISIBLE) retire()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (initialized && !isVisible) retire()
        }
    }
    private val inline = LocalInlineFeedback(activity, { view }, { visible() },
        { binding -> activeBinding === binding }, tag = "onboarding-primary-error")
    private val content = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { inline.attach(view) }
            override fun onViewDetachedFromWindow(v: View) { retire(); inline.detach() }
        })
        setContent {
            if (!disposed) {
                val binding = remember { Any() }
                val catalog = remember(binding) {
                    materialA2uiBasicCatalogV1(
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
                                val displayed = this@A2uiFirstUsePrimaryActionView.display
                                Column {
                                    if (displayed != null) Button(onClick = {
                                        val accepted = accept(displayed, binding, checks.all { it.condition })
                                        if (accepted != null) {
                                            onAcceptedDispatch()
                                            dispatchAction(mapOf("event" to mapOf("name" to "first_use_primary",
                                                "context" to mapOf("nonce" to accepted.nonce))))
                                        }
                                    }, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .testTag("onboarding-primary-action")) {
                                        Text(activity.getString(displayed.label), modifier = Modifier.fillMaxWidth(),
                                            textAlign = TextAlign.Center)
                                    }
                                    inline.Content()
                                }
                            }
                        },
                    )
                }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == "onboarding-primary" &&
                                action.componentId == "root" && action.eventName == "first_use_primary" &&
                                action.context.size == 1) {
                                val nonce = action.context["nonce"] as? String
                                withContext(Dispatchers.Main.immediate) {
                                    val item = pending
                                    if (item != null && item.nonce == nonce && item.binding === binding) {
                                        pending = null
                                        if (valid(item)) {
                                            delivering = item
                                            try { onAction(item.display.intent) } finally {
                                                if (delivering === item) delivering = null
                                            }
                                        }
                                    }
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    activeBinding = binding
                    onDispose { if (activeBinding === binding) { activeBinding = null; retire() } }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("onboarding-primary", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("onboarding-primary", listOf(
                        A2uiComponentPayload("root", "Button", mapOf("child" to "label",
                            "action" to mapOf("event" to mapOf("name" to "first_use_primary")))),
                        A2uiComponentPayload("label", "Text", mapOf("text" to "")),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    init { view.addView(content, FrameLayout.LayoutParams(-1, -2)); initialized = true }

    fun publish(label: Int, intent: FirstUsePrimaryIntent, snapshot: Any) {
        if (queuedPermissionResult?.snapshot != snapshot) queuedPermissionResult = null
        val old = display
        if (old != null && old.label == label && old.intent == intent && old.snapshot == snapshot) return
        pending = null
        cancelStaleRefresh()
        inline.clearFeedback()
        display = Display(label, intent, snapshot, ++displayRevision)
    }

    private fun visible(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        view.isAttachedToWindow && view.isShown && content.isAttachedToWindow && content.isShown

    private fun valid(item: Pending): Boolean {
        if (!visible() || activeBinding !== item.binding || pageRevision != item.page || display !== item.display) return false
        if (readSnapshot() != item.display.snapshot) {
            scheduleStaleRefresh(item.binding, item.page, item.display)
            return false
        }
        return true
    }

    private fun accept(displayed: Display, binding: Any, checksValid: Boolean): Pending? {
        if (!checksValid || pending != null || delivering != null || activeBinding !== binding || !visible() ||
            display !== displayed) return null
        if (readSnapshot() != displayed.snapshot) {
            scheduleStaleRefresh(binding, pageRevision, displayed)
            return null
        }
        queuedPermissionResult = null
        inline.clearFeedback()
        return Pending(UUID.randomUUID().toString(), displayed, binding, pageRevision,
            inline.captureClickViewport(binding)).also { pending = it }
    }

    /** Valid only during the synchronous consumer's action and before a system launch. */
    fun currentAction(): Boolean = delivering?.let(::valid) == true

    fun showSettingsFailure() {
        val item = delivering ?: return
        if (valid(item)) inline.show(R.string.settings_system_settings_unavailable, item.click)
    }

    /** Queue only an actual batch result; unrelated permission changes never call this. */
    fun reportPermissionResult(missing: Int) {
        val snapshot = readSnapshot() ?: return
        queuedPermissionResult = QueuedPermissionResult(snapshot, missing)
        showQueuedPermissionResult()
    }

    fun showAsyncRequestFailure() {
        val snapshot = readSnapshot() ?: return
        queuedPermissionResult = QueuedPermissionResult(snapshot, 0, R.string.settings_logs_action_failed)
        showQueuedPermissionResult()
    }

    fun showAsyncRequestCanceled() {
        val snapshot = readSnapshot() ?: return
        queuedPermissionResult = QueuedPermissionResult(snapshot, 0, R.string.first_use_permission_canceled)
        showQueuedPermissionResult()
    }

    fun showQueuedPermissionResult() {
        val result = queuedPermissionResult ?: return
        if (readSnapshot() != result.snapshot) {
            queuedPermissionResult = null
            return
        }
        if (!visible()) return
        val message = result.messageOverride ?: if (result.missing == 0) R.string.onboarding_primary_runtime_ready
            else R.string.onboarding_primary_runtime_missing
        inline.show(message, click = null, persistent = true,
            formatArgument = result.missing.takeIf { result.messageOverride == null && it > 0 })
        queuedPermissionResult = null
    }

    fun showBusy() {
        val item = delivering ?: return
        if (valid(item)) inline.show(R.string.first_use_permission_busy, item.click, persistent = true)
    }

    fun showRequestFailure() {
        val item = delivering ?: return
        // The request history is written before the launcher is called. A failed
        // launcher therefore changes the display snapshot without changing the
        // owner of this synchronous action.
        if (visible() && activeBinding === item.binding && pageRevision == item.page)
            inline.show(R.string.settings_logs_action_failed, item.click, persistent = true)
    }

    private fun scheduleStaleRefresh(binding: Any, page: Long, displayed: Display) {
        if (staleRefresh != null) return
        lateinit var action: Runnable
        action = Runnable {
            if (staleRefresh === action) {
                staleRefresh = null
                if (visible() && activeBinding === binding && pageRevision == page && display === displayed) onStale()
            }
        }
        staleRefresh = action
        if (!postStale(view, action) && staleRefresh === action) staleRefresh = null
    }

    private fun cancelStaleRefresh() {
        staleRefresh?.let(view::removeCallbacks)
        staleRefresh = null
    }

    fun retire() { pageRevision++; pending = null; cancelStaleRefresh(); inline.clearFeedback() }

    fun dispose() {
        if (disposed) return
        retire()
        disposed = true
        queuedPermissionResult = null
        activeBinding = null
        content.disposeComposition()
        inline.detach()
    }
}
