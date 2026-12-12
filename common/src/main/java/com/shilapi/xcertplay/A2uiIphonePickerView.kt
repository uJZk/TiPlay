package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Snackbar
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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

/** Local picker only. The owner must revalidate the device before making any selection persistent. */
internal class A2uiIphonePickerView(
    private val activity: Activity,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private data class ChoiceFailure(val id: String, @param:StringRes val message: Int)
    private class Session(
        var items: List<IphoneDeviceOption>,
        var selectedId: String?,
        var selected: (String) -> Unit,
        var settings: () -> Unit,
        var cancelled: () -> Unit,
        var dismissed: () -> Unit,
    ) {
        val token = Any()
        fun clear(keepDismissed: Boolean = false) {
            items = emptyList()
            selectedId = null
            pendingId = null
            choiceFailure = null
            settingsFailure = null
            selected = {}
            settings = {}
            cancelled = {}
            if (!keepDismissed) dismissed = {}
        }
        var focused by mutableStateOf(false)
        var pending by mutableStateOf(false)
        var pendingId: String? = null
        var choiceFailure by mutableStateOf<ChoiceFailure?>(null)
        var settingsFailure by mutableStateOf<Int?>(null)
    }
    private var session by mutableStateOf<Session?>(null)
    private var handoff: Session? = null
    private var disposed by mutableStateOf(false)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) retire()
    }
    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) retire()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) retire()
        }
    }
    private val compose = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { lifecycle?.addObserver(lifecycleObserver) }
            override fun onViewDetachedFromWindow(v: View) { retire(); lifecycle?.removeObserver(lifecycleObserver) }
        })
        setContent {
            val current = session
            if (!disposed && current != null) {
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    PickerDialog(current)
                }
            }
        }
    }
    init { view.addView(compose, FrameLayout.LayoutParams(-1, -2)) }

    /** IDs must be freshly generated by the caller for this one session. */
    fun open(items: List<IphoneDeviceOption>, selectedId: String? = null, onSelected: (String) -> Unit, onSettings: () -> Unit, onCancelled: () -> Unit, onDismissed: () -> Unit): Boolean {
        if (!hostCurrent() || !activity.hasWindowFocus() || session != null) return false
        require(items.map { it.id }.distinct().size == items.size && items.all { runCatching { UUID.fromString(it.id).toString() == it.id }.getOrDefault(false) })
        require(selectedId == null || items.any { it.id == selectedId })
        session = Session(items.toList(), selectedId, onSelected, onSettings, onCancelled, onDismissed)
        return true
    }
    private fun hostCurrent() = !disposed && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    private fun current(s: Session) = session === s && s.focused && !s.pending && hostCurrent()
    private fun canChoose(token: Any) = session?.let { it.token === token && current(it) } == true
    private fun beginChoice(token: Any, id: String): Boolean {
        val s = session ?: return false
        if (s.token !== token || !current(s) || s.items.none { it.id == id }) return false
        s.pending = true
        s.pendingId = id
        s.choiceFailure = null
        return true
    }
    private fun deliverChoice(s: Session, token: Any, id: String) {
        if (session !== s || s.token !== token || !s.pending || s.pendingId != id ||
            !s.focused || !hostCurrent() || s.items.none { it.id == id }) return
        val callback = s.selected
        handoff = s
        var completed = false
        try {
            callback(id)
            completed = true
        } finally {
            if (handoff === s) handoff = null
            if (!completed && session === s) { s.pending = false; s.pendingId = null }
        }
        if (session !== s) return
        s.pendingId = null
        if (s.choiceFailure != null) s.pending = false else finish(s)
    }
    private fun settings(s: Session) {
        if (!current(s)) return
        s.pending = true
        s.settingsFailure = null
        val callback = s.settings
        handoff = s
        var completed = false
        try {
            callback()
            completed = true
        } finally {
            if (handoff === s) handoff = null
            if (!completed && session === s) s.pending = false
        }
        if (session !== s) return
        if (s.settingsFailure != null) s.pending = false else finish(s)
    }
    private fun finish(s: Session) {
        if (session !== s) return
        session = null
        s.clear(keepDismissed = true)
    }
    /** Valid only during the synchronous selection/settings callback while its dialog retains focus. */
    fun handoffCurrent(): Boolean = handoff?.let { it.focused && hostCurrent() } == true
    fun reportSelectionFailure(id: String, @StringRes message: Int) {
        val s = handoff ?: return
        if (session === s && s.pending && s.pendingId == id && s.focused && hostCurrent()) {
            s.choiceFailure = ChoiceFailure(id, message)
        }
    }
    fun reportSettingsFailure(@StringRes message: Int) {
        val s = handoff ?: return
        if (session === s && s.pending && s.pendingId == null && s.focused && hostCurrent()) {
            s.settingsFailure = message
        }
    }
    private fun dismissChoiceFailure(s: Session, failure: ChoiceFailure) {
        if (session === s && s.choiceFailure === failure) s.choiceFailure = null
    }
    private fun cancel(s: Session) { if (session === s) retire() }
    fun retire() {
        handoff = null
        val old = session ?: return
        val callback = old.cancelled
        session = null
        old.clear()
        callback()
    }
    fun dispose() {
        if (disposed) return
        disposed = true; retire(); lifecycle?.removeObserver(lifecycleObserver)
        compose.disposeComposition()
    }

    @Composable private fun PickerDialog(s: Session) {
        val weak = remember { WeakReference(this) }
        val context = activity.applicationContext
        val token = s.token
        val catalog = remember(token) {
            val base = materialA2uiBasicCatalogV1(
                image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                functions = A2uiBasicCatalogV1.Functions(context),
            )
            val component = object : A2uiComponent {
                override val name = "LocalIphonePicker"
                override val description = "Locally owned iPhone selection"
                override val properties: List<A2uiProperty<*>> = emptyList()

                @Composable override fun A2uiComponentScope.Content(
                    properties: A2uiComponentProperties, modifier: Modifier,
                ) {
                    val componentScope = this
                    // The current device list is host-owned local state, not an A2UI payload.
                    val options = s.items
                    Column(modifier.fillMaxWidth().selectableGroup()) {
                        options.forEach { option ->
                            val selected = s.selectedId == option.id
                            val enabled = weak.get()?.canChoose(token) == true
                            Column {
                                Row(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .testTag("iphone-picker-option:${option.id}")
                                    .selectable(selected = selected, enabled = enabled,
                                        role = Role.RadioButton, onClick = {
                                            if (weak.get()?.beginChoice(token, option.id) == true) {
                                                componentScope.dispatchAction(mapOf("event" to mapOf(
                                                    "name" to "select_iphone", "context" to mapOf("option" to option.id),
                                                )))
                                            }
                                        })) {
                                    RadioButton(selected = selected, onClick = null, enabled = enabled)
                                    Text(option.label)
                                }
                                val failure = s.choiceFailure
                                if (failure != null && failure.id == option.id) {
                                    PickerFeedback(failure.message, "iphone-picker-option-feedback:${option.id}") {
                                        weak.get()?.dismissChoiceFailure(s, failure)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            A2uiCatalog(catalogId = "urn:tiplay:local-iphone-picker:v1", components = listOf(component),
                functions = emptyList(), themeSchema = base.themeSchema, isInline = false)
        }
        val interceptor = remember(token) {
            object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction && action.surfaceId == "iphone-picker" &&
                        action.componentId == "root" && action.eventName == "select_iphone" &&
                        action.context.size == 1) {
                        val id = action.context["option"] as? String
                        if (id != null) withContext(Dispatchers.Main.immediate) {
                            weak.get()?.deliverChoice(s, token, id)
                        }
                    }
                    // Never export device choices or malformed events from this local surface.
                    return null
                }
            }
        }
        val processor = remember(catalog, interceptor) { processorFactory(catalog, interceptor) }
        LaunchedEffect(processor) {
            launch(Dispatchers.Default) { processor.collectMessages() }
            processor.processMessage(A2uiCreateSurfaceMessage("iphone-picker", catalog.id, shouldSendDataModel = false))
            processor.processMessage(A2uiUpdateComponentsMessage("iphone-picker", listOf(
                A2uiComponentPayload("root", "LocalIphonePicker", emptyMap()),
            )))
        }
        AlertDialog(modifier = Modifier.testTag("iphone-picker-dialog"),
            onDismissRequest = { cancel(s) },
            title = { Text(activity.getString(R.string.choose_your_iphone)) },
            text = {
                val dialogView = LocalView.current
                DisposableEffect(dialogView, s) {
                    s.focused = dialogView.hasWindowFocus()
                    val observer = dialogView.viewTreeObserver
                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                        val hadFocus = s.focused
                        s.focused = focused
                        if (hadFocus && !focused) cancel(s)
                    }
                    observer.addOnWindowFocusChangeListener(listener)
                    onDispose {
                        s.focused = false
                        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                        val dismissed = s.dismissed
                        s.dismissed = {}
                        dismissed()
                    }
                }
                if (s.items.isEmpty()) Text(activity.getString(R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c))
                else Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    key(processor) {
                        val surfaces by processor.activeSurfaces.collectAsState()
                        surfaces.firstOrNull()?.let { A2uiSurface(it) }
                    }
                }
            },
            confirmButton = {
                Column {
                    TextButton(onClick = { settings(s) }, enabled = s.focused && !s.pending,
                        modifier = Modifier.testTag("iphone-picker-settings")) {
                        Text(activity.getString(R.string.settings_car_bluetooth_open_settings))
                    }
                    val failure = s.settingsFailure
                    if (failure != null) PickerFeedback(failure, "iphone-picker-settings-feedback") {
                        if (session === s && s.settingsFailure == failure) s.settingsFailure = null
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { cancel(s) }, modifier = Modifier.testTag("iphone-picker-cancel")) {
                    Text(activity.getString(R.string.common_cancel))
                }
            },
        )
    }

}

@Composable private fun PickerFeedback(@StringRes message: Int, tag: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    Snackbar(modifier = Modifier.fillMaxWidth().testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        dismissAction = { TextButton(onClick = dismiss) { Text(context.getString(R.string.close)) } }) {
        Text(context.getString(message))
    }
}
