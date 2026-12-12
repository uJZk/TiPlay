package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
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
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local permission state; no permissions or settings are sent in the A2UI action. */
internal sealed interface FirstUsePermissionRowSnapshot {
    val enabled: Boolean
    val granted: Boolean
    val hasRequestable: Boolean
    val reasons: List<Int>
    val resultResource: Int
}

internal data class LocationPermissionSnapshot(
    override val enabled: Boolean,
    val coarseGranted: Boolean,
    val fineGranted: Boolean,
    val coarseRequested: Boolean,
    val fineRequested: Boolean,
    val coarseRationale: Boolean,
    val fineRationale: Boolean,
    override val reasons: List<Int>,
) : FirstUsePermissionRowSnapshot {
    override val granted: Boolean get() = coarseGranted && fineGranted
    override val hasRequestable: Boolean get() =
        (!coarseGranted && (!coarseRequested || coarseRationale)) ||
        (!fineGranted && (!fineRequested || fineRationale))
    override val resultResource: Int get() = when {
        granted -> R.string.hotspot_permission_granted
        coarseGranted -> R.string.onboarding_location_approximate
        else -> R.string.onboarding_location_incomplete
    }
}

internal data class NearbyPermissionSnapshot(
    override val enabled: Boolean,
    val permissions: List<BrowserPermissionsPage.RuntimePermissionState>,
) : FirstUsePermissionRowSnapshot {
    override val granted: Boolean get() = permissions.all { it.granted }
    override val hasRequestable: Boolean get() = permissions.any { !it.granted && (!it.requested || it.rationale) }
    override val reasons: List<Int> get() = emptyList()
    override val resultResource: Int get() = if (granted) R.string.hotspot_permission_granted
        else R.string.onboarding_nearby_incomplete
}

internal data class SinglePermissionSnapshot(
    override val enabled: Boolean,
    val state: BrowserPermissionsPage.RuntimePermissionState,
) : FirstUsePermissionRowSnapshot {
    override val granted get() = state.granted
    override val hasRequestable get() = !state.granted && (!state.requested || state.rationale)
    override val reasons: List<Int> get() = emptyList()
    override val resultResource get() = if (granted) R.string.hotspot_permission_granted
        else R.string.first_use_permission_not_granted
}

internal enum class LocationPermissionIntent { REQUEST, SETTINGS }

/** The two first-use runtime permission rows share one local action/lifecycle implementation. */
internal typealias A2uiNearbyPermissionView = A2uiLocationPermissionView

internal class A2uiLocationPermissionView(
    private val activity: Activity,
    private val readSnapshot: () -> FirstUsePermissionRowSnapshot,
    private val onAction: (LocationPermissionIntent) -> Unit,
    private val onStale: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val labelResource: Int = R.string.settings_permission_location,
    private val surfaceId: String = "onboarding-location",
    private val eventName: String = "request_location_permission",
    private val actionTag: String = "onboarding-location-action",
    private val resultTag: String = "location-permission-result",
) {
    private data class Display(val label: String, val intent: LocationPermissionIntent,
        val snapshot: FirstUsePermissionRowSnapshot, val revision: Long)
    private data class Pending(val nonce: String, val display: Display, val binding: Any, val page: Long) {
        override fun toString() = "Pending permission action (redacted)"
    }
    private var display by mutableStateOf<Display?>(null)
    private var disposed by mutableStateOf(false)
    private var activeBinding: Any? = null
    private var pageRevision = 0L
    private var displayRevision = 0L
    private var pending: Pending? = null
    private var delivering: Pending? = null
    private var staleRefresh: Runnable? = null
    private var queuedResult: Pair<Int, FirstUsePermissionRowSnapshot>? = null
    private var initialized = false
    private var observer: ViewTreeObserver? = null
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) retire() else showQueuedResult()
    }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> retire()
            Lifecycle.Event.ON_RESUME -> showQueuedResult()
            Lifecycle.Event.ON_DESTROY -> dispose()
            else -> Unit
        }
    }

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
        { binding -> activeBinding === binding }, tag = resultTag)
    private val content = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(lifecycleObserver)
                inline.attach(view)
                removeFocusObserver()
                view.viewTreeObserver.also { observer = it; it.addOnWindowFocusChangeListener(focusListener) }
            }
            override fun onViewDetachedFromWindow(v: View) {
                retire()
                inline.detach()
                lifecycle?.removeObserver(lifecycleObserver)
                removeFocusObserver()
            }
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
                                val displayed = this@A2uiLocationPermissionView.display
                                Column {
                                    if (displayed != null) Button(onClick = {
                                        val item = accept(displayed, binding, checks.all { it.condition })
                                        if (item != null) {
                                            dispatchAction(mapOf("event" to mapOf("name" to eventName,
                                                "context" to mapOf("nonce" to item.nonce))))
                                        }
                                    }, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .testTag(actionTag)
                                        .semantics {
                                            contentDescription = (listOf(displayed.label) + displayed.snapshot.reasons.map(activity::getString))
                                                .joinToString(". ")
                                        }) {
                                        Text(displayed.label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                                    }
                                    inline.Content()
                                    if (displayed != null && displayed.snapshot.reasons.isNotEmpty()) {
                                        Text(
                                            displayed.snapshot.reasons.joinToString(" ", transform = activity::getString),
                                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                                                .testTag("location-permission-reason"),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == surfaceId &&
                                action.componentId == "root" && action.eventName == eventName &&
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
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload("root", "Button", mapOf("child" to "label",
                            "action" to mapOf("event" to mapOf("name" to eventName)))),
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
    init { view.addView(content, FrameLayout.LayoutParams(-1, -2)); initialized = true; refresh() }

    /** Called only for the system result launched from this row. */
    fun reportPermissionResult() = queuePermissionResult(null)

    fun reportPermissionFailure() = queuePermissionResult(R.string.settings_logs_action_failed)

    fun reportPermissionCanceled() = queuePermissionResult(R.string.first_use_permission_canceled)

    fun reportPermissionMessage(message: Int) = queuePermissionResult(message)

    /** Clear a recovery message when another explicit permission action takes ownership. */
    fun clearReportedResult() { queuedResult = null; inline.clearFeedback() }

    private fun queuePermissionResult(overrideMessage: Int?) {
        val snapshot = readSnapshot()
        if (!snapshot.enabled) return
        val message = overrideMessage ?: snapshot.resultResource
        queuedResult = message to snapshot
        showQueuedResult()
    }

    private fun showQueuedResult() {
        val (message, snapshot) = queuedResult ?: return
        if (snapshot != readSnapshot()) {
            queuedResult = null
            return
        }
        if (!visible()) return
        inline.show(message, click = null, persistent = true)
        queuedResult = null
    }

    fun refresh() {
        if (disposed) return
        val snapshot = readSnapshot()
        if (!snapshot.enabled) queuedResult = null
        val intent = if (snapshot.hasRequestable) LocationPermissionIntent.REQUEST
            else LocationPermissionIntent.SETTINGS
        val label = activity.getString(labelResource) + " " + if (snapshot.granted) "✓" else "✕"
        val old = display
        if (old != null && old.snapshot == snapshot && old.intent == intent && old.label == label) return
        pending = null
        cancelStaleRefresh()
        clearError()
        display = Display(label, intent, snapshot, ++displayRevision)
    }
    private fun visible(): Boolean = !disposed && !activity.isFinishing && !activity.isDestroyed &&
        activity.hasWindowFocus() && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true &&
        view.isAttachedToWindow && view.isShown && content.isAttachedToWindow && content.isShown
    private fun valid(item: Pending): Boolean {
        if (!visible() || activeBinding !== item.binding || pageRevision != item.page || display !== item.display) return false
        if (readSnapshot() != item.display.snapshot) {
            scheduleStaleRefresh(item.binding, item.page, item.display)
            return false
        }
        return item.display.snapshot.enabled
    }
    private fun accept(shown: Display, binding: Any, checksValid: Boolean): Pending? {
        if (!checksValid || pending != null || delivering != null || activeBinding !== binding || !visible() || display !== shown) return null
        if (readSnapshot() != shown.snapshot) {
            scheduleStaleRefresh(binding, pageRevision, shown)
            return null
        }
        if (!shown.snapshot.enabled) return null
        queuedResult = null
        clearError()
        return Pending(UUID.randomUUID().toString(), shown, binding, pageRevision).also { pending = it }
    }
    fun currentAction(): Boolean = delivering?.let(::valid) == true
    fun showSettingsFailure() {
        val item = delivering ?: return
        if (!valid(item)) return
        inline.show(R.string.settings_system_settings_unavailable, click = null, persistent = true)
    }
    fun showBusy() {
        val item = delivering ?: return
        if (valid(item)) inline.show(R.string.first_use_permission_busy, click = null, persistent = true)
    }
    fun showRequestFailure() {
        val item = delivering ?: return
        if (visible() && activeBinding === item.binding && pageRevision == item.page)
            inline.show(R.string.settings_logs_action_failed, click = null, persistent = true)
    }
    fun clearError() { inline.clearFeedback() }
    private fun scheduleStaleRefresh(binding: Any, page: Long, shown: Display) {
        if (staleRefresh != null) return
        lateinit var action: Runnable
        action = Runnable {
            if (staleRefresh === action) {
                staleRefresh = null
                if (visible() && activeBinding === binding && pageRevision == page && display === shown) onStale()
            }
        }
        staleRefresh = action
        if (!view.post(action) && staleRefresh === action) staleRefresh = null
    }
    private fun cancelStaleRefresh() { staleRefresh?.let(view::removeCallbacks); staleRefresh = null }
    fun retire() { pageRevision++; pending = null; cancelStaleRefresh(); inline.clearFeedback() }
    private fun removeFocusObserver() {
        observer?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        observer = null
    }
    fun dispose() {
        if (disposed) return
        retire()
        disposed = true
        queuedResult = null
        activeBinding = null
        lifecycle?.removeObserver(lifecycleObserver)
        removeFocusObserver()
        inline.detach()
        content.disposeComposition()
    }
}
