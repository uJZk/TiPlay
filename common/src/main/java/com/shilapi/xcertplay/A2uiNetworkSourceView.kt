package com.shilapi.xcertplay

import android.app.Activity
import androidx.annotation.StringRes
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val NETWORK_SOURCE_SURFACE = "browser-network-source"

/** This surface carries only source identifiers and local labels, never network credentials. */
internal fun networkSourceMessages(
    activity: Activity, catalogId: String, source: BrowserConnectionDraft.Source,
): List<A2uiServerToClientMessage> = listOf(
    A2uiCreateSurfaceMessage(NETWORK_SOURCE_SURFACE, catalogId, shouldSendDataModel = false),
    A2uiUpdateDataModelMessage(NETWORK_SOURCE_SURFACE, "/source", listOf(source.name)),
    A2uiUpdateComponentsMessage(NETWORK_SOURCE_SURFACE, listOf(
        A2uiComponentPayload(id = "root", type = "ChoicePicker", properties = mapOf(
            "options" to listOf(
                mapOf("label" to activity.getString(R.string.settings_network_android_hotspot), "value" to "LOCAL"),
                mapOf("label" to activity.getString(R.string.existing_wifi_title), "value" to "LAN"),
            ),
            "value" to mapOf("path" to "/source"),
            "variant" to "mutuallyExclusive",
        )),
    )),
)

/** A stable A2UI surface controlling the existing source draft and Material radio presentation. */
internal class A2uiNetworkSourceView(
    private val activity: Activity,
    private val read: () -> BrowserConnectionDraft.Source,
    private val choose: (BrowserConnectionDraft.Source) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var selected by mutableStateOf(read().name)
    private var pending by mutableStateOf<String?>(null)
    private var activeUpdater: ((List<String>) -> Unit)? = null
    private var activeSelection: ((BrowserConnectionDraft.Source) -> Unit)? = null
    private var activeBinding: SelectionBinding? = null
    private var visibilityEpoch by mutableStateOf(0L)
    private class SelectionBinding(val updater: (List<String>) -> Unit) { var active = false }
    private var disposed by mutableStateOf(false)
    private var errorMessage by mutableStateOf<Int?>(null)
    private var errorSource by mutableStateOf<BrowserConnectionDraft.Source?>(null)

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            // Terminal disposal must not recreate a processor if this view is later reattached.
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
                                val isDisposed = disposed
                                val binding = remember(onValueChange, visibilityEpoch) { SelectionBinding(onValueChange) }
                                val select = remember(binding) {
                                    { source: BrowserConnectionDraft.Source -> selectSource(binding, source) }
                                }
                                DisposableEffect(binding, isDisposed) {
                                    if (!isDisposed) {
                                        binding.active = true
                                        activeBinding = binding
                                        activeUpdater = onValueChange
                                        activeSelection = select
                                        onValueChange(listOf(selected))
                                    }
                                    onDispose {
                                        binding.active = false
                                        if (activeBinding === binding) activeBinding = null
                                        if (activeUpdater === onValueChange) activeUpdater = null
                                        if (activeSelection === select) activeSelection = null
                                    }
                                }
                                val displayed = pending ?: value.singleOrNull()
                                val configuration = LocalConfiguration.current
                                val vertical = configuration.screenWidthDp < 400 || configuration.fontScale > 1.2f
                                SideEffect { if (pending == value.singleOrNull()) pending = null }
                                @Composable fun SourceOption(option: A2uiBasicCatalogV1.ChoicePicker.Option, itemModifier: Modifier) {
                                    val source = BrowserConnectionDraft.Source.entries.firstOrNull { it.name == option.value }
                                    val optionEnabled = enabled && source != null && !isDisposed
                                    Column(modifier = itemModifier) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                .testTag("network-source-${option.value}")
                                                .selectable(selected = option.value == displayed, enabled = optionEnabled,
                                                    role = Role.RadioButton, onClick = { if (source != null) select(source) }),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            RadioButton(selected = option.value == displayed, onClick = null, enabled = optionEnabled)
                                            Text(option.label.orEmpty(), color = MaterialTheme.colorScheme.onSurface,
                                                style = MaterialTheme.typography.bodyLarge)
                                        }
                                        if (source != null && source == errorSource) errorMessage?.let { message ->
                                            Text(activity.getString(message), color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                                                    .testTag("network-source-error")
                                                    .semantics { liveRegion = LiveRegionMode.Polite })
                                        }
                                    }
                                }
                                Column(modifier = modifier.fillMaxWidth()) {
                                    if (vertical) {
                                        Column(modifier = Modifier.fillMaxWidth().selectableGroup(),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            options.forEach { SourceOption(it, Modifier.fillMaxWidth()) }
                                        }
                                    } else {
                                        Row(modifier = Modifier.fillMaxWidth().selectableGroup(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            options.forEach { SourceOption(it, Modifier.weight(1f)) }
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    networkSourceMessages(activity, catalog.id, read()).forEach(processor::processMessage)
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    private fun selectSource(binding: SelectionBinding, source: BrowserConnectionDraft.Source) {
        if (!binding.active || disposed || activeBinding !== binding || activeUpdater !== binding.updater ||
            !view.isAttachedToWindow || !view.isShown || activity.isFinishing || activity.isDestroyed) return
        // Even choosing the current value flushes a valid pending draft.
        pending = source.name
        selected = source.name
        binding.updater(listOf(source.name))
        choose(source)
    }

    /** Retire events from the previous visible period before a hidden page can be shown again. */
    fun visibilityLost() {
        if (disposed || activeBinding == null) return
        activeBinding?.active = false
        activeBinding = null
        activeSelection = null
        activeUpdater = null
        visibilityEpoch++
    }

    fun refresh() {
        if (disposed) return
        selected = read().name
        pending = selected
        activeUpdater?.invoke(listOf(selected))
    }

    /** Keep a rejected source change and its explanation together. */
    fun showError(@StringRes message: Int, source: BrowserConnectionDraft.Source) {
        if (!disposed) { errorSource = source; errorMessage = message }
    }
    fun clearError() { errorMessage = null; errorSource = null }

    fun dispose() {
        disposed = true
        errorMessage = null
        errorSource = null
        activeUpdater = null
        activeBinding?.active = false
        activeBinding = null
        activeSelection = null
        view.visibility = android.view.View.GONE
        view.disposeComposition()
    }
}
