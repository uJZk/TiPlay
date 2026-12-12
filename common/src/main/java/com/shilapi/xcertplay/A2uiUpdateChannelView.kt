package com.shilapi.xcertplay

import android.app.Activity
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Local A2UI update-channel choice with a Compose dialog and live stage guard. */
internal class A2uiUpdateChannelView(
    private val activity: Activity,
    private val read: () -> UpdateChannel,
    private val canChoose: () -> Boolean,
    private val choose: (UpdateChannel) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    private val dialogVisibilityChanged: (Boolean) -> Unit = {},
) {
    private var selected by mutableStateOf(read().name)
    private var statusText by mutableStateOf<String?>(null)
    fun setStatus(status: String?) { if (!disposed) statusText = status }
    private var pending by mutableStateOf<String?>(null)
    private var allowed by mutableStateOf(canChoose())
    private var activeUpdater: ((List<String>) -> Unit)? = null
    private var activeToken: Any? = null
    private var visibilityEpoch by mutableStateOf(0L)
    private class DialogBinding(
        val token: Any, val updater: (List<String>) -> Unit,
        val options: List<A2uiBasicCatalogV1.ChoicePicker.Option>, val current: String?,
    )
    private var activeDialog by mutableStateOf<DialogBinding?>(null)
    private var activeSelection: ((UpdateChannel) -> Unit)? = null
    private var activeCancel: (() -> Unit)? = null
    private var disposed by mutableStateOf(false)
    private val surfaceId = "update-channel"

    private val compositionView = ComposeView(activity).apply {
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
                                val token = remember(onValueChange, visibilityEpoch) { Any() }
                                DisposableEffect(onValueChange, token, isDisposed) {
                                    if (!isDisposed) {
                                        activeToken = token
                                        activeUpdater = onValueChange
                                        // An external refresh can arrive while the binding is retired.
                                        // Do not rewrite an identical value on every catalog rebind.
                                        if (pending != null && value.singleOrNull() != selected)
                                            onValueChange(listOf(selected))
                                    }
                                    onDispose {
                                        if (activeToken === token) {
                                            activeToken = null
                                            activeUpdater = null
                                            closeDialog()
                                        }
                                    }
                                }
                                val displayed = pending ?: value.singleOrNull()
                                SideEffect { if (pending == value.singleOrNull()) pending = null }
                                val status = statusText
                                Button(
                                    onClick = { openDialog(token, onValueChange, options, pending ?: value.singleOrNull()) },
                                    enabled = enabled && allowed && !isDisposed,
                                    modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("update-channel-action")
                                        .semantics {
                                            if (status != null) liveRegion = LiveRegionMode.Polite
                                        },
                                ) {
                                    val channelLabel = "$label · ${options.firstOrNull { it.value == displayed }?.label.orEmpty()}"
                                    // Reserve stable text space before and after a result so
                                    // the channel state remains visible without scrolling.
                                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                                        val statusWidth = maxWidth * 0.43f
                                        val stateModifier = if (status == null) Modifier.clearAndSetSemantics { }
                                            else Modifier.testTag("update-channel-inline-status")
                                        if (maxWidth < 360.dp) {
                                            Column(Modifier.fillMaxWidth()) {
                                                Text(channelLabel, modifier = Modifier.fillMaxWidth().testTag("update-channel-main-label"), minLines = 2)
                                                Text(status ?: " ", modifier = stateModifier.fillMaxWidth(),
                                                    style = androidx.compose.material3.LocalTextStyle.current.copy(lineHeight = 24.sp))
                                            }
                                        } else {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(channelLabel, modifier = Modifier.weight(1f).testTag("update-channel-main-label"), minLines = 2)
                                                Spacer(Modifier.width(8.dp))
                                                Text(status ?: " ", modifier = stateModifier.width(statusWidth), minLines = 2,
                                                    style = androidx.compose.material3.LocalTextStyle.current.copy(lineHeight = 24.sp))
                                            }
                                        }
                                    }
                                }
                                val dialog = activeDialog
                                val selection = activeSelection
                                val cancel = activeCancel
                                if (dialog != null && dialog.token === token && selection != null && cancel != null) {
                                    AlertDialog(
                                        onDismissRequest = cancel,
                                        title = { Text(label.orEmpty()) },
                                        text = {
                                            Column(Modifier.selectableGroup()) {
                                                dialog.options.forEach { option ->
                                                    val channel = UpdateChannel.entries.firstOrNull { it.name == option.value }
                                                    val checked = option.value == dialog.current
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                            .testTag("update-channel-${option.value}")
                                                            .selectable(selected = checked, enabled = channel != null,
                                                                role = Role.RadioButton,
                                                                onClick = { if (channel != null) selection(channel) }),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        RadioButton(selected = checked, onClick = null, enabled = channel != null)
                                                        Text(option.label.orEmpty(), color = MaterialTheme.colorScheme.onSurface)
                                                    }
                                                }
                                            }
                                        },
                                        confirmButton = {},
                                        dismissButton = {
                                            TextButton(onClick = cancel, modifier = Modifier.testTag("update-channel-cancel")) {
                                                Text(activity.getString(android.R.string.cancel))
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/channel", listOf(selected)))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "ChoicePicker", properties = mapOf(
                            "label" to activity.getString(R.string.settings_update_channel),
                            "options" to listOf(
                                mapOf("label" to activity.getString(R.string.settings_update_channel_stable), "value" to UpdateChannel.STABLE.name),
                                mapOf("label" to activity.getString(R.string.settings_update_channel_beta), "value" to UpdateChannel.BETA.name),
                            ),
                            "value" to mapOf("path" to "/channel"),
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

    val view = object : android.widget.FrameLayout(activity) {
        private var trackingVisibility = false
        override fun setVisibility(visibility: Int) {
            if (trackingVisibility && visibility != android.view.View.VISIBLE && this.visibility == android.view.View.VISIBLE) visibilityLost()
            super.setVisibility(visibility)
        }
        override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (trackingVisibility && visibility != android.view.View.VISIBLE) visibilityLost()
        }
        override fun onDetachedFromWindow() {
            visibilityLost()
            super.onDetachedFromWindow()
        }
        init {
            addView(compositionView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            trackingVisibility = true
        }
    }

    private fun visibilityLost() {
        closeDialog()
        if (activeToken != null) {
            activeToken = null
            activeUpdater = null
            visibilityEpoch++
        }
    }

    private fun canInteract(token: Any, updater: (List<String>) -> Unit): Boolean =
        !disposed && !activity.isFinishing && !activity.isDestroyed && allowed && canChoose() &&
            activeToken === token && activeUpdater === updater && view.isAttachedToWindow && view.isShown

    private fun openDialog(token: Any, updater: (List<String>) -> Unit,
        options: List<A2uiBasicCatalogV1.ChoicePicker.Option>, current: String?) {
        if (activeDialog != null || !canInteract(token, updater)) return
        val binding = DialogBinding(token, updater, options, current)
        activeSelection = { channel -> selectChannel(binding, channel) }
        activeCancel = { closeDialog(binding) }
        dialogVisibilityChanged(true)
        activeDialog = binding
    }

    private fun closeDialog(binding: DialogBinding? = activeDialog) {
        if (binding == null || activeDialog !== binding) return
        activeDialog = null
        activeSelection = null
        activeCancel = null
        dialogVisibilityChanged(false)
    }

    private fun selectChannel(binding: DialogBinding, channel: UpdateChannel) {
        if (activeDialog !== binding) return
        if (!canChoose()) {
            closeDialog(binding)
            refresh()
            return
        }
        if (!canInteract(binding.token, binding.updater) || binding.options.none { it.value == channel.name }) return
        closeDialog(binding)
        // Choosing the already saved value updates the projection without writing it again.
        pending = channel.name
        selected = channel.name
        binding.updater(listOf(selected))
        if (channel != read()) {
            choose(channel)
            refresh()
        }
    }

    fun refresh(invalidateOpenDialog: Boolean = false) {
        if (disposed) return
        selected = read().name
        pending = selected
        allowed = canChoose()
        if (invalidateOpenDialog) visibilityLost() else if (!allowed) closeDialog()
        if (view.isAttachedToWindow) activeUpdater?.invoke(listOf(selected))
    }

    fun dispose() {
        disposed = true
        activeToken = null
        activeUpdater = null
        closeDialog()
        view.visibility = android.view.View.GONE
        compositionView.disposeComposition()
    }
}
