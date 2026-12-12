package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.RectF
import android.view.View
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.shilapi.xcertplay.host.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A locally rendered Material button dispatches only the allowlisted A2UI action. */
internal class A2uiUpdateCheckActionView(
    private val activity: Activity,
    private val canInvoke: () -> Boolean,
    private val onAction: () -> Unit,
    private val onButtonReady: (View) -> Unit = {},
    private val onButtonDisposed: () -> Unit = {},
    private val enabled: Boolean = true,
    private val onButtonMeasured: (View) -> Unit = {},
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    stableInitial: StableSnapshot? = null,
    private val stableCanInvoke: (Any) -> Boolean = { false },
    private val onStableAction: (String, Any, Any) -> Unit = { _, _, _ -> },
    private val onStableStale: (String, Any, Any?, Boolean) -> StableSnapshot? = { _, _, _, _ -> null },
    private val staleRoleFails: (String, Any, Any) -> Boolean = { _, _, _ -> false },
    private val sameStableSession: (Any, Any) -> Boolean = { _, _ -> false },
    private val onStableLayout: (StableSnapshot) -> Unit = {},
    private val onStableFocusLost: () -> Unit = {},
    private val onStableUserAction: () -> Unit = {},
    private val captureCheckFeedbackViewport: (Any) -> Any? = { null },
    private val onCheckFeedbackLayout: (Any, Any) -> Unit = { _, _ -> },
    private val onCheckFeedbackRetired: (Any) -> Unit = {},
) {
    internal data class StableSnapshot(val owner: Any, val showDownload: Boolean, val downloadFailure: String? = null)
    private sealed interface RoleState
    // Resolving is a bounded per-role receipt while a click is synchronously rebased.
    private class Resolving(val snapshot: StableSnapshot, val binding: Any, val viewport: Any?) : RoleState
    private class Pending(val nonce: String, val snapshot: StableSnapshot, val binding: Any, val viewport: Any?) : RoleState
    private class Failure(val snapshot: StableSnapshot, val binding: Any, val viewport: Any?) : RoleState
    private var stableSnapshot by mutableStateOf(stableInitial)
    private var laidOutSnapshot: StableSnapshot? = null
    private var stableCoordinates: LayoutCoordinates? = null
    private var checkFailureCoordinates: LayoutCoordinates? = null
    private var laidOutCheckFailure: Failure? = null
    fun stableButtonBounds(): Pair<StableSnapshot, RectF>? {
        val snapshot = laidOutSnapshot ?: return null
        val coordinates = stableCoordinates ?: return null
        if (!coordinates.isAttached || !composeView.isAttachedToWindow || !composeView.isShown) return null
        val origin = coordinates.localToWindow(Offset.Zero)
        return snapshot to RectF(origin.x, origin.y, origin.x + coordinates.size.width, origin.y + coordinates.size.height)
    }

    /** Returns bounds only for the still-current, actually laid out error instance. */
    fun stableCheckFailureBounds(receipt: Any): RectF? {
        val failure = pending["check_update"] as? Failure ?: return null
        if (failure !== receipt || laidOutCheckFailure !== failure || stableSnapshot != failure.snapshot ||
            !composeView.isAttachedToWindow || !composeView.isShown) return null
        val coordinates = checkFailureCoordinates ?: return null
        if (!coordinates.isAttached) return null
        val origin = coordinates.localToWindow(Offset.Zero)
        return RectF(origin.x, origin.y, origin.x + coordinates.size.width, origin.y + coordinates.size.height)
    }
    private val stableMode = stableInitial != null
    private val pending = mutableStateMapOf<String, RoleState>()

    private fun checkViewport(state: RoleState?): Any? = when (state) {
            is Pending -> state.viewport
            is Resolving -> state.viewport
            is Failure -> state.viewport
            null -> null
        }

    private fun retireCheckViewport(state: RoleState?) {
        val viewport = checkViewport(state)
        if (viewport != null) onCheckFeedbackRetired(viewport)
    }

    private fun clearCheckFailureGeometry() {
        laidOutCheckFailure = null
        checkFailureCoordinates = null
    }

    private fun putRole(name: String, state: RoleState) {
        val previous = pending[name]
        if (name == "check_update" && previous !== state) {
            if (previous is Failure) clearCheckFailureGeometry()
            if (checkViewport(previous) !== checkViewport(state)) retireCheckViewport(previous)
        }
        pending[name] = state
    }

    private fun removeRole(name: String) {
        val removed = pending.remove(name)
        if (name == "check_update") {
            clearCheckFailureGeometry()
            retireCheckViewport(removed)
        }
    }

    private fun clearRoles() {
        retireCheckViewport(pending["check_update"])
        pending.clear()
        clearCheckFailureGeometry()
    }

    fun stableOwner(): Any? = stableSnapshot?.owner
    fun stableBindingToken(): Any? = activeBinding
    fun pendingStableRoles(owner: Any): Set<String> = pending.entries.filter {
        val item = it.value as? Pending
        item != null && item.binding === activeBinding && item.snapshot.owner == owner
    }.mapTo(mutableSetOf()) { it.key }
    fun isPending(name: String, receipt: Any): Boolean = pending[name] === receipt && when (receipt) {
        is Pending -> receipt.binding === activeBinding
        is Resolving -> receipt.binding === activeBinding
        else -> false
    }
    fun isLiveBinding(binding: Any?): Boolean = binding != null && activeBinding === binding &&
        !disposed && composeView.isAttachedToWindow && composeView.isShown &&
        !activity.isFinishing && !activity.isDestroyed
    fun showStableFailure(name: String, binding: Any?, expectedReceipt: Any?) {
        val snapshot = stableSnapshot ?: return
        if (isLiveBinding(binding) && pending[name] === expectedReceipt) {
            val viewport = when (expectedReceipt) {
                is Pending -> expectedReceipt.viewport
                is Resolving -> expectedReceipt.viewport
                else -> null
            }
            putRole(name, Failure(snapshot, binding!!, viewport))
        }
    }

    fun updateStableSnapshot(snapshot: StableSnapshot) {
        if (!stableMode || disposed) return
        val old = stableSnapshot
        if (snapshot == old) return
        val updates = pending.mapValues { (role, state) ->
            when {
                state is Resolving && state.binding === activeBinding &&
                    sameStableSession(state.snapshot.owner, snapshot.owner) -> state
                state is Pending && state.binding === activeBinding && old != null &&
                    state.snapshot == old && staleRoleFails(role, state.snapshot.owner, snapshot.owner) ->
                    Failure(snapshot, state.binding, state.viewport)
                else -> null
            }
        }
        Snapshot.withMutableSnapshot {
            updates.forEach { (role, replacement) ->
                if (replacement == null) removeRole(role) else putRole(role, replacement)
            }
            stableSnapshot = snapshot
        }
    }

    private var activeBinding: Any? = null
    // Most recently applied composition, not proof that a physical frame was drawn.
    private var activePresentation: Any? = null
    private var visibilityEpoch by mutableStateOf(0L)
    private var effectivelyVisible = false
    private var focusRequester: FocusRequester? = null
    private var buttonFocused = false
    private var disposed by mutableStateOf(false)

    /** Observe ancestor visibility synchronously, including hide/show without a rendered frame. */
    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) changeEffectiveVisibility(false)
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            changeEffectiveVisibility(isVisible)
        }
    }

    private fun changeEffectiveVisibility(visible: Boolean) {
        // A host can already be shown before Android reports aggregated visibility.
        // Retire an active binding even if the cached visibility still says false.
        val retireActive = !visible && activeBinding != null
        if (!visible) {
            activeBinding = null
            activePresentation = null
            clearRoles()
            buttonFocused = false
        }
        if (effectivelyVisible != visible || retireActive) {
            effectivelyVisible = visible
            visibilityEpoch++
        }
    }

    internal val composeView: ComposeView = ComposeView(activity).apply {
        val hostView = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { activeBinding = null; activePresentation = null; clearRoles() }
        })
        setContent {
            if (!disposed) {
                val binding = remember(activity, visibilityEpoch) { Any() }
                val catalog = remember(activity, binding) {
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
                                val scope = this
                                val valid = checks.all { it.condition }
                                val requester = remember(binding) { FocusRequester() }
                                DisposableEffect(binding, requester) {
                                    focusRequester = requester
                                    hostView.tag = "update_check_action"
                                    hostView.post {
                                        if (!disposed && activeBinding === binding && hostView.isAttachedToWindow && hostView.isShown &&
                                            !activity.isFinishing && !activity.isDestroyed) onButtonReady(hostView)
                                    }
                                    onDispose {
                                        if (focusRequester === requester) {
                                            focusRequester = null
                                            hostView.tag = null
                                            buttonFocused = false
                                            onButtonDisposed()
                                        }
                                    }
                                }
                                if (stableMode) {
                                    val displayed = stableSnapshot
                                    val presentation = Any()
                                    SideEffect { if (activeBinding === binding) activePresentation = presentation }
                                    val downloadFailure = (pending["download_update"] as? Failure)?.takeIf { it.binding === binding }
                                    val checkFailure = (pending["check_update"] as? Failure)?.takeIf { it.binding === binding }
                                    fun dispatch(name: String) {
                                        if (displayed == null || !valid || !isLiveBinding(binding) ||
                                            activePresentation !== presentation) return
                                        onStableUserAction()
                                        var selected = displayed
                                        val current = stableSnapshot ?: return
                                        val needsReconcile = displayed != current || !stableCanInvoke(selected.owner)
                                        if (needsReconcile && !sameStableSession(displayed.owner, current.owner)) return
                                        val viewport = if (name == "check_update") captureCheckFeedbackViewport(displayed.owner) else null
                                        if (needsReconcile) {
                                            // Only the installed callback for the same live session may
                                            // supersede an older intent. A current download failure already
                                            // represents this same obsolete button and stays visible.
                                            if (name == "download_update" && pending[name] is Failure) return
                                            if (name == "download_update") {
                                                val item = Pending(UUID.randomUUID().toString(), selected, binding, viewport)
                                                putRole(name, item)
                                                onStableStale(name, selected.owner, item, false)
                                                if (pending[name] === item) removeRole(name)
                                                return
                                            }
                                            val resolving = Resolving(selected, binding, viewport)
                                            putRole(name, resolving)
                                            val next = onStableStale(name, selected.owner, resolving, true)
                                            if (pending[name] !== resolving) return
                                            if (next == null || !isLiveBinding(binding)) {
                                                removeRole(name)
                                                return
                                            }
                                            selected = next
                                            if (selected != stableSnapshot || !stableCanInvoke(selected.owner)) {
                                                onStableStale(name, selected.owner, resolving, false)
                                                if (pending[name] === resolving) removeRole(name)
                                                return
                                            }
                                        }
                                        val item = Pending(UUID.randomUUID().toString(), selected, binding, viewport)
                                        putRole(name, item)
                                        var dispatched = false
                                        try {
                                            scope.dispatchAction(mapOf("event" to mapOf("name" to name,
                                                "context" to mapOf("nonce" to item.nonce))))
                                            dispatched = true
                                        } finally {
                                            if (!dispatched && pending[name] === item) removeRole(name)
                                        }
                                    }
                                    Column(modifier.fillMaxWidth()) {
                                        if (displayed?.showDownload == true || downloadFailure != null) {
                                            Spacer(Modifier.height(10.dp))
                                            Button(onClick = { dispatch("download_update") },
                                                enabled = displayed?.showDownload == true && downloadFailure == null,
                                                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                                    .testTag("update_download_action")) {
                                                Text(activity.getString(R.string.update_download))
                                            }
                                            val acceptedFailure = displayed?.downloadFailure
                                            if (downloadFailure != null || acceptedFailure != null) Text(
                                                acceptedFailure ?: activity.getString(R.string.update_failed),
                                                color = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.fillMaxWidth().testTag("update_download_feedback")
                                                    .semantics { liveRegion = LiveRegionMode.Polite })
                                            Spacer(Modifier.height(10.dp))
                                        }
                                        Button(onClick = { dispatch("check_update") },
                                            enabled = valid && !disposed && enabled,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                                .testTag("update_check_action").focusRequester(requester)
                                                .onGloballyPositioned { coordinates ->
                                                    onButtonMeasured(hostView)
                                                    if (displayed != null && activeBinding === binding && coordinates.isAttached) {
                                                        stableCoordinates = coordinates
                                                        laidOutSnapshot = displayed
                                                        onStableLayout(displayed)
                                                    }
                                                }
                                                .onFocusChanged {
                                                    if (activeBinding === binding) {
                                                        buttonFocused = it.isFocused
                                                        if (!it.isFocused) onStableFocusLost()
                                                    }
                                                }) {
                                            Text(activity.getString(R.string.update_check))
                                        }
                                        if (checkFailure != null) Text(activity.getString(R.string.settings_update_check_failed),
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.fillMaxWidth().testTag("update_check_expired_feedback")
                                                .onGloballyPositioned { coordinates ->
                                                    if (coordinates.isAttached && displayed == checkFailure.snapshot &&
                                                        pending["check_update"] === checkFailure) {
                                                        checkFailureCoordinates = coordinates
                                                        laidOutCheckFailure = checkFailure
                                                        checkFailure.viewport?.let { onCheckFeedbackLayout(checkFailure, it) }
                                                    }
                                                }
                                                .semantics { liveRegion = LiveRegionMode.Polite })
                                    }
                                } else {
                                    Button(onClick = {
                                        if (!disposed && valid && activeBinding === binding && hostView.isAttachedToWindow && hostView.isShown &&
                                            !activity.isFinishing && !activity.isDestroyed && canInvoke()) scope.dispatchAction(action)
                                    }, enabled = valid && !disposed && enabled,
                                        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                                            .testTag("update_check_action").focusRequester(requester)
                                            .onGloballyPositioned { onButtonMeasured(hostView) }
                                            .onFocusChanged { if (activeBinding === binding) buttonFocused = it.isFocused }) {
                                        Text(activity.getString(R.string.update_check))
                                    }
                                }
                            }
                        },
                    )
                }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (stableMode && action is A2uiEventAction && action.surfaceId == "about-update-check" &&
                                action.componentId == "root" && action.eventName in setOf("check_update", "download_update") &&
                                action.context.size == 1) {
                                val nonce = action.context["nonce"] as? String
                                withContext(Dispatchers.Main.immediate) {
                                    val item = pending[action.eventName] as? Pending
                                    if (item != null && item.nonce == nonce && item.binding === binding) {
                                        if (isLiveBinding(binding)) {
                                            if (item.snapshot == stableSnapshot && stableCanInvoke(item.snapshot.owner))
                                                onStableAction(action.eventName, item.snapshot.owner, item)
                                            else onStableStale(action.eventName, item.snapshot.owner, item, false)
                                        }
                                        // A nested click may already own the role: only retire this receipt.
                                        if (pending[action.eventName] === item) removeRole(action.eventName)
                                    }
                                }
                            } else if (!stableMode && action is A2uiEventAction && action.surfaceId == "about-update-check" &&
                                action.componentId == "root" && action.eventName == "check_update" && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (!disposed && activeBinding === binding && hostView.isAttachedToWindow && hostView.isShown &&
                                        !activity.isFinishing && !activity.isDestroyed && canInvoke()) onAction()
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    if (!disposed && hostView.isShown) activeBinding = binding
                    onDispose {
                        if (activeBinding === binding) {
                            activeBinding = null
                            activePresentation = null
                            clearRoles()
                        }
                    }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("about-update-check", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("about-update-check", listOf(
                        A2uiComponentPayload("root", "Button", mapOf(
                            "child" to "label", "action" to mapOf("event" to mapOf("name" to "check_update")),
                        )),
                        A2uiComponentPayload("label", "Text", mapOf("text" to activity.getString(R.string.update_check))),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    init { view.addView(composeView, FrameLayout.LayoutParams(-1, -2)) }

    fun isStableMode(): Boolean = stableMode

    fun hasFocus(): Boolean = buttonFocused

    fun requestFocus(): Boolean {
        if (disposed || activeBinding == null || !view.isAttachedToWindow || !view.isShown || activity.isFinishing || activity.isDestroyed) return false
        val requester = focusRequester ?: return false
        return runCatching { requester.requestFocus(FocusDirection.Enter) }.getOrDefault(false)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        activeBinding = null
        activePresentation = null
        clearRoles()
        laidOutSnapshot = null
        stableCoordinates = null
        laidOutCheckFailure = null
        checkFailureCoordinates = null
        view.visibility = View.GONE
        composeView.disposeComposition()
        focusRequester = null
        buttonFocused = false
        composeView.tag = null
    }
}
