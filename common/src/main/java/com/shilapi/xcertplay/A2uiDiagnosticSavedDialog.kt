package com.shilapi.xcertplay

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.PersistableBundle
import android.provider.DocumentsContract
import android.view.ViewTreeObserver
import androidx.activity.ComponentDialog
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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

/** Report path and URI stay in local state; only an opaque ticket crosses the A2UI boundary. */
internal enum class SavedAction(val event: String, val tag: String, @param:StringRes val label: Int) {
    COPY("copy_saved_report_path", "copy", R.string.settings_report_copy_path),
    FOLDER("open_saved_report_folder", "folder", R.string.settings_report_open_folder),
    SHARE("share_saved_report", "share", R.string.share),
    CLOSE("close_saved_report", "close", R.string.close),
}
internal data class SavedTicket(val action: SavedAction, val nonce: String)
/** An operation whose original control has retired may report a page-wide failure here. */
internal interface DiagnosticSavedPageFeedback {
    fun showPageFailure(@StringRes message: Int): Boolean
}
private data class SavedFeedback(val action: SavedAction, @param:StringRes val message: Int)
private class SavedState(path: String, @param:StringRes val warning: Int?, val offerShare: Boolean) {
    var path by mutableStateOf(path)
    var focused by mutableStateOf(false)
    var pending by mutableStateOf<SavedTicket?>(null)
    var feedback by mutableStateOf<SavedFeedback?>(null)
    var pageFailure by mutableStateOf<Int?>(null)
}

private class SavedComponent(
    private val state: SavedState,
    private val owner: WeakReference<A2uiDiagnosticSavedDialog>,
) : A2uiComponent {
    override val name = "LocalSavedDiagnosticResult"
    override val description = "Locally owned saved diagnostic report"
    override val properties: List<A2uiProperty<*>> = emptyList()

    @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val context = LocalContext.current
        val actionScope = this
        val maxHeight = (LocalConfiguration.current.screenHeightDp - 64).coerceAtLeast(160).dp
        Surface(modifier = modifier.fillMaxWidth().testTag("diagnostic-result-dialog"),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(16.dp)) {
                state.pageFailure?.let { message ->
                    Text(context.getString(message), Modifier.fillMaxWidth().padding(bottom = 8.dp)
                        .testTag("diagnostic-result-page-failure")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Text(context.getString(R.string.diagnostic_report_saved), style = MaterialTheme.typography.headlineSmall)
                Column(Modifier.fillMaxWidth().weight(1f, fill = false)
                    .testTag("diagnostic-result-path-scroll").verticalScroll(rememberScrollState())) {
                    state.warning?.let { Text(context.getString(it), Modifier.padding(top = 8.dp)) }
                    SelectionContainer {
                        Text(state.path, Modifier.fillMaxWidth().padding(top = 8.dp).testTag("diagnostic-result-path"))
                    }
                }
                Column(Modifier.fillMaxWidth().weight(3f, fill = false)
                    .testTag("diagnostic-result-actions-scroll").verticalScroll(rememberScrollState())) {
                  SavedAction.entries.filter { it != SavedAction.SHARE || state.offerShare }.forEach { action ->
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Button(onClick = {
                            val ticket = owner.get()?.claim(action) ?: return@Button
                            var sent = false
                            try {
                                actionScope.dispatchAction(mapOf("event" to mapOf("name" to action.event,
                                    "context" to mapOf("ticket" to ticket.nonce))))
                                sent = true
                            } finally {
                                if (!sent) owner.get()?.cancel(ticket)
                            }
                        }, enabled = state.focused && state.pending == null,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .testTag("diagnostic-result-${action.tag}")) {
                            Text(context.getString(action.label))
                        }
                        val feedback = state.feedback
                        if (feedback != null && feedback.action == action) {
                            Text(context.getString(feedback.message),
                                Modifier.fillMaxWidth().padding(top = 4.dp)
                                    .testTag("diagnostic-result-${action.tag}-feedback")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                  }
                }
            }
        }
    }
}

/** One presentation owns its dialog; dismissing it releases but never acknowledges the outcome. */
internal class A2uiDiagnosticSavedDialog(
    private val activity: Activity,
    report: DiagnosticExportStore.SavedReport,
    @StringRes warning: Int?,
    offerShare: Boolean,
    onAcknowledged: () -> Unit,
    onDismissed: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor,
) {
    private var report: DiagnosticExportStore.SavedReport? = report
    private var acknowledge: () -> Unit = onAcknowledged
    private var dismissed: () -> Unit = onDismissed
    private val state = SavedState(report.savedPath ?: report.uri.toString(), warning, offerShare)
    private val dialog = object : ComponentDialog(activity), DiagnosticSavedPageFeedback {
        override fun showPageFailure(@StringRes message: Int): Boolean {
            if (retired || !isShowing) return false
            state.pageFailure = message
            return true
        }
    }
    private val view = ComposeView(activity)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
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
        }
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
        val catalog = A2uiCatalog(catalogId = "urn:tiplay:local-saved-diagnostic:v1",
            components = listOf(SavedComponent(state, weak)), functions = emptyList(),
            themeSchema = defaults.themeSchema, isInline = false)
        val interceptor = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction && action.surfaceId == "saved-diagnostic-result" &&
                    action.componentId == "root" && action.context.size == 1) {
                    val nonce = action.context["ticket"] as? String
                    val kind = SavedAction.entries.firstOrNull { it.event == action.eventName }
                    if (nonce != null && kind != null) withContext(Dispatchers.Main.immediate) {
                        weak.get()?.deliver(kind, nonce)
                    }
                }
                return null
            }
        }
        val processor = processorFactory(catalog, interceptor)
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.setContent {
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage("saved-diagnostic-result", catalog.id, shouldSendDataModel = false))
                processor.processMessage(A2uiUpdateComponentsMessage("saved-diagnostic-result", listOf(
                    A2uiComponentPayload("root", "LocalSavedDiagnosticResult", emptyMap()),
                )))
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val surface = surfaces.firstOrNull()
                if (surface != null) A2uiSurface(surface)
                else Surface(shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.padding(24.dp)) {
                        Text(activity.getString(R.string.diagnostic_report_saved))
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
        acknowledge = {}
        report = null
        state.pending = null
        state.focused = false
        state.feedback = null
        state.pageFailure = null
        state.path = ""
        if (notify) callback()
    }

    private fun alive() = !retired && dialog.isShowing && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed &&
        (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false)

    internal fun claim(action: SavedAction): SavedTicket? {
        if (!alive() || !state.focused || state.pending != null || (action == SavedAction.SHARE && !state.offerShare)) return null
        state.feedback = null
        if (action == SavedAction.SHARE) state.pageFailure = null
        return SavedTicket(action, UUID.randomUUID().toString()).also { state.pending = it }
    }
    internal fun cancel(ticket: SavedTicket) { if (state.pending === ticket) state.pending = null }

    internal fun deliver(action: SavedAction, nonce: String) {
        val ticket = state.pending ?: return
        if (ticket.action != action || ticket.nonce != nonce || !state.focused || !alive()) return
        delivering = true
        try {
            when (action) {
                SavedAction.COPY -> copy(ticket)
                SavedAction.FOLDER -> openFolder(ticket)
                SavedAction.SHARE -> share(ticket)
                SavedAction.CLOSE -> {
                    val callback = acknowledge
                    acknowledge = {}
                    callback()
                    if (!retired && dialog.isShowing) dialog.dismiss()
                }
            }
        } finally {
            delivering = false
            if (state.pending === ticket) state.pending = null
        }
    }

    private fun feedback(ticket: SavedTicket, @StringRes message: Int) {
        if (!retired && dialog.isShowing && state.pending === ticket) state.feedback = SavedFeedback(ticket.action, message)
    }
    private fun copy(ticket: SavedTicket) {
        val current = report ?: return
        val copied = try {
            val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: error("Clipboard unavailable")
            val clip = ClipData.newPlainText(activity.getString(R.string.settings_report_copy_path), current.savedPath ?: current.uri.toString())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            clipboard.setPrimaryClip(clip)
            true
        } catch (_: Exception) { false }
        // Android 13+ confirms successful clipboard writes itself; failures still
        // need an in-dialog explanation tied to the copy action.
        if (!copied || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            feedback(ticket, if (copied) R.string.settings_report_path_copied else R.string.settings_logs_action_failed)
        }
    }
    private fun openFolder(ticket: SavedTicket) {
        val current = report ?: return
        val opened = try {
            val folder = BrowserDiagnosticResultUi.folderUri(current.savedPath) ?: error("Folder unavailable")
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR))
            true
        } catch (_: Exception) { false }
        if (!opened) {
            feedback(ticket, R.string.settings_report_open_folder_failed)
        } else if (!retired && dialog.isShowing) {
            val callback = acknowledge
            acknowledge = {}
            callback()
            if (!retired && dialog.isShowing) dialog.dismiss()
        }
    }
    private fun share(ticket: SavedTicket) {
        val current = report ?: return
        val sent = try {
            activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = current.mimeType
                putExtra(Intent.EXTRA_STREAM, current.uri)
                clipData = ClipData.newRawUri(activity.getString(R.string.report_clip_label), current.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, activity.getString(R.string.share_diagnostic_report)))
            true
        } catch (_: Exception) { false }
        if (!sent) feedback(ticket, R.string.settings_logs_action_failed)
    }
}
