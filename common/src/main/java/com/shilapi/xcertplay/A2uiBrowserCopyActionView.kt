package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local A2UI copy action and its short-lived, button-anchored Material feedback. */
internal class A2uiBrowserCopyActionView(
    private val activity: Activity,
    private val onCopy: () -> Boolean,
    private val systemConfirmsCopy: Boolean = false,
    private val processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val feedbackScheduler: LocalFeedbackScheduler = MainThreadFeedbackScheduler(),
    private val feedbackTimeoutMillis: (Activity) -> Long = ::recommendedFeedbackTimeout,
    private val postReveal: (View, Runnable) -> Unit = { host, task -> host.post(task) },
) {
    private val inlineFeedback = LocalInlineFeedback(activity, { view }, { !disposed && isResumed() },
        { activeBinding === it }, feedbackScheduler, feedbackTimeoutMillis, postReveal, FEEDBACK_TAG)
    private var pendingClick: LocalInlineFeedback.ClickViewport? = null
    private var pendingDispatch: Any? = null
    private var activeBinding: Any? = null
    private var visibilityEpoch by mutableStateOf(0L)
    private var effectivelyVisible = false
    private var windowFocusObserved: Boolean? = null
    private var disposed by mutableStateOf(false)
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) { retireForPause() }
        override fun onResume(owner: LifecycleOwner) {
            // Create a fresh binding even if the paused page remained attached and visible.
            if (!disposed) visibilityEpoch++
        }
        override fun onDestroy(owner: LifecycleOwner) { dispose() }
    }

    /** Retire the old action even when an ancestor hides and shows in the same frame. */
    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            changeWindowFocus(hasWindowFocus)
        }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) changeEffectiveVisibility(false)
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            changeEffectiveVisibility(isVisible)
        }
    }.apply { tag = "browser_link_copy_action" }

    // Focus loss revokes queued actions without erasing already delivered feedback.
    private fun changeWindowFocus(focused: Boolean) {
        if (disposed || windowFocusObserved == focused) return
        windowFocusObserved = focused
        activeBinding = null
        pendingClick = null
        pendingDispatch = null
        visibilityEpoch++
    }

    private fun changeEffectiveVisibility(visible: Boolean) {
        if (disposed) return
        val retireActive = !visible && activeBinding != null
        if (!visible) {
            activeBinding = null
            pendingClick = null
            pendingDispatch = null
            inlineFeedback.reset()
        }
        if (effectivelyVisible != visible || retireActive) {
            effectivelyVisible = visible
            visibilityEpoch++
        }
    }

    private fun retireForPause() {
        if (disposed) return
        val hadBinding = activeBinding != null
        activeBinding = null
        pendingClick = null
        pendingDispatch = null
        inlineFeedback.reset()
        if (hadBinding) visibilityEpoch++
    }

    private val composeView = ComposeView(activity).apply {
        val host = this
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                (activity as? LifecycleOwner)?.lifecycle?.addObserver(lifecycleObserver)
                inlineFeedback.attach(v)
            }
            override fun onViewDetachedFromWindow(v: View) {
                (activity as? LifecycleOwner)?.lifecycle?.removeObserver(lifecycleObserver)
                activeBinding = null
                pendingClick = null
                pendingDispatch = null
                windowFocusObserved = null
                inlineFeedback.detach()
            }
        })
        setContent {
            if (!disposed) {
                val binding = remember(activity, visibilityEpoch) { Any() }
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
                                    if (valid && canInteract(host, binding) && pendingDispatch == null) {
                                        val dispatch = Any()
                                        pendingDispatch = dispatch
                                        pendingClick = inlineFeedback.captureClickViewport(binding)
                                        var sent = false
                                        try {
                                            scope.dispatchAction(action)
                                            sent = true
                                        } finally {
                                            if (!sent && activeBinding === binding && pendingDispatch === dispatch) {
                                                pendingDispatch = null
                                                pendingClick = null
                                            }
                                        }
                                    }
                                }, enabled = valid && !disposed,
                                    modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ACTION_TAG)) {
                                    Text(activity.getString(R.string.settings_browser_link_copy))
                                }
                            }
                        },
                        text = object : A2uiBasicCatalogV1.Text {
                            @Composable override fun A2uiComponentScope.TypedContent(
                                text: String, variant: A2uiBasicCatalogV1.Text.Variant,
                                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?, modifier: Modifier,
                            ) {
                                inlineFeedback.Content()
                            }
                        },
                    )
                }
                val interceptor = remember(binding) {
                    object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            if (action is A2uiEventAction && action.surfaceId == SURFACE_ID &&
                                action.componentId == "copy" && action.eventName == "copy_browser_link" && action.context.isEmpty()) {
                                withContext(Dispatchers.Main.immediate) {
                                    val dispatch = pendingDispatch
                                    if (activeBinding === binding && dispatch != null) {
                                        try {
                                            if (canInteract(host, binding)) {
                                                // A new attempt replaces an earlier result even if the
                                                // system clipboard overlay takes window focus afterward.
                                                inlineFeedback.clearFeedback()
                                                val copied = onCopy()
                                                if (canInteract(host, binding)) {
                                                    // Android 13+ shows its own clipboard confirmation.
                                                    if (!copied || !systemConfirmsCopy) inlineFeedback.show(
                                                        if (copied) R.string.settings_browser_link_copied
                                                        else R.string.settings_browser_link_copy_failed, pendingClick)
                                                }
                                            }
                                        } finally {
                                            if (activeBinding === binding && pendingDispatch === dispatch) {
                                                pendingClick = null
                                                pendingDispatch = null
                                            }
                                        }
                                    }
                                }
                            }
                            return null
                        }
                    }
                }
                val processor = remember(catalog, binding) { processorFactory(catalog, interceptor) }
                DisposableEffect(binding) {
                    if (!disposed && host.isShown && host.hasWindowFocus() && isResumed()) activeBinding = binding
                    onDispose { if (activeBinding === binding) activeBinding = null }
                }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(SURFACE_ID, catalog.id, shouldSendDataModel = false))
                    // Only local, fixed user-facing labels cross the A2UI boundary. The URL and pairing code do not.
                    processor.processMessage(A2uiUpdateComponentsMessage(SURFACE_ID, listOf(
                        A2uiComponentPayload("root", "Column", mapOf("children" to listOf("copy", "feedback"))),
                        A2uiComponentPayload("copy", "Button", mapOf("child" to "label", "action" to
                            mapOf("event" to mapOf("name" to "copy_browser_link")))),
                        A2uiComponentPayload("label", "Text", mapOf("text" to activity.getString(R.string.settings_browser_link_copy))),
                        A2uiComponentPayload("feedback", "Text", mapOf("text" to activity.getString(R.string.settings_browser_link_copied))),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    init { view.addView(composeView, FrameLayout.LayoutParams(-1, -2)) }

    private fun isResumed() =
        (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false

    private fun canInteract(host: View, binding: Any) = !disposed && activeBinding === binding && isResumed() &&
        host.isAttachedToWindow && host.isShown && host.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed

    fun dispose() {
        if (disposed) return
        disposed = true
        (activity as? LifecycleOwner)?.lifecycle?.removeObserver(lifecycleObserver)
        activeBinding = null
        pendingClick = null
        pendingDispatch = null
        inlineFeedback.detach()
        view.visibility = View.GONE
        composeView.disposeComposition()
    }

    private companion object {
        const val SURFACE_ID = "browser-link-copy"
        const val ACTION_TAG = "browser-link-copy-action"
        const val FEEDBACK_TAG = "browser-link-copy-feedback"
    }
}
