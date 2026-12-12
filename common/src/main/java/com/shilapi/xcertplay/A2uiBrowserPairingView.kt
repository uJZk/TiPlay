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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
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

/** A page-owned dialog host remains attached while the surrounding link card is refreshed. */
internal class A2uiBrowserPairingView(
    private val activity: Activity,
    private val refreshCard: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private data class Pending(val nonce: String, val row: Any, val expectedCode: String? = null)
    private class Session(val code: String) {
        val token = Any()
        var focused by mutableStateOf(false)
        var pending by mutableStateOf<Pending?>(null)
    }
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private var rowBinding: Any? = null
    private var rowView: View? = null
    private var pendingOpen by mutableStateOf<Pending?>(null)
    private var session by mutableStateOf<Session?>(null)
    private var disposed by mutableStateOf(false)
    private var windowObserver: ViewTreeObserver? = null
    private val windowFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        // The dialog has a separate window; host focus loss is normal during handoff.
        if (!focused && session == null) pendingOpen = null
    }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) retire()
    }

    val dialogHost: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) retire()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) retire()
        }
    }
    private val dialogCompose = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(lifecycleObserver)
                windowObserver = v.viewTreeObserver.also { it.addOnWindowFocusChangeListener(windowFocus) }
            }
            override fun onViewDetachedFromWindow(v: View) {
                retire()
                lifecycle?.removeObserver(lifecycleObserver)
                windowObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(windowFocus)
                windowObserver = null
            }
        })
        setContent {
            val current = session
            if (!disposed && current != null) {
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    PairingDialog(current)
                }
            }
        }
    }
    init { dialogHost.addView(dialogCompose, FrameLayout.LayoutParams(-1, -2)) }

    /** A row can be replaced by a routine card refresh without replacing the dialog owner. */
    fun row(code: String): View {
        val binding = Any()
        return ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) { rowBinding = binding; rowView = v }
                override fun onViewDetachedFromWindow(v: View) {
                    if (rowBinding === binding) { rowBinding = null; rowView = null }
                    if (pendingOpen?.row === binding) pendingOpen = null
                    session?.let { if (it.pending?.row === binding) it.pending = null }
                }
            })
            setContent {
                if (!disposed) {
                    val weak = remember { WeakReference(this@A2uiBrowserPairingView) }
                    val catalog = remember(binding) { catalog(weak, false, binding, code) }
                    val interceptor = remember(binding) { interceptor(weak, false, binding) }
                    val processor = remember(catalog, interceptor) { processorFactory(catalog, interceptor) }
                    Surface(processor, catalog, OPEN_SURFACE)
                }
            }
        }
    }

    private fun pageCurrent() = !disposed && dialogHost.isAttachedToWindow && dialogHost.isShown &&
        rowView?.let { it.isAttachedToWindow && it.isShown } == true &&
        !activity.isFinishing && !activity.isDestroyed && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    private fun currentCode(): String = TeslaBrowserLink.pairingCode(activity.applicationContext)

    private fun beginOpen(binding: Any, expectedCode: String): String? {
        if (!pageCurrent() || !activity.hasWindowFocus() || rowBinding !== binding || session != null || pendingOpen != null) return null
        if (currentCode() != expectedCode) { refreshCard(); return null }
        return UUID.randomUUID().toString().also { pendingOpen = Pending(it, binding, expectedCode) }
    }
    private fun deliverOpen(binding: Any, nonce: String) {
        val pending = pendingOpen ?: return
        if (pending.row !== binding || pending.nonce != nonce) return
        pendingOpen = null
        if (!pageCurrent() || !activity.hasWindowFocus() || rowBinding !== binding || session != null) return
        if (currentCode() != pending.expectedCode) { refreshCard(); return }
        session = Session(requireNotNull(pending.expectedCode))
    }
    private fun beginConfirm(token: Any): String? {
        val current = session ?: return null
        val binding = rowBinding ?: return null
        if (current.token !== token || !current.focused || current.pending != null || !pageCurrent() || currentCode() != current.code) return null
        return UUID.randomUUID().toString().also { current.pending = Pending(it, binding) }
    }
    private fun deliverConfirm(token: Any, nonce: String) {
        val current = session ?: return
        val pending = current.pending ?: return
        if (current.token !== token || pending.nonce != nonce) return
        current.pending = null
        if (!current.focused || !pageCurrent() || rowBinding !== pending.row || currentCode() != current.code) return
        // Preserve the native positive listener: reset and rebuild before dismissal.
        TeslaBrowserLink.newPairingCode(activity.applicationContext)
        refreshCard()
        if (session === current) session = null
    }
    private fun retire() { pendingOpen = null; session = null }

    /** Retire this page even if its view has not yet detached. */
    fun dispose() {
        if (disposed) return
        disposed = true
        retire()
        lifecycle?.removeObserver(lifecycleObserver)
        windowObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(windowFocus)
        windowObserver = null
        (rowView as? ComposeView)?.disposeComposition()
        rowBinding = null
        rowView = null
        dialogCompose.disposeComposition()
    }

    @Composable private fun PairingDialog(current: Session) {
        val weak = remember { WeakReference(this) }
        val catalog = remember(current.token) { catalog(weak, true, current.token) }
        val interceptor = remember(current.token) { interceptor(weak, true, current.token) }
        val processor = remember(catalog, interceptor) { processorFactory(catalog, interceptor) }
        AlertDialog(
            modifier = Modifier.testTag("browser-pairing-dialog"),
            onDismissRequest = { if (session === current) session = null },
            title = { Text(activity.getString(R.string.settings_browser_pairing_code)) },
            text = {
                val dialogView = LocalView.current
                DisposableEffect(dialogView, current.token) {
                    current.focused = dialogView.hasWindowFocus()
                    val observer = dialogView.viewTreeObserver
                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                        val hadFocus = current.focused
                        current.focused = focused
                        if (hadFocus && !focused && session === current) session = null
                    }
                    observer.addOnWindowFocusChangeListener(listener)
                    onDispose {
                        current.focused = false
                        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                    }
                }
                Text(activity.getString(R.string.settings_browser_pairing_code_description, current.code))
            },
            confirmButton = { Surface(processor, catalog, CONFIRM_SURFACE) },
            dismissButton = {
                TextButton(onClick = { if (session === current) session = null },
                    modifier = Modifier.testTag("browser-pairing-cancel")) { Text(activity.getString(R.string.cancel)) }
            },
        )
    }

    @Composable private fun Surface(processor: Processor, catalog: A2uiCatalog, id: String) {
        LaunchedEffect(processor) {
            launch(Dispatchers.Default) { processor.collectMessages() }
            processor.processMessage(A2uiCreateSurfaceMessage(id, catalog.id, shouldSendDataModel = false))
            processor.processMessage(A2uiUpdateComponentsMessage(id, listOf(A2uiComponentPayload("root", "LocalBrowserPairing", emptyMap()))))
        }
        val surfaces by processor.activeSurfaces.collectAsState()
        MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
            surfaces.firstOrNull()?.let { A2uiSurface(it) }
        }
    }

    private fun catalog(owner: WeakReference<A2uiBrowserPairingView>, confirm: Boolean, token: Any, code: String? = null): A2uiCatalog {
        val context = activity.applicationContext
        val base = materialA2uiBasicCatalogV1(
            image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
            video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
            audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
            functions = A2uiBasicCatalogV1.Functions(context),
        )
        val component = object : A2uiComponent {
            override val name = "LocalBrowserPairing"
            override val description = "Local browser pairing control"
            override val properties: List<A2uiProperty<*>> = emptyList()
            @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
                val scope = this
                val target = owner.get() ?: return
                val current = target.session
                val enabled = if (confirm) current?.let { it.token === token && it.focused && it.pending == null } == true
                    else current == null && target.pendingOpen == null
                Button(onClick = {
                    val nonce = if (confirm) owner.get()?.beginConfirm(token) else code?.let { owner.get()?.beginOpen(token, it) }
                    if (nonce != null) scope.dispatchAction(mapOf("event" to mapOf(
                        "name" to if (confirm) CONFIRM_EVENT else OPEN_EVENT,
                        "context" to mapOf("nonce" to nonce),
                    )))
                }, enabled = enabled, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag(if (confirm) "browser-pairing-confirm" else "browser-pairing-action")) {
                    if (confirm) Text(context.getString(R.string.settings_browser_pairing_code_new))
                    else Text(context.getString(R.string.settings_browser_pairing_code) + " · " + (code ?: ""))
                }
            }
        }
        return A2uiCatalog(catalogId = "urn:tiplay:local-browser-pairing:v1", components = listOf(component),
            functions = emptyList(), themeSchema = base.themeSchema, isInline = false)
    }

    private fun interceptor(owner: WeakReference<A2uiBrowserPairingView>, confirm: Boolean, token: Any) =
        object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction && action.surfaceId == (if (confirm) CONFIRM_SURFACE else OPEN_SURFACE) &&
                    action.componentId == "root" && action.eventName == (if (confirm) CONFIRM_EVENT else OPEN_EVENT) &&
                    action.context.size == 1) {
                    val nonce = action.context["nonce"] as? String
                    if (nonce != null) withContext(Dispatchers.Main.immediate) {
                        if (confirm) owner.get()?.deliverConfirm(token, nonce) else owner.get()?.deliverOpen(token, nonce)
                    }
                }
                return null
            }
        }

    companion object {
        private const val OPEN_SURFACE = "browser-pairing-open"
        private const val CONFIRM_SURFACE = "browser-pairing-confirm"
        private const val OPEN_EVENT = "open_pairing"
        private const val CONFIRM_EVENT = "reset_pairing"
    }
}
