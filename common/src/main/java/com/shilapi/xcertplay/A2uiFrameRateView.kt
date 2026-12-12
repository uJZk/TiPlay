package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Local A2UI frame-rate choice with a Material menu and a host-owned save contract. */
internal class A2uiFrameRateView(
    private val activity: Activity,
    private val read: () -> Int,
    private val choose: (Int, () -> Unit) -> Unit,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var selected by mutableStateOf(read().toString())
    private var pending by mutableStateOf<String?>(null)
    private var activeUpdater: ((List<String>) -> Unit)? = null
    private var activeToken: Any? = null
    private var activeMenu by mutableStateOf<MenuSession?>(null)
    private var selectionGeneration = 0L
    private var disposed by mutableStateOf(false)
    private val surfaceId = "frame-rate"
    private val rates = (AirPlayDisplaySettings.MIN_FPS..AirPlayDisplaySettings.MAX_FPS
        step AirPlayDisplaySettings.FPS_STEP).toList()
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) { visibilityLost() }
        override fun onDestroy(owner: LifecycleOwner) { dispose() }
    }

    val view = ComposeView(activity).apply {
        val host = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                (activity as? LifecycleOwner)?.lifecycle?.addObserver(lifecycleObserver)
            }
            override fun onViewDetachedFromWindow(v: View) {
                visibilityLost()
                (activity as? LifecycleOwner)?.lifecycle?.removeObserver(lifecycleObserver)
            }
        })
        setContent {
            // Terminal disposal must not recreate a processor if this view is later reattached.
            if (!disposed) {
                // Keep the processor/model and its binding across a hidden period.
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
                                val token = remember(onValueChange) { Any() }
                                DisposableEffect(onValueChange, token, isDisposed) {
                                    if (!isDisposed) {
                                        activeToken = token
                                        activeUpdater = onValueChange
                                        if (pending != null && value.singleOrNull() != selected)
                                            onValueChange(listOf(selected))
                                    }
                                    onDispose {
                                        if (activeToken === token) {
                                            activeToken = null
                                            activeUpdater = null
                                            closeMenu()
                                        }
                                    }
                                }
                                val displayed = pending ?: value.singleOrNull()
                                SideEffect { if (pending == value.singleOrNull()) pending = null }
                                val valid = checks.all { it.condition }
                                fun current(): Boolean = !disposed && enabled && valid && activeToken === token &&
                                    activeUpdater === onValueChange && host.isAttachedToWindow && host.isShown &&
                                    !activity.isFinishing && !activity.isDestroyed &&
                                    ((activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false)
                                Box(modifier.fillMaxWidth()) {
                                    Button(onClick = {
                                        if (current() && activeMenu == null)
                                            activeMenu = MenuSession(::current, onValueChange)
                                    }, enabled = enabled && valid && !isDisposed,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("frame-rate-choice")) {
                                        Text("$label · ${options.firstOrNull { it.value == displayed }?.label.orEmpty()}")
                                    }
                                    val menu = activeMenu
                                    DropdownMenu(expanded = menu != null, onDismissRequest = { menu?.dismiss() }) {
                                        options.forEach { option ->
                                            DropdownMenuItem(text = { Text(option.label) }, onClick = {
                                                option.value.toIntOrNull()?.let { menu?.select(it) }
                                            }, modifier = Modifier.testTag("frame-rate-option-${option.value}").semantics {
                                                role = Role.RadioButton
                                                selected = option.value == displayed
                                            })
                                        }
                                        DropdownMenuItem(text = { Text(activity.getString(R.string.cancel)) }, onClick = {
                                            menu?.dismiss()
                                        }, modifier = Modifier.testTag("frame-rate-cancel"))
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
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/fps", listOf(selected)))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "ChoicePicker", properties = mapOf(
                            "label" to activity.getString(R.string.frame_rate),
                            "options" to rates.map { mapOf("label" to "$it fps", "value" to it.toString()) },
                            "value" to mapOf("path" to "/fps"),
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

    /** Same session handles Material clicks and rejects callbacks from an earlier menu. */
    private inner class MenuSession(
        private val current: () -> Boolean,
        private val updater: (List<String>) -> Unit,
    ) {
        fun select(fps: Int) {
            if (activeMenu !== this || !current() || fps !in rates) return
            closeMenu()
            val selection = ++selectionGeneration
            val value = fps.toString()
            pending = value
            selected = value
            updater(listOf(value))
            choose(fps) {
                if (current() && selection == selectionGeneration) {
                    pending = value
                    selected = value
                }
            }
        }

        fun dismiss() { if (activeMenu === this) closeMenu() }
    }

    private fun closeMenu() { activeMenu = null }

    fun refresh() {
        if (disposed) return
        val current = read().toString()
        if (selected != current) {
            selectionGeneration++
            closeMenu()
        }
        selected = current
        pending = selected
        if (view.isAttachedToWindow && view.isShown) activeUpdater?.invoke(listOf(selected))
    }

    /** Retire the current menu and pending completion, including same-frame hide/show. */
    fun visibilityLost() {
        if (disposed) return
        selectionGeneration++
        closeMenu()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        (activity as? LifecycleOwner)?.lifecycle?.removeObserver(lifecycleObserver)
        activeToken = null
        activeUpdater = null
        selectionGeneration++
        closeMenu()
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
