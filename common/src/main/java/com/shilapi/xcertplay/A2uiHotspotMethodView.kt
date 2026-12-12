package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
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
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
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

/** Phone's local method picker. Backend operations continue independently of the dialog. */
internal class A2uiHotspotMethodView(
    private val activity: Activity,
    private val select: (HotspotAddressMethod, (HotspotAddressMethod, Int, Boolean) -> Unit, () -> Boolean) -> Unit,
    private val canRestore: () -> Boolean = { true },
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private class Session(initial: HotspotAddressMethod) {
        val id = UUID.randomUUID().toString()
        var selected by mutableStateOf(initial)
        var pending by mutableStateOf(false)
        var focused by mutableStateOf(false)
        var feedbackMethod by mutableStateOf<HotspotAddressMethod?>(null)
        var feedback by mutableStateOf<List<Int>>(emptyList())
        var nonce: String? = null
        var attempt: Any? = null
    }
    private var session by mutableStateOf<Session?>(null)
    private var systemHandoff: Session? = null
    private var systemHandoffId: String? = null
    @Volatile private var latestChoice: Any? = null
    private var pendingOpen: String? = null
    private var label by mutableStateOf(HotspotExtraAddressSettings.method(activity))
    private var disposed by mutableStateOf(false)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> {
                val handoff = systemHandoff
                if (handoff != null && session === handoff) {
                    // An accepted backend operation is independent of the temporary system window.
                    handoff.nonce = null
                    handoff.pending = false
                    session = null
                    pendingOpen = null
                } else retire()
            }
            Lifecycle.Event.ON_RESUME -> restoreHandoffIfReady()
            else -> Unit
        }
    }
    val view = object : FrameLayout(activity) {
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (isVisible) restoreHandoffIfReady() else if (systemHandoff == null) retire()
        }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == View.VISIBLE) restoreHandoffIfReady()
            else if (systemHandoff == null || lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) retire()
        }
    }
    private val compose = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(observer)
                restoreHandoffIfReady()
            }
            override fun onViewDetachedFromWindow(v: View) {
                if (systemHandoff != null && canRestore() && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == false &&
                    !activity.isFinishing && !activity.isDestroyed) {
                    systemHandoff?.let { it.focused = false; it.nonce = null; it.pending = false }
                    session = null
                    pendingOpen = null
                } else retire()
                lifecycle?.removeObserver(observer)
            }
        })
        setContent { if (!disposed) this@A2uiHotspotMethodView.Content() }
    }
    init { view.addView(compose, FrameLayout.LayoutParams(-1, -2)) }

    fun refresh() {
        val saved = HotspotExtraAddressSettings.method(activity)
        label = saved
        session?.let { current ->
            if (!current.pending && current.selected != saved) {
                current.selected = saved
                current.feedback = emptyList()
                current.feedbackMethod = null
                current.attempt = null
            }
        }
    }
    fun retire() { pendingOpen = null; systemHandoff = null; systemHandoffId = null; session = null }
    /** Keep the initiating option's feedback when returning from a system authorization window. */
    fun prepareSystemHandoff(): String? {
        val current = session ?: return null
        systemHandoff = current
        return UUID.randomUUID().toString().also { systemHandoffId = it }
    }
    fun cancelSystemHandoff(id: String?) {
        if (id != null && systemHandoffId == id) { systemHandoff = null; systemHandoffId = null }
    }
    fun completeSystemHandoff(id: String?) {
        if (session === systemHandoff && session?.focused == true) cancelSystemHandoff(id)
    }
    fun dispose() { disposed = true; retire(); compose.disposeComposition() }
    private fun current() = !disposed && canRestore() && view.isAttachedToWindow && view.isShown && !activity.isFinishing &&
        !activity.isDestroyed && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    private fun restoreHandoffIfReady() {
        val handoff = systemHandoff ?: return
        if (!canRestore()) { retire(); return }
        if (session != null || !current()) return
        if (HotspotExtraAddressSettings.method(activity) != handoff.selected) {
            retire()
            return
        }
        systemHandoff = null
        systemHandoffId = null
        session = handoff
    }
    private fun beginOpen(): String? {
        if (!current() || !activity.hasWindowFocus() || session != null || pendingOpen != null) return null
        return UUID.randomUUID().toString().also { pendingOpen = it }
    }
    private fun open(nonce: String?) {
        if (nonce == null || pendingOpen != nonce) return
        pendingOpen = null
        if (!current() || !activity.hasWindowFocus() || session != null) return
        refresh()
        session = Session(label)
    }
    private fun begin(s: Session, method: HotspotAddressMethod): String? {
        if (session !== s || !current() || !s.focused || s.pending) return null
        systemHandoff = null
        systemHandoffId = null
        val nonce = UUID.randomUUID().toString()
        s.nonce = nonce
        s.attempt = Any().also { latestChoice = it }
        s.pending = true
        s.feedback = emptyList()
        s.feedbackMethod = null
        return nonce
    }
    private fun deliver(id: String?, name: String?, nonce: String?) {
        val s = session ?: return
        val method = HotspotAddressMethod.entries.firstOrNull { it.name == name } ?: return
        if (s.id != id || nonce == null || nonce != s.nonce || !s.pending || !s.focused || !current()) return
        // Consume the SDK event before starting a backend operation: replay cannot start it twice.
        s.nonce = null
        val attempt = s.attempt ?: return
        val report: (HotspotAddressMethod, Int, Boolean) -> Unit = { saved, message, complete ->
            // A closed/replaced dialog cannot receive an old operation's result.
            val returningFromSystem = session == null && systemHandoff === s &&
                !disposed && !activity.isFinishing && !activity.isDestroyed
            if (s.attempt === attempt && ((session === s && current()) || returningFromSystem)) {
                label = saved
                s.selected = saved
                val keepWarning = s.feedbackMethod == method && R.string.settings_hotspot_shizuku_left in s.feedback
                s.feedbackMethod = method
                s.feedback = if (keepWarning && message != R.string.settings_hotspot_shizuku_left)
                    listOf(R.string.settings_hotspot_shizuku_left, message) else listOf(message)
                s.pending = !complete
            }
        }
        try {
            select(method, report) { latestChoice === attempt }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            report(HotspotExtraAddressSettings.method(activity), R.string.settings_hotspot_method_failed, true)
        }
    }

    @Composable private fun Content() {
        val weak = remember { WeakReference(this) }
        val context = activity.applicationContext
        val catalog = remember {
            val base = materialA2uiBasicCatalogV1(
                image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                functions = A2uiBasicCatalogV1.Functions(context),
            )
            val component = object : A2uiComponent {
                override val name = "LocalHotspotMethod"
                override val description = "Locally owned hotspot method selector"
                override val properties: List<A2uiProperty<*>> = emptyList()
                @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
                    val scope = this
                    val shown = label
                    Button(modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("hotspot-method-entry"),
                        onClick = {
                            val nonce = beginOpen()
                            if (nonce != null) scope.dispatchAction(mapOf("event" to mapOf(
                                "name" to "open_hotspot_method", "context" to mapOf("nonce" to nonce))))
                        }) {
                        Text(activity.getString(R.string.settings_browser_hotspot_address_repair) + " · " + activity.getString(shown.label))
                    }
                    session?.let { s ->
                        AlertDialog(modifier = Modifier.testTag("hotspot-method-dialog"), onDismissRequest = { retire() },
                            title = { Text(activity.getString(R.string.settings_browser_hotspot_address_repair)) },
                            text = {
                                val dialogView = LocalView.current
                                DisposableEffect(dialogView, s) {
                                    s.focused = dialogView.hasWindowFocus()
                                    val tree = dialogView.viewTreeObserver
                                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                                        val hadFocus = s.focused
                                        s.focused = focused
                                        if (hadFocus && !focused && systemHandoff !== s) retire()
                                        else if (focused && systemHandoff === s && session === s) {
                                            systemHandoff = null
                                            systemHandoffId = null
                                        }
                                    }
                                    tree.addOnWindowFocusChangeListener(listener)
                                    onDispose { s.focused = false; if (tree.isAlive) tree.removeOnWindowFocusChangeListener(listener) }
                                }
                                Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                                    Text(activity.getString(R.string.settings_browser_hotspot_address_explanation))
                                    HotspotAddressMethod.entries.forEach { method ->
                                        Column {
                                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("hotspot-method-option:${method.name}")
                                                .selectable(selected = s.selected == method, enabled = s.focused && !s.pending,
                                                    role = Role.RadioButton, onClick = {
                                                        val nonce = begin(s, method)
                                                        if (nonce != null) scope.dispatchAction(mapOf("event" to mapOf(
                                                            "name" to "select_hotspot_method", "context" to mapOf(
                                                                "session" to s.id, "method" to method.name, "nonce" to nonce))))
                                                    })) {
                                                RadioButton(selected = s.selected == method, onClick = null, enabled = s.focused && !s.pending)
                                                Column(Modifier.weight(1f)) {
                                                    Text(activity.getString(method.label), style = MaterialTheme.typography.bodyLarge)
                                                    // Address stays in local presentation, never in the A2UI message or event.
                                                    Text(activity.getString(method.description, HotspotExtraAddressSettings.address(activity).hostAddress.orEmpty()),
                                                        style = MaterialTheme.typography.bodySmall)
                                                }
                                            }
                                            val messages = s.feedback
                                            if (s.feedbackMethod == method && messages.isNotEmpty()) Snackbar(
                                                modifier = Modifier.fillMaxWidth().testTag("hotspot-method-feedback:${method.name}")
                                                    .semantics { liveRegion = LiveRegionMode.Polite }) {
                                                Column { messages.forEach { Text(activity.getString(it)) } }
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = { TextButton(onClick = { retire() }, modifier = Modifier.testTag("hotspot-method-close")) {
                                Text(activity.getString(R.string.close))
                            } })
                    }
                }
            }
            A2uiCatalog(catalogId = "urn:tiplay:local-hotspot-method:v1", components = listOf(component),
                functions = emptyList(), themeSchema = base.themeSchema, isInline = false)
        }
        val interceptor = remember(catalog) {
            object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction && action.surfaceId == "hotspot-method" && action.componentId == "root") {
                        withContext(Dispatchers.Main.immediate) {
                            when (action.eventName) {
                                "open_hotspot_method" -> if (action.context.size == 1)
                                    weak.get()?.open(action.context["nonce"] as? String)
                                "select_hotspot_method" -> if (action.context.size == 3) weak.get()?.deliver(
                                    action.context["session"] as? String, action.context["method"] as? String,
                                    action.context["nonce"] as? String)
                            }
                        }
                    }
                    return null
                }
            }
        }
        val processor = remember(catalog) { processorFactory(catalog, interceptor) }
        LaunchedEffect(processor) {
            launch(Dispatchers.Default) { processor.collectMessages() }
            processor.processMessage(A2uiCreateSurfaceMessage("hotspot-method", catalog.id, shouldSendDataModel = false))
            processor.processMessage(A2uiUpdateComponentsMessage("hotspot-method", listOf(
                A2uiComponentPayload("root", "LocalHotspotMethod", emptyMap()),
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
