package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local A2UI action; busy operations disable the Material control and reject queued actions. */
internal class A2uiDiagnosticReportActionView(
    private val activity: Activity,
    private val isBusy: () -> Boolean,
    private val onAction: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private var activeBinding: Any? = null
    private var enabled by mutableStateOf(!isBusy())
    private var bindingEpoch by mutableStateOf(0L)
    private var disposed by mutableStateOf(false)
    val view: ComposeView = ComposeView(activity).apply {
        val hostView = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { activeBinding = null }
        })
        setContent {
            if (!disposed) {
                val binding = remember(activity, bindingEpoch) { Any() }
                val catalog = remember(activity, binding) {
                    materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                        button = object : A2uiBasicCatalogV1.Button {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                childId: String, variant: A2uiBasicCatalogV1.Button.Variant,
                                action: Map<String, Any?>, accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?,
                                checks: List<A2uiBasicCatalogV1.CheckRule>, modifier: Modifier,
                            ) {
                                val scope = this
                                val valid = checks.all { it.condition }
                                Button(onClick = {
                                    if (!disposed && enabled && valid && !isBusy() && activeBinding === binding &&
                                        hostView.isAttachedToWindow && hostView.isShown && !activity.isFinishing && !activity.isDestroyed) {
                                        scope.dispatchAction(action)
                                    }
                                }, enabled = enabled && valid && !disposed,
                                    modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text(activity.getString(R.string.settings_view_logs))
                                }
                            }
                        },
                    )
                }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == "diagnostic-report" &&
                                action.componentId == "root" && action.eventName == "show_report" && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (!disposed && enabled && !isBusy() && activeBinding === binding &&
                                        hostView.isAttachedToWindow && hostView.isShown && !activity.isFinishing && !activity.isDestroyed) onAction()
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    if (!disposed) activeBinding = binding
                    onDispose { if (activeBinding === binding) activeBinding = null }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("diagnostic-report", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("diagnostic-report", listOf(
                        A2uiComponentPayload("root", "Button", mapOf(
                            "child" to "label", "action" to mapOf("event" to mapOf("name" to "show_report")),
                        )),
                        A2uiComponentPayload("label", "Text", mapOf("text" to activity.getString(R.string.settings_view_logs))),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    /** Retire actions from the preceding busy period even if delivery was delayed. */
    fun setBusy(busy: Boolean) {
        if (disposed || enabled == !busy) return
        activeBinding = null
        enabled = !busy
        bindingEpoch++
    }

    fun refresh() = setBusy(isBusy())

    /** A hidden page invalidates queued actions, including after it becomes visible again. */
    fun visibilityLost() {
        if (disposed || activeBinding == null) return
        activeBinding = null
        bindingEpoch++
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        activeBinding = null
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
