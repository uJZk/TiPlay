package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.annotation.StringRes
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A locally rendered A2UI choice with a host-owned connection-mode callback. */
internal class A2uiCarPlayModeView(
    private val activity: Activity,
    private val read: () -> BrowserCarPlaySettings.Mode,
    private val choose: (BrowserCarPlaySettings.Mode) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var selected by mutableStateOf(read().name)
    private var pending by mutableStateOf<String?>(null)
    private var activeUpdater: ((List<String>) -> Unit)? = null
    private var activeBinding: Any? = null
    private var activeDialog by mutableStateOf<DialogSession?>(null)
    private var bindingEpoch by mutableStateOf(0L)
    private var disposed by mutableStateOf(false)
    private var errorMessage by mutableStateOf<Int?>(null)
    private val surfaceId = "carplay-connection-mode"

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { retireBinding() }
        })
        setContent {
            if (!disposed) {
                val catalog = remember(activity) {
                    materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                        choicePicker = object : A2uiBasicCatalogV1.ChoicePicker {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                label: String?, options: List<A2uiBasicCatalogV1.ChoicePicker.Option>,
                                value: List<String>, variant: A2uiBasicCatalogV1.ChoicePicker.Variant,
                                displayStyle: A2uiBasicCatalogV1.ChoicePicker.DisplayStyle, filterable: Boolean,
                                onValueChange: (List<String>) -> Unit, enabled: Boolean,
                                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
                            ) {
                                val binding = remember(onValueChange, bindingEpoch) { Any() }
                                val isDisposed = disposed
                                DisposableEffect(binding, onValueChange, isDisposed) {
                                    if (!isDisposed) {
                                        activeBinding = binding
                                        activeUpdater = onValueChange
                                        // Only an external refresh waiting for this binding
                                        // needs a model write. Repeated identical writes can
                                        // cause the alpha renderer to rebind indefinitely.
                                        if (pending != null && value.singleOrNull() != selected)
                                            onValueChange(listOf(selected))
                                    }
                                    onDispose {
                                        if (activeBinding === binding) {
                                            activeBinding = null
                                            activeUpdater = null
                                            activeDialog = null
                                        }
                                    }
                                }
                                val displayed = pending ?: value.singleOrNull()
                                SideEffect { if (pending == value.singleOrNull()) pending = null }
                                Column(modifier = modifier.fillMaxWidth()) {
                                    Button(onClick = {
                                        if (canInteract(binding, onValueChange) && activeDialog == null)
                                            activeDialog = DialogSession(binding, onValueChange)
                                    }, enabled = enabled && checks.all { it.condition } && !isDisposed,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("carplay-mode-button")) {
                                        Text("$label · ${options.firstOrNull { it.value == displayed }?.label.orEmpty()}")
                                    }
                                    errorMessage?.let { message ->
                                        Text(activity.getString(message), color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                                                .testTag("carplay-mode-error")
                                                .semantics { liveRegion = LiveRegionMode.Polite })
                                    }
                                }
                                val dialog = activeDialog
                                if (dialog != null) {
                                    AlertDialog(onDismissRequest = dialog::dismiss,
                                        title = { Text(label.orEmpty()) },
                                        text = {
                                            Column(Modifier.selectableGroup()) {
                                                options.forEach { option ->
                                                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                        .testTag("carplay-mode-option-${option.value}")
                                                        .selectable(selected = displayed == option.value, role = Role.RadioButton,
                                                            enabled = enabled && !isDisposed, onClick = {
                                                                BrowserCarPlaySettings.Mode.entries
                                                                    .firstOrNull { it.name == option.value }
                                                                    ?.let(dialog::select)
                                                            }).padding(horizontal = 8.dp),
                                                        verticalAlignment = Alignment.CenterVertically) {
                                                        RadioButton(selected = displayed == option.value, onClick = null,
                                                            enabled = enabled && !isDisposed)
                                                        Text(option.label, modifier = Modifier.padding(start = 8.dp))
                                                    }
                                                }
                                            }
                                        },
                                        confirmButton = {},
                                        dismissButton = {
                                            TextButton(onClick = dialog::dismiss, modifier = Modifier.testTag("carplay-mode-cancel")) {
                                                Text(activity.getString(android.R.string.cancel))
                                            }
                                        })
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/mode", listOf(selected)))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "ChoicePicker", properties = mapOf(
                            "label" to activity.getString(R.string.settings_browser_carplay_connection_mode),
                            "options" to listOf(
                                mapOf("label" to activity.getString(R.string.settings_carplay_mode_all), "value" to "ALL"),
                                mapOf("label" to activity.getString(R.string.default_connection_wireless), "value" to "WIRELESS"),
                                mapOf("label" to activity.getString(R.string.default_connection_usb), "value" to "USB"),
                            ),
                            "value" to mapOf("path" to "/mode"),
                            "variant" to "mutuallyExclusive",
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

    private fun canInteract(binding: Any, updater: (List<String>) -> Unit): Boolean =
        !disposed && activeBinding === binding && activeUpdater === updater &&
            view.isAttachedToWindow && view.isShown && !activity.isFinishing && !activity.isDestroyed

    /** The same session handles real Compose clicks and rejects a retired dialog's late callbacks. */
    private inner class DialogSession(private val binding: Any, private val updater: (List<String>) -> Unit) {
        fun select(mode: BrowserCarPlaySettings.Mode) {
            if (activeDialog !== this || !canInteract(binding, updater)) return
            pending = mode.name
            selected = mode.name
            updater(listOf(mode.name))
            activeDialog = null
            choose(mode)
        }

        fun dismiss() { if (activeDialog === this) activeDialog = null }
    }

    private fun retireBinding() {
        activeBinding = null
        activeUpdater = null
        activeDialog = null
    }

    /** Prevent a dialog or delayed option action from crossing a hidden page period. */
    fun visibilityLost() {
        if (disposed || activeBinding == null) return
        retireBinding()
        bindingEpoch++
    }

    fun refresh() {
        if (disposed) return
        selected = read().name
        pending = selected
        activeUpdater?.invoke(listOf(selected))
    }

    /** A rejected selection remains visible directly below the mode button. */
    fun showError(@StringRes message: Int) { if (!disposed) errorMessage = message }
    fun clearError() { errorMessage = null }

    fun dispose() {
        if (disposed) return
        disposed = true
        errorMessage = null
        retireBinding()
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
