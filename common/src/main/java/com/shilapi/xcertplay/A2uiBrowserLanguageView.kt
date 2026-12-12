package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentState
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
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.a2ui.model.protocol.A2uiUserAction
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Phone/browser language chooser; AppLocale remains the source of truth. */
internal class A2uiBrowserLanguageView(
    private val activity: Activity,
    private val processorFactory: (A2uiCatalog) -> Processor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    private val confirmProcessorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private class Session(val token: Any, val binding: Any, val initial: String, val update: (List<String>) -> Unit) {
        // Match the existing picker: an unsupported platform locale initially
        // highlights System, but the true initial value remains the stale guard.
        var selected by mutableStateOf(initial.takeIf { it in AppLocale.ALL } ?: AppLocale.SYSTEM)
        var pending by mutableStateOf(false)
        var windowFocused by mutableStateOf(false)
    }
    private var session by mutableStateOf<Session?>(null)
    private var activeBinding: Any? = null
    private var visibilityEpoch by mutableStateOf(0L)
    private var disposed by mutableStateOf(false)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val lifecycleObserver = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) visibilityLost() }
    private val windowFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        // An open dialog owns its own window focus; don't cancel normal handoff.
        if (!focused && session == null) visibilityLost()
    }
    private var windowObserver: ViewTreeObserver? = null

    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) visibilityLost()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) visibilityLost()
        }
    }
    private val composeView = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(lifecycleObserver)
                windowObserver = v.viewTreeObserver.also { it.addOnWindowFocusChangeListener(windowFocusListener) }
            }
            override fun onViewDetachedFromWindow(v: View) {
                visibilityLost()
                lifecycle?.removeObserver(lifecycleObserver)
                removeWindowObserver()
            }
        })
        setContent {
            if (!disposed) {
                val binding = remember(visibilityEpoch) { Any() }
                val catalog = remember(activity, binding) {
                    materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity.applicationContext),
                        choicePicker = object : A2uiBasicCatalogV1.ChoicePicker {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                label: String?, options: List<A2uiBasicCatalogV1.ChoicePicker.Option>,
                                value: List<String>, variant: A2uiBasicCatalogV1.ChoicePicker.Variant,
                                displayStyle: A2uiBasicCatalogV1.ChoicePicker.DisplayStyle, filterable: Boolean,
                                onValueChange: (List<String>) -> Unit, enabled: Boolean,
                                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
                            ) {
                                Button(onClick = { open(binding, onValueChange) },
                                    enabled = enabled && checks.all { it.condition } && !disposed,
                                    modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("browser_language_action")) {
                                    Text(label.orEmpty())
                                }
                                val current = session
                                if (current != null && current.binding === binding) {
                                    LanguageDialog(current, options)
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                DisposableEffect(binding) {
                    if (!disposed) activeBinding = binding
                    onDispose { if (activeBinding === binding) { activeBinding = null; session = null } }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("browser-language", catalog.id))
                    val initial = AppLocale.preference(activity).takeIf { it in AppLocale.ALL } ?: AppLocale.SYSTEM
                    processor.processMessage(A2uiUpdateDataModelMessage("browser-language", "/language", listOf(initial)))
                    processor.processMessage(A2uiUpdateComponentsMessage("browser-language", listOf(
                        A2uiComponentPayload("root", "ChoicePicker", mapOf(
                            "label" to activity.getString(R.string.language_app_language),
                            "options" to AppLocale.ALL.map { mapOf("label" to AppLocale.displayName(activity, it), "value" to it) },
                            "value" to mapOf("path" to "/language"), "variant" to "mutuallyExclusive",
                        )),
                    )))
                }
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        surfaces.firstOrNull()?.let { A2uiSurface(it) }
                    }
                }
            }
        }
    }
    init { view.addView(composeView, FrameLayout.LayoutParams(-1, -2)) }

    @Composable private fun LanguageDialog(current: Session, options: List<A2uiBasicCatalogV1.ChoicePicker.Option>) {
        val weak = remember { WeakReference(this) }
        val token = current.token
        val app = activity.applicationContext
        val catalog = remember(token) { confirmCatalog(app, weak, token) }
        val interceptor = remember(token) {
            object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction && action.surfaceId == "browser-language-confirm" &&
                        action.componentId == "root" && action.eventName == "apply_language" && action.context.isEmpty()) {
                        withContext(Dispatchers.Main.immediate) { weak.get()?.deliverConfirm(token) }
                    }
                    return null
                }
            }
        }
        val processor = remember(token) { confirmProcessorFactory(catalog, interceptor) }
        // Resolve while attached; an indefinitely suspended interceptor must not
        // retain the Activity through the processor collector's coroutine.
        val confirmText = activity.getString(R.string.language_apply)
        LaunchedEffect(processor) {
            launch(Dispatchers.Default) { processor.collectMessages() }
            processor.processMessage(A2uiCreateSurfaceMessage("browser-language-confirm", catalog.id, shouldSendDataModel = false))
            processor.processMessage(A2uiUpdateComponentsMessage("browser-language-confirm", listOf(
                A2uiComponentPayload("root", "Button", mapOf("child" to "label", "action" to mapOf("event" to mapOf("name" to "apply_language")))),
                A2uiComponentPayload("label", "Text", mapOf("text" to confirmText)),
            )))
        }
        val surfaces by processor.activeSurfaces.collectAsState()
        AlertDialog(modifier = Modifier.testTag("browser-language-dialog"),
            onDismissRequest = { close(current) },
            title = { Text(activity.getString(R.string.language_app_language)) },
            text = {
                val dialogView = LocalView.current
                DisposableEffect(dialogView, token) {
                    current.windowFocused = dialogView.hasWindowFocus()
                    val observer = dialogView.viewTreeObserver
                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                        val hadFocus = current.windowFocused
                        current.windowFocused = focused
                        if (hadFocus && !focused) close(current)
                    }
                    observer.addOnWindowFocusChangeListener(listener)
                    onDispose { if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener) }
                }
                Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { option ->
                        val value = option.value
                        val selected = current.selected == value
                        Row(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("browser-language-option:$value")
                            .selectable(selected = selected, enabled = value in AppLocale.ALL && !current.pending && current.windowFocused,
                                role = Role.RadioButton, onClick = { select(current, value) }),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = selected, onClick = null, enabled = value in AppLocale.ALL && !current.pending && current.windowFocused)
                            Text(option.label.orEmpty())
                        }
                    }
                }
            },
            confirmButton = { surfaces.firstOrNull()?.let { A2uiSurface(it) } },
            dismissButton = {
                TextButton(onClick = { close(current) }, modifier = Modifier.testTag("browser-language-cancel")) {
                    Text(activity.getString(R.string.common_cancel))
                }
            },
        )
    }

    private fun canInteract(binding: Any): Boolean = !disposed && activeBinding === binding &&
        view.isAttachedToWindow && view.isShown && !activity.isFinishing && !activity.isDestroyed &&
        lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    private fun valid(current: Session): Boolean = session === current && current.windowFocused && canInteract(current.binding) &&
        AppLocale.preference(activity) == current.initial
    private fun open(binding: Any, update: (List<String>) -> Unit) {
        if (session != null || !activity.hasWindowFocus() || !canInteract(binding)) return
        session = Session(Any(), binding, AppLocale.preference(activity), update)
    }
    private fun stale(current: Session): Boolean {
        if (session !== current || AppLocale.preference(activity) == current.initial) return false
        close(current)
        return true
    }
    private fun select(current: Session, value: String) {
        if (stale(current) || !valid(current) || value !in AppLocale.ALL || current.pending) return
        current.selected = value
    }
    private fun close(current: Session) { if (session === current) session = null }
    internal fun beginConfirm(token: Any): Boolean {
        val current = session ?: return false
        if (current.token !== token || current.pending || stale(current) || !valid(current)) return false
        current.pending = true
        return true
    }
    internal fun confirmEnabled(token: Any): Boolean {
        val current = session ?: return false
        return current.token === token && !current.pending && current.windowFocused
    }
    internal fun deliverConfirm(token: Any) {
        val current = session ?: return
        if (current.token !== token || !current.pending) return
        if (!valid(current)) { close(current); return }
        val selected = current.selected
        val initial = current.initial
        val binding = current.binding
        val update = current.update
        close(current)
        if (selected == initial) return
        update(listOf(selected))
        if (!canInteract(binding) || session != null || AppLocale.preference(activity) != initial) return
        AppLocale.save(activity, selected)
        if (Build.VERSION.SDK_INT < 33) activity.recreate()
    }
    fun visibilityLost() {
        session = null
        if (activeBinding != null) { activeBinding = null; visibilityEpoch++ }
    }
    private fun removeWindowObserver() {
        windowObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(windowFocusListener)
        windowObserver = null
    }
    fun dispose() {
        if (disposed) return
        disposed = true
        session = null; activeBinding = null
        lifecycle?.removeObserver(lifecycleObserver)
        removeWindowObserver()
        view.visibility = View.GONE
        composeView.disposeComposition()
    }
}

/** This catalog holds only an application context, weak owner and an opaque per-dialog token. */
private fun confirmCatalog(context: Context, owner: WeakReference<A2uiBrowserLanguageView>, token: Any): A2uiCatalog =
    materialA2uiBasicCatalogV1(
        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
        functions = A2uiBasicCatalogV1.Functions(context),
        button = object : A2uiBasicCatalogV1.Button {
            @Composable override fun A2uiComponentScope.TypedContent(
                childId: String, variant: A2uiBasicCatalogV1.Button.Variant,
                action: Map<String, Any?>, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
            ) {
                val child = observeA2uiComponentState(childId)
                Button(onClick = { if (owner.get()?.beginConfirm(token) == true) dispatchAction(action) },
                    enabled = owner.get()?.confirmEnabled(token) == true && child is A2uiComponentState.Success && checks.all { it.condition },
                    modifier = modifier.testTag("browser-language-apply")) {
                    if (child is A2uiComponentState.Success) A2uiComponent(child.component)
                }
            }
        },
    )
