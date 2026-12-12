package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentDialog
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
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
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The action carries only a local random ticket, never report content or a path. */
internal enum class LogAction(val event: String, val tag: String, val action: DiagnosticLogAction?, @param:StringRes val label: Int) {
    CLEAR("diagnostic_log_clear", "clear", DiagnosticLogAction.RETRY_CLEAR, R.string.settings_capture_clear_retained),
    SAVE("diagnostic_log_save", "save", DiagnosticLogAction.SAVE, R.string.save),
    SHARE("diagnostic_log_share", "share", DiagnosticLogAction.SHARE, R.string.share),
    STOP_EXPORT("diagnostic_log_stop_export", "stop-export", DiagnosticLogAction.STOP_EXPORT, R.string.settings_capture_stop_export),
    STOP_SHARE("diagnostic_log_stop_share", "stop-share", DiagnosticLogAction.STOP_SHARE, R.string.settings_capture_stop_share),
    CLOSE("diagnostic_log_close", "close", null, R.string.close),
}

internal class LogTicket(val action: LogAction, val nonce: String)
private class LogFeedback(
    val action: DiagnosticLogAction,
    @param:StringRes val message: Int,
    val outcomeId: Long? = null,
    val acknowledge: (() -> Unit)? = null,
    val release: (() -> Unit)? = null,
)
private class LogState(val debug: Boolean, initialStatus: String) {
    var status by mutableStateOf(initialStatus)
    var focused by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var clearing by mutableStateOf(false)
    var shareReady by mutableStateOf(false)
    var shareCleanupFailed by mutableStateOf(false)
    var pending by mutableStateOf<LogTicket?>(null)
    var feedback by mutableStateOf<LogFeedback?>(null)

    fun actions(): List<LogAction> = if (debug) listOf(LogAction.STOP_EXPORT, LogAction.STOP_SHARE, LogAction.CLOSE)
        else listOf(LogAction.CLEAR, LogAction.SAVE, LogAction.SHARE, LogAction.CLOSE)
}

private class LogComponent(
    private val state: LogState,
    private val owner: WeakReference<A2uiDiagnosticLogDialog>,
) : A2uiComponent {
    override val name = "LocalDiagnosticLog"
    override val description = "Locally owned diagnostic controls"
    override val properties: List<A2uiProperty<*>> = emptyList()

    @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val context = LocalContext.current
        val actionScope = this
        val maxHeight = (LocalConfiguration.current.screenHeightDp - 64).coerceAtLeast(160).dp
        Surface(modifier = modifier.fillMaxWidth().testTag("diagnostic-log-dialog"),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(16.dp)) {
                Text(context.getString(R.string.settings_view_logs), style = MaterialTheme.typography.headlineSmall)
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("diagnostic-log-content-scroll")
                    .verticalScroll(rememberScrollState())) {
                    Text(state.status, Modifier.fillMaxWidth().padding(top = 8.dp).testTag("diagnostic-log-status"))
                    Text(context.getString(if (state.debug) R.string.settings_debug_mode_description
                        else R.string.settings_capture_clear_retained_description), Modifier.padding(top = 8.dp))
                }
                Column(Modifier.fillMaxWidth().weight(3f, fill = false).testTag("diagnostic-log-actions-scroll")
                    .verticalScroll(rememberScrollState())) {
                  state.actions().forEach { item ->
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        val enabled = state.focused && (item == LogAction.CLOSE || state.pending == null) &&
                            (state.feedback?.acknowledge == null || item == LogAction.CLOSE) &&
                            (!state.clearing || item == LogAction.CLOSE) &&
                            (!(state.busy && (item == LogAction.SHARE || item == LogAction.STOP_SHARE)) &&
                                !(state.debug && state.shareReady && item == LogAction.STOP_EXPORT))
                        Button(onClick = {
                            val ticket = owner.get()?.claim(item) ?: return@Button
                            var sent = false
                            try {
                                actionScope.dispatchAction(mapOf("event" to mapOf("name" to item.event,
                                    "context" to mapOf("ticket" to ticket.nonce))))
                                sent = true
                            } finally {
                                if (!sent) owner.get()?.cancel(ticket)
                            }
                        }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("diagnostic-log-${item.tag}")) {
                            val label = if (state.shareReady && (item == LogAction.SHARE || item == LogAction.STOP_SHARE))
                                R.string.settings_report_share_again else item.label
                            Text(context.getString(label))
                        }
                        if (state.shareReady && state.shareCleanupFailed &&
                            (item == LogAction.SHARE || item == LogAction.STOP_SHARE)) {
                            Text(context.getString(R.string.settings_report_cleanup_failed),
                                Modifier.fillMaxWidth().padding(top = 4.dp)
                                    .testTag("diagnostic-log-${item.tag}-cleanup-warning")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        val feedback = state.feedback
                        if (feedback != null && feedback.action == item.action) {
                            Text(context.getString(feedback.message),
                                Modifier.fillMaxWidth().padding(top = 4.dp).testTag("diagnostic-log-${item.tag}-feedback")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium)
                            if (feedback.acknowledge != null) {
                                TextButton(onClick = { owner.get()?.acknowledgeFeedback(feedback.action, feedback.outcomeId) },
                                    enabled = state.focused,
                                    modifier = Modifier.testTag("diagnostic-log-${item.tag}-feedback-close")) {
                                    Text(context.getString(R.string.close))
                                }
                            }
                        }
                    }
                  }
                }
            }
        }
    }
}

/** One visible presentation owns one local A2UI surface and retires all queued actions on pause/dismiss. */
internal class A2uiDiagnosticLogDialog(
    private val activity: Activity,
    debug: Boolean,
    private val onAction: (DiagnosticLogAction?) -> Boolean,
    onDismissed: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private val state = LogState(debug, if (debug) "" else activity.getString(R.string.settings_standard_log_description))
    private val dialog = ComponentDialog(activity)
    private val view = ComposeView(activity)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private var dismissed: () -> Unit = onDismissed
    private var retired = false
    private var delivering = false
    private var observer: ViewTreeObserver? = null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        state.focused = focused
        if (!focused && !delivering) state.pending = null
    }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) {
            state.focused = false
            if (!delivering) state.pending = null
            retireLeasedFeedback()
        } else if (event == Lifecycle.Event.ON_RESUME && !retired && dialog.isShowing && view.isAttachedToWindow) {
            state.focused = dialog.window?.decorView?.hasWindowFocus() == true
        }
    }

    val isShowing: Boolean get() = dialog.isShowing
    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }
    fun setStatus(text: String) { if (!retired) state.status = text }
    fun setShareReady(ready: Boolean, cleanupFailed: Boolean = false) {
        if (retired) return
        state.shareReady = ready
        state.shareCleanupFailed = ready && cleanupFailed
    }
    fun setBusy(busy: Boolean) {
        if (retired) return
        state.busy = busy
        if (busy && !delivering && (state.pending?.action == LogAction.SHARE ||
                state.pending?.action == LogAction.STOP_SHARE)) state.pending = null
    }
    fun setClearing(clearing: Boolean) { if (!retired) state.clearing = clearing }
    fun setFeedback(action: DiagnosticLogAction, @StringRes message: Int) {
        if (!retired && dialog.isShowing && state.feedback?.release == null && state.actions().any { it.action == action }) {
            state.feedback = LogFeedback(action, message)
        }
    }

    /** Retain the outcome until the user explicitly closes this action's message. */
    fun presentNoReportFailure(action: DiagnosticLogAction, @StringRes message: Int, outcomeId: Long,
        acknowledge: () -> Unit, release: () -> Unit): ComponentDialog? {
        if (!alive() || !state.focused || state.feedback?.release != null || state.actions().none { it.action == action }) return null
        state.feedback = LogFeedback(action, message, outcomeId, acknowledge, release)
        return dialog
    }

    fun acknowledgeFeedback(action: DiagnosticLogAction, outcomeId: Long?) {
        if (!alive() || !state.focused) return
        val feedback = state.feedback?.takeIf { it.action == action && it.outcomeId == outcomeId } ?: return
        val acknowledge = feedback.acknowledge ?: return
        state.feedback = null
        acknowledge()
    }

    fun retireNoReportFailure(outcomeId: Long) {
        if (state.feedback?.outcomeId == outcomeId) retireLeasedFeedback()
    }

    private fun retireLeasedFeedback() {
        val feedback = state.feedback ?: return
        val release = feedback.release ?: return
        state.feedback = null
        release()
    }

    /** Report success only while the original control can still present it. */
    fun presentClearSuccess(): Boolean {
        if (!alive() || !state.focused || LogAction.CLEAR !in state.actions()) return false
        state.feedback = LogFeedback(DiagnosticLogAction.RETRY_CLEAR, R.string.settings_capture_clear_retained_success)
        return true
    }

    fun show(): ComponentDialog {
        val app = activity.applicationContext
        val defaults = materialA2uiBasicCatalogV1(
            image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
            video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
            audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
            functions = A2uiBasicCatalogV1.Functions(app),
        )
        val weak = WeakReference(this)
        val catalog = A2uiCatalog(catalogId = "urn:tiplay:local-diagnostic-log:v1",
            components = listOf(LogComponent(state, weak)), functions = emptyList(),
            themeSchema = defaults.themeSchema, isInline = false)
        val interceptor = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction && action.surfaceId == "diagnostic-log" &&
                    action.componentId == "root" && action.context.size == 1) {
                    val nonce = action.context["ticket"] as? String
                    val kind = LogAction.entries.firstOrNull { it.event == action.eventName }
                    if (nonce != null && kind != null) withContext(Dispatchers.Main.immediate) {
                        weak.get()?.deliver(kind, nonce)
                    }
                }
                return null
            }
        }
        val processor = processorFactory(catalog, interceptor)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { if (!delivering) state.pending = null }
        })
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.setContent {
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage("diagnostic-log", catalog.id, shouldSendDataModel = false))
                processor.processMessage(A2uiUpdateComponentsMessage("diagnostic-log", listOf(
                    A2uiComponentPayload("root", "LocalDiagnosticLog", emptyMap()),
                )))
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val surface = surfaces.firstOrNull()
                if (surface != null) A2uiSurface(surface)
                else Surface(shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.padding(24.dp)) {
                        Text(activity.getString(R.string.settings_view_logs))
                        CircularProgressIndicator(Modifier.padding(top = 12.dp))
                    }
                }
            }
        }
        dialog.setContentView(view)
        dialog.setOnDismissListener { retire(notify = true) }
        try {
            lifecycle?.addObserver(lifecycleObserver)
            dialog.show()
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dialog.window?.decorView?.let { decor ->
                observer = decor.viewTreeObserver.also { it.addOnWindowFocusChangeListener(focusListener) }
                state.focused = decor.hasWindowFocus()
            }
            return dialog
        } catch (failure: Throwable) {
            retire(notify = false)
            if (dialog.isShowing) runCatching { dialog.dismiss() }
            throw failure
        }
    }

    private fun retire(notify: Boolean) {
        if (retired) return
        retired = true
        dialog.setOnDismissListener(null)
        observer?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        observer = null
        lifecycle?.removeObserver(lifecycleObserver)
        val callback = dismissed
        dismissed = {}
        state.pending = null
        state.focused = false
        retireLeasedFeedback()
        state.feedback = null
        state.status = ""
        if (notify) callback()
    }

    private fun alive() = !retired && dialog.isShowing && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed &&
        (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false)

    internal fun claim(action: LogAction): LogTicket? {
        if (!alive() || !state.focused || (state.pending != null && action != LogAction.CLOSE) ||
            (state.feedback?.acknowledge != null && action != LogAction.CLOSE) || action !in state.actions() ||
            ((state.clearing && action != LogAction.CLOSE) ||
                (state.busy && (action == LogAction.SHARE || action == LogAction.STOP_SHARE)) ||
                (state.debug && state.shareReady && action == LogAction.STOP_EXPORT))) return null
        if (action != LogAction.CLOSE) state.feedback = null
        return LogTicket(action, UUID.randomUUID().toString()).also { state.pending = it }
    }
    internal fun cancel(ticket: LogTicket) { if (state.pending === ticket) state.pending = null }

    private fun deliver(action: LogAction, nonce: String) {
        val ticket = state.pending ?: return
        if (ticket.action != action || ticket.nonce != nonce || !state.focused || !alive() ||
            (state.feedback?.acknowledge != null && action != LogAction.CLOSE) ||
            ((state.clearing && action != LogAction.CLOSE) ||
                (state.busy && (action == LogAction.SHARE || action == LogAction.STOP_SHARE)) ||
                (state.debug && state.shareReady && action == LogAction.STOP_EXPORT))) return
        delivering = true
        try {
            val close = onAction(action.action)
            if (close && !retired && dialog.isShowing) dialog.dismiss()
        } finally {
            delivering = false
            if (state.pending === ticket) state.pending = null
        }
    }
}
