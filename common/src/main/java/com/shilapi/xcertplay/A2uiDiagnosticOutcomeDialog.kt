package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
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

/** Only a locally generated ticket crosses A2UI; the outcome text stays local. */
private class OutcomeState(@param:StringRes val title: Int, @param:StringRes val message: Int, val isError: Boolean) {
    var focused by mutableStateOf(false)
    var pending by mutableStateOf<String?>(null)
}

private class OutcomeComponent(
    private val state: OutcomeState,
    private val owner: WeakReference<A2uiDiagnosticOutcomeDialog>,
) : A2uiComponent {
    override val name = "LocalDiagnosticOutcome"
    override val description = "Locally owned diagnostic operation outcome"
    override val properties: List<A2uiProperty<*>> = emptyList()

    @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val context = LocalContext.current
        val scope = this
        val maxHeight = (LocalConfiguration.current.screenHeightDp - 64).coerceAtLeast(160).dp
        Surface(modifier = modifier.fillMaxWidth().testTag("diagnostic-error-dialog"),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(16.dp)) {
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Text(context.getString(state.message), Modifier.fillMaxWidth()
                        .testTag("diagnostic-error-message")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (state.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium)
                    Text(context.getString(state.title), Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.headlineSmall)
                }
                Button(onClick = {
                    val ticket = owner.get()?.claim() ?: return@Button
                    var sent = false
                    try {
                        scope.dispatchAction(mapOf("event" to mapOf("name" to "close_diagnostic_error",
                            "context" to mapOf("ticket" to ticket))))
                        sent = true
                    } finally {
                        if (!sent) owner.get()?.cancel(ticket)
                    }
                }, enabled = state.focused && state.pending == null,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp)
                        .testTag("diagnostic-error-close")) {
                    Text(context.getString(R.string.close))
                }
            }
        }
    }
}

/** Explicit close acknowledges an outcome; any other dismissal releases its presentation. */
internal class A2uiDiagnosticOutcomeDialog(
    private val activity: Activity,
    @StringRes message: Int,
    @StringRes title: Int = R.string.diagnostics,
    isError: Boolean = true,
    onAcknowledged: () -> Unit,
    onDismissed: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private val state = OutcomeState(title, message, isError)
    private val dialog = ComponentDialog(activity)
    private val view = ComposeView(activity)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private var acknowledge = onAcknowledged
    private var dismissed = onDismissed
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
        } else if (event == Lifecycle.Event.ON_RESUME && !retired && dialog.isShowing && view.isAttachedToWindow) {
            state.focused = dialog.window?.decorView?.hasWindowFocus() == true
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
        val catalog = A2uiCatalog(catalogId = "urn:tiplay:local-diagnostic-outcome:v1",
            components = listOf(OutcomeComponent(state, weak)), functions = emptyList(),
            themeSchema = defaults.themeSchema, isInline = false)
        val interceptor = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction && action.surfaceId == "diagnostic-outcome" &&
                    action.componentId == "root" && action.eventName == "close_diagnostic_error" &&
                    action.context.size == 1) {
                    val ticket = action.context["ticket"] as? String
                    if (ticket != null) withContext(Dispatchers.Main.immediate) { weak.get()?.deliver(ticket) }
                }
                return null
            }
        }
        val processor = processorFactory(catalog, interceptor)
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.setContent {
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage("diagnostic-outcome", catalog.id, shouldSendDataModel = false))
                processor.processMessage(A2uiUpdateComponentsMessage("diagnostic-outcome", listOf(
                    A2uiComponentPayload("root", "LocalDiagnosticOutcome", emptyMap()),
                )))
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val surface = surfaces.firstOrNull()
                if (surface != null) A2uiSurface(surface)
                else Surface(shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.padding(24.dp)) {
                        Text(activity.getString(state.title))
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
        state.pending = null
        state.focused = false
        if (notify) callback()
    }

    private fun alive() = !retired && dialog.isShowing && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed &&
        (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false)

    internal fun claim(): String? {
        if (!alive() || !state.focused || state.pending != null) return null
        return UUID.randomUUID().toString().also { state.pending = it }
    }

    internal fun cancel(ticket: String) { if (state.pending == ticket) state.pending = null }

    private fun deliver(ticket: String) {
        if (state.pending != ticket || !state.focused || !alive()) return
        delivering = true
        try {
            val callback = acknowledge
            acknowledge = {}
            callback()
            if (!retired && dialog.isShowing) dialog.dismiss()
        } finally {
            delivering = false
            if (state.pending == ticket) state.pending = null
        }
    }
}
