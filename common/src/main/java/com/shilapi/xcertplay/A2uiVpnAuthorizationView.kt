package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local action only. Android owns the actual VPN consent and its outcome. */
internal class A2uiVpnAuthorizationView(
    private val activity: Activity,
    private val canInvoke: () -> Boolean,
    private val request: () -> Unit,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val labelResource: Int = R.string.onboarding_usb_vpn,
    private val errorResource: Int = R.string.vpn_authorization_unavailable,
    private val surfaceId: String = "onboarding-vpn",
    private val eventName: String = "request_vpn_authorization",
    private val errorTag: String = "vpn-authorization-error",
    private val clearErrorWhenGranted: Boolean = true,
) {
    private var label by mutableStateOf(activity.getString(labelResource) + " ✕")
    private var feedbackResource by mutableStateOf<Int?>(null)
    private var lastGranted: Boolean? = null
    private var statusFeedbackGranted: Boolean? = null
    private var binding: Any? = null
    private var epoch by mutableStateOf(0L)
    private var disposed by mutableStateOf(false)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) = retire()
        override fun onResume(owner: LifecycleOwner) {
            // A paused composition may not process its invalidation until after resume.
            if (!disposed) epoch++
        }
        override fun onDestroy(owner: LifecycleOwner) = dispose()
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
    private val content = ComposeView(activity).apply {
        val host = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { lifecycle?.addObserver(lifecycleObserver) }
            override fun onViewDetachedFromWindow(v: View) { retire(); lifecycle?.removeObserver(lifecycleObserver) }
        })
        setContent {
            if (!disposed) {
                val token = remember(epoch) { Any() }
                val catalog = remember(activity) {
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
                                with(MaterialA2uiBasicCatalogV1Defaults.button) {
                                    this@TypedContent.TypedContent(childId, variant, action, accessibility, checks,
                                        modifier.fillMaxWidth().heightIn(min = 48.dp))
                                }
                            }
                        },
                        text = object : A2uiBasicCatalogV1.Text {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                text: String, variant: A2uiBasicCatalogV1.Text.Variant,
                                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?, modifier: Modifier,
                            ) {
                                if (variant == A2uiBasicCatalogV1.Text.Variant.H3) {
                                    if (text.isNotEmpty()) Snackbar(modifier = modifier.fillMaxWidth().padding(top = 8.dp)
                                        .testTag(errorTag).semantics { liveRegion = LiveRegionMode.Polite }) { Text(text) }
                                } else Text(text, modifier = modifier)
                            }
                        },
                    )
                }
                val interceptor = remember(token) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == surfaceId && action.componentId == "action" &&
                                action.eventName == eventName && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (!disposed && binding === token && host.isAttachedToWindow && host.isShown &&
                                        !activity.isFinishing && !activity.isDestroyed &&
                                        lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true && canInvoke()) request()
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, token) { processorFactory(catalog, interceptor) }
                DisposableEffect(token) {
                    if (!disposed) binding = token
                    onDispose { if (binding === token) binding = null }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/label", label))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/feedback", feedbackResource?.let(activity::getString) ?: ""))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload("root", "Column", mapOf("children" to listOf("action", "feedback"))),
                        A2uiComponentPayload("action", "Button", mapOf("child" to "label", "action" to
                            mapOf("event" to mapOf("name" to eventName)))),
                        A2uiComponentPayload("label", "Text", mapOf("text" to mapOf("path" to "/label"))),
                        A2uiComponentPayload("feedback", "Text", mapOf("text" to mapOf("path" to "/feedback"), "variant" to "h3")),
                    )))
                    snapshotFlow { label to feedbackResource }.collect { (currentLabel, currentFeedback) ->
                        processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/label", currentLabel))
                        processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/feedback", currentFeedback?.let(activity::getString) ?: ""))
                    }
                }
                // A collector from a retired processor must never feed the new surface.
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        surfaces.firstOrNull()?.let { A2uiSurface(it) }
                    }
                }
            }
        }
    }

    init { view.addView(content, FrameLayout.LayoutParams(-1, -2)) }

    fun refresh(granted: Boolean) {
        if (disposed) return
        label = activity.getString(labelResource) + if (granted) " ✓" else " ✕"
        if (statusFeedbackGranted != null && statusFeedbackGranted != granted) {
            feedbackResource = null
            statusFeedbackGranted = null
        }
        if (lastGranted != null && lastGranted != granted &&
            (feedbackResource == R.string.vpn_authorization_granted ||
                feedbackResource == R.string.vpn_authorization_not_granted)) feedbackResource = null
        lastGranted = granted
        if (granted && clearErrorWhenGranted && feedbackResource == errorResource) feedbackResource = null
    }

    fun clearError() { feedbackResource = null; statusFeedbackGranted = null }
    fun showError() {
        if (!disposed) {
            statusFeedbackGranted = null
            feedbackResource = errorResource
        }
    }
    fun showStatusResult(granted: Boolean, resource: Int) {
        if (!disposed) {
            statusFeedbackGranted = granted
            feedbackResource = resource
        }
    }
    fun showPermissionResult(granted: Boolean) {
        if (!disposed) {
            statusFeedbackGranted = null
            feedbackResource = if (granted) R.string.hotspot_permission_granted else R.string.first_use_permission_not_granted
        }
    }

    fun showPermissionCanceled() { if (!disposed) {
        statusFeedbackGranted = null
        feedbackResource = R.string.first_use_permission_canceled
    } }

    fun showBusy() { if (!disposed) feedbackResource = R.string.first_use_permission_busy }
    fun showRequestFailure() { if (!disposed) feedbackResource = R.string.settings_logs_action_failed }

    fun showAuthorizationResult(granted: Boolean) {
        if (!disposed) {
            statusFeedbackGranted = null
            feedbackResource = if (granted) R.string.vpn_authorization_granted
                else R.string.vpn_authorization_not_granted
        }
    }

    private fun retire() {
        if (disposed || binding == null) return
        binding = null
        epoch++
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        binding = null
        lifecycle?.removeObserver(lifecycleObserver)
        view.visibility = View.GONE
        content.disposeComposition()
    }

}
