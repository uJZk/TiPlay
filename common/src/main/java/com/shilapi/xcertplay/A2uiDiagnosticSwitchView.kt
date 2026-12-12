package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.annotation.StringRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Actual diagnostic capture state; the host owns operations and busy status. */
internal class A2uiDiagnosticSwitchView(
    private val activity: Activity,
    private val read: () -> Boolean,
    private val isBusy: () -> Boolean,
    private val change: (Boolean) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) : DiagnosticSwitchPresenter {
    private var selected by mutableStateOf(read())
    private var pending by mutableStateOf<Boolean?>(null)
    private var busy by mutableStateOf(isBusy())
    private var activeUpdater: ((Boolean) -> Unit)? = null
    private var activeToken: Any? = null
    private var interactionEpoch by mutableStateOf(0L)
    private var pendingClick: LocalInlineFeedback.ClickViewport? = null
    private var pendingToken: Any? = null
    private var stopClick: LocalInlineFeedback.ClickViewport? = null
    private var stopBinding: Any? = null
    private var navigationBinding: Any? = null
    private var navigationClick: LocalInlineFeedback.ClickViewport? = null
    private var navigationOutcomeId: Long? = null
    private var actionInFlight = false
    private val inlineFeedback = LocalInlineFeedback(activity, { view }, { !disposed && isResumed() },
        { activeToken === it || navigationBinding === it }, tag = "diagnostic-capture-feedback")
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) visibilityLost()
        if (event == Lifecycle.Event.ON_RESUME) notifyDiagnosticReady()
    }
    private var disposed by mutableStateOf(false)

    val view: ComposeView = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        val hostView = this
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                inlineFeedback.attach(v)
                captureNavigationViewport()
            }
            override fun onViewDetachedFromWindow(v: View) {
                DiagnosticLogActions.switchRetired(this@A2uiDiagnosticSwitchView)
                inlineFeedback.detach()
                stopClick = null
                stopBinding = null
                navigationBinding = null
                navigationClick = null
                navigationOutcomeId = null
                pendingClick = null
                pendingToken = null
                actionInFlight = false
                activeToken = null
                activeUpdater = null
            }
        })
        setContent {
            // Explicit page disposal is terminal; a later attach cannot restart the processor.
            if (!disposed) {
                val catalog = remember(activity) {
                    materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                        checkBox = object : A2uiBasicCatalogV1.CheckBox {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                label: String, value: Boolean, onValueChange: (Boolean) -> Unit,
                                enabled: Boolean, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
                            ) {
                                // Only the current surface's callback can mutate its A2UI model.
                                // Replay the latest host value when the surface is recreated.
                                val token = remember(onValueChange, interactionEpoch) { Any() }
                                DisposableEffect(onValueChange, token) {
                                    if (!disposed) {
                                        activeToken = token
                                        activeUpdater = onValueChange
                                        hostView.post { notifyDiagnosticReady() }
                                        if (pending != null && value != selected) onValueChange(selected)
                                    }
                                    onDispose {
                                        if (activeToken === token) {
                                            DiagnosticLogActions.switchRetired(this@A2uiDiagnosticSwitchView)
                                            activeToken = null
                                            activeUpdater = null
                                        }
                                    }
                                }
                                SideEffect {
                                    if (pending == value) pending = null
                                }
                                val displayed = pending ?: value
                                Column(modifier.fillMaxWidth()) {
                                    Column(Modifier.fillMaxWidth().toggleable(
                                        value = displayed, enabled = enabled && !busy, role = Role.Switch,
                                        onValueChange = { toggle(token, onValueChange, value, hostView) })) {
                                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Text(label, modifier = Modifier.weight(1f))
                                            Switch(checked = displayed, onCheckedChange = null, enabled = enabled && !busy)
                                        }
                                        Text(activity.getString(R.string.settings_debug_mode_description),
                                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    inlineFeedback.Content()
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("diagnostic-capture", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateDataModelMessage("diagnostic-capture", "/selected", selected))
                    processor.processMessage(A2uiUpdateComponentsMessage("diagnostic-capture", listOf(
                        A2uiComponentPayload(id = "root", type = "CheckBox", properties = mapOf(
                            "label" to activity.getString(R.string.settings_debug_logging),
                            "value" to mapOf("path" to "/selected"),
                        )),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    init { lifecycle?.addObserver(lifecycleObserver) }

    private fun isResumed(): Boolean = lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun toggle(token: Any, updater: (Boolean) -> Unit, value: Boolean, hostView: View) {
        if (disposed || activity.isFinishing || activity.isDestroyed || activeToken !== token || activeUpdater !== updater ||
            !hostView.isAttachedToWindow || !hostView.isShown || !isResumed() || actionInFlight || busy || isBusy()) return
        inlineFeedback.clearFeedback()
        actionInFlight = true
        pendingToken = token
        pendingClick = inlineFeedback.captureClickViewport(token)
        try {
            // Enabling completes synchronously; STOP has its own outcome coordinator.
            val next = !read()
            if (!next) { stopClick = pendingClick; stopBinding = token }
            change(next)
            refresh()
        } finally {
            if (pendingToken === token) {
                pendingClick = null
                pendingToken = null
                actionInFlight = false
            }
        }
    }

    fun showFeedback(@StringRes message: Int) {
        if (!disposed && pendingToken != null && pendingToken === activeToken && view.isAttachedToWindow && view.isShown &&
            !activity.isFinishing && !activity.isDestroyed && isResumed()) {
            inlineFeedback.show(message, pendingClick)
        }
    }

    override fun canPresentStop(): Boolean = !disposed && activeToken != null && isResumed() &&
        view.isAttachedToWindow && view.isShown && !activity.isFinishing && !activity.isDestroyed

    override fun presentStop(outcomeId: Long, @StringRes message: Int, persistent: Boolean, acknowledge: () -> Unit): Boolean {
        if (!canPresentStop()) return false
        val click = if (stopBinding === activeToken) stopClick else navigationClick.takeIf { navigationOutcomeId == outcomeId }
        stopClick = null
        stopBinding = null
        navigationClick = null
        navigationOutcomeId = null
        inlineFeedback.show(message, click, persistent) {
            navigationBinding = null
            acknowledge()
        }
        return true
    }

    override fun retireStop() { inlineFeedback.clearFeedback(); navigationBinding = null; navigationClick = null }

    override fun revealStop(outcomeId: Long): Boolean {
        if (navigationOutcomeId != outcomeId) return false
        val click = navigationClick ?: return false
        inlineFeedback.revealFromNavigation(click)
        navigationClick = null
        navigationOutcomeId = null
        return true
    }

    fun revealPendingDiagnostic(outcomeId: Long) {
        navigationOutcomeId = outcomeId
        if (view.isAttachedToWindow) captureNavigationViewport()
        view.post { notifyDiagnosticReady() }
    }

    private fun notifyDiagnosticReady() {
        val id = navigationOutcomeId
        if (!DiagnosticLogActions.switchReady(activity, id) && id != null) {
            navigationOutcomeId = null
            navigationBinding = null
            navigationClick = null
            // A stale explicit request must not re-route a different outcome.
        }
    }

    private fun captureNavigationViewport() {
        if (navigationOutcomeId == null || navigationOutcomeId != DiagnosticLogActions.pendingSwitchOutcomeId()) return
        val binding = Any()
        navigationBinding = binding
        navigationClick = inlineFeedback.captureClickViewport(binding)
    }

    fun stopRejected() { stopClick = null; stopBinding = null }

    fun visibilityLost() {
        DiagnosticLogActions.switchRetired(this)
        stopClick = null
        stopBinding = null
        navigationBinding = null
        navigationClick = null
        navigationOutcomeId = null
        pendingClick = null
        pendingToken = null
        actionInFlight = false
        inlineFeedback.reset()
        if (disposed || activeToken == null) return
        activeToken = null
        activeUpdater = null
        interactionEpoch++
    }

    fun refresh() {
        if (disposed) return
        selected = read()
        busy = isBusy()
        pending = selected
        if (view.isAttachedToWindow) activeUpdater?.invoke(selected)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        lifecycle?.removeObserver(lifecycleObserver)
        DiagnosticLogActions.switchRetired(this)
        stopClick = null
        stopBinding = null
        inlineFeedback.detach()
        pendingClick = null
        pendingToken = null
        actionInFlight = false
        activeToken = null
        activeUpdater = null
        view.visibility = android.view.View.GONE
        view.disposeComposition()
    }
}
