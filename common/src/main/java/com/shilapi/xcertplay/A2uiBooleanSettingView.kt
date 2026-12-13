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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One locally generated A2UI setting; the supplied feature owns persistence and effects. */
internal class A2uiBooleanSettingView(
    private val activity: Activity,
    private val surfaceId: String,
    @param:StringRes private val label: Int,
    @param:StringRes private val description: Int?,
    private val read: () -> Boolean,
    private val save: (Boolean) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    private val showChangeFeedback: Boolean = false,
    private val contextualFeedback: Boolean = false,
    private val feedbackText: ((Boolean) -> String)? = null,
) {
    private var selected by mutableStateOf(read())
    private var pending by mutableStateOf<Boolean?>(null)
    private var activeUpdater: ((Boolean) -> Unit)? = null
    private var activeToken: Any? = null
    private var disposed by mutableStateOf(false)
    private var changedValue by mutableStateOf<Boolean?>(null)
    private var changeFailed by mutableStateOf(false)
    private var valueUnknown by mutableStateOf(false)
    private var operation = 0L

    val view: ComposeView = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        val hostView = this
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
                                val token = remember(onValueChange) { Any() }
                                DisposableEffect(onValueChange, token) {
                                    if (!disposed) {
                                        activeToken = token
                                        activeUpdater = onValueChange
                                        onValueChange(selected)
                                    }
                                    onDispose {
                                        if (activeToken === token) {
                                            activeToken = null
                                            activeUpdater = null
                                        }
                                    }
                                }
                                SideEffect {
                                    if (pending == value) pending = null
                                    if (showChangeFeedback && pending == null && changedValue != null && changedValue != value)
                                        changedValue = null
                                }
                                val displayed = pending ?: value
                                Column(modifier.fillMaxWidth()) {
                                    val rowModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    val unknownText = activity.getString(R.string.settings_unknown_value)
                                    Row(if (valueUnknown) rowModifier.semantics(mergeDescendants = true) {
                                        disabled()
                                        role = Role.Switch
                                        stateDescription = unknownText
                                    } else rowModifier.toggleable(
                                        value = displayed, enabled = enabled, role = Role.Switch,
                                        onValueChange = { toggle(token, onValueChange, value, hostView) }),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(label, modifier = Modifier.weight(1f))
                                        if (valueUnknown) Text(unknownText)
                                        else Switch(checked = displayed, onCheckedChange = null, enabled = enabled)
                                    }
                                    if (changeFailed) {
                                        SettingChangeNotice(
                                            activity.getString(if (valueUnknown) R.string.settings_change_unknown
                                                else R.string.settings_change_incomplete),
                                            "$surfaceId-feedback", { changeFailed = false })
                                    } else if (showChangeFeedback) changedValue?.let { changed ->
                                        val state = activity.getString(if (changed) R.string.enabled_value else R.string.disabled_value)
                                        SettingChangeNotice(
                                            feedbackText?.invoke(changed) ?: if (contextualFeedback) "$label · $state" else state,
                                            "$surfaceId-feedback", { changedValue = null })
                                    }
                                    val description = this@A2uiBooleanSettingView.description?.let { activity.getString(it) }.orEmpty()
                                    if (description.isNotEmpty()) {
                                        Text(description, modifier = Modifier.padding(top = 4.dp),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/selected", selected))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "CheckBox", properties = mapOf(
                            "label" to activity.getString(label),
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

    private fun toggle(token: Any, updater: (Boolean) -> Unit, value: Boolean, hostView: android.view.View) {
        if (disposed || valueUnknown || activeToken !== token || activeUpdater !== updater || !hostView.isAttachedToWindow) return
        val currentOperation = ++operation
        changeFailed = false
        if (showChangeFeedback) changedValue = null
        // Multiple clicks may arrive before Compose observes the model update and recomposes.
        val checked = !(pending ?: value)
        pending = checked
        selected = checked
        updater(checked)
        try {
            save(checked)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (_: Exception) {
            fun stillCurrent() = !disposed && activeToken === token && activeUpdater === updater &&
                hostView.isAttachedToWindow && operation == currentOperation
            if (stillCurrent()) {
                // Read after save returns: a synchronous refresh may itself precede another write.
                // This is only an in-process value, not proof of persistence or apply.
                val actual = try { read() } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                } catch (_: Exception) { null }
                if (stillCurrent()) {
                    changeFailed = true
                    valueUnknown = actual == null
                    if (actual != null && actual != selected) {
                        selected = actual
                        pending = actual
                        updater(actual)
                    }
                }
            }
            return
        }
        if (showChangeFeedback && !disposed && activeToken === token && activeUpdater === updater &&
            hostView.isAttachedToWindow && selected == checked) {
            val confirmed = try { read() == checked } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (_: Exception) { false }
            if (confirmed && operation == currentOperation && !disposed && activeToken === token && activeUpdater === updater &&
                hostView.isAttachedToWindow && selected == checked) changedValue = checked
        }
    }

    fun refresh() {
        if (disposed) return
        selected = try { read() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failure: Exception) {
            if (valueUnknown) return
            throw failure
        }
        valueUnknown = false
        if (showChangeFeedback && changedValue != selected) changedValue = null
        pending = selected
        if (view.isAttachedToWindow) activeUpdater?.invoke(selected)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        activeToken = null
        activeUpdater = null
        view.visibility = android.view.View.GONE
        view.disposeComposition()
    }
}

/** The same in-flow Material feedback treatment used by settings actions. */
@Composable
private fun SettingChangeNotice(message: String, tag: String, dismiss: () -> Unit) {
    Snackbar(modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        dismissAction = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("$tag-dismiss"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) {
                Text(androidx.compose.ui.platform.LocalContext.current.getString(R.string.close))
            }
        }) {
        Text(message, modifier = Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
    }
}
