package com.shilapi.xcertplay

import androidx.activity.ComponentActivity
import android.view.ViewTreeObserver
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentState
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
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
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Locally owned confirmation; each opening owns its event and cannot survive cancellation. */
internal class A2uiMissingPermissionsConfirmationView(
    private val activity: ComponentActivity,
    private val stillCurrent: () -> Boolean,
    private val stale: () -> Unit,
    private val confirm: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
) {
    private class Session {
        var pending by mutableStateOf(false)
        var windowFocused by mutableStateOf(false)
    }
    private var session by mutableStateOf<Session?>(null)
    private var disposed by mutableStateOf(false)
    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            val current = session
            if (!disposed && current != null) key(current) {
                val catalog = remember(current) {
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
                                val child = observeA2uiComponentState(childId)
                                Button(
                                    onClick = {
                                        if (valid(current) && !current.pending) {
                                            current.pending = true
                                            dispatchAction(action)
                                        }
                                    },
                                    enabled = current.windowFocused && !current.pending && child is A2uiComponentState.Success && checks.all { it.condition },
                                    modifier = modifier.testTag("onboarding-missing-confirm"),
                                ) { if (child is A2uiComponentState.Success) A2uiComponent(child.component) }
                            }
                        },
                    )
                }
                val interceptor = remember(current) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == "onboarding-missing" &&
                                action.componentId == "root" && action.eventName == "confirm_missing" && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (valid(current) && current.pending) {
                                        session = null
                                        if (stillCurrent()) confirm() else stale()
                                    }
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, interceptor) { processorFactory(catalog, interceptor) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("onboarding-missing", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("onboarding-missing", listOf(
                        A2uiComponentPayload(id = "root", type = "Button", properties = mapOf(
                            "child" to "label", "action" to mapOf("event" to mapOf("name" to "confirm_missing")),
                        )),
                        A2uiComponentPayload(id = "label", type = "Text", properties = mapOf(
                            "text" to activity.getString(R.string.onboarding_continue),
                        )),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    AlertDialog(
                        modifier = Modifier.testTag("onboarding-missing-dialog"),
                        onDismissRequest = { close(current) },
                        text = {
                            val dialogView = LocalView.current
                            DisposableEffect(dialogView, current) {
                                current.windowFocused = dialogView.hasWindowFocus()
                                val observer = dialogView.viewTreeObserver
                                val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                                    val previouslyFocused = current.windowFocused
                                    current.windowFocused = focused
                                    if (previouslyFocused && !focused) close(current)
                                }
                                observer.addOnWindowFocusChangeListener(listener)
                                onDispose { if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener) }
                            }
                            Text(activity.getString(R.string.onboarding_missing_confirmation))
                        },
                        confirmButton = { surfaces.firstOrNull()?.let { A2uiSurface(it) } },
                        dismissButton = {
                            TextButton(onClick = { close(current) }, modifier = Modifier.testTag("onboarding-missing-cancel")) {
                                Text(activity.getString(android.R.string.cancel))
                            }
                        },
                    )
                }
            }
        }
    }
    private fun valid(current: Session): Boolean = !disposed && session === current && current.windowFocused && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun show(): Boolean {
        if (disposed || session != null || !view.isAttachedToWindow || !view.isShown || activity.isFinishing ||
            activity.isDestroyed || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        session = Session()
        return true
    }
    private fun close(current: Session) { if (session === current) session = null }
    fun isShowing(): Boolean = session != null
    fun dismiss() { session = null }
    fun dispose() { if (!disposed) { disposed = true; session = null; view.disposeComposition() } }
}
