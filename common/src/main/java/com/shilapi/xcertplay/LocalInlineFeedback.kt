package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import android.widget.ScrollView
import androidx.annotation.StringRes
import androidx.core.widget.NestedScrollView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlin.math.ceil
import kotlin.math.floor

/** Each local result owns its expiration callback on the Android main thread. */
internal interface LocalFeedbackScheduler {
    fun postDelayed(action: Runnable, delayMillis: Long)
    fun remove(action: Runnable)
}

internal class MainThreadFeedbackScheduler : LocalFeedbackScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun postDelayed(action: Runnable, delayMillis: Long) { handler.postDelayed(action, delayMillis) }
    override fun remove(action: Runnable) { handler.removeCallbacks(action) }
}

internal fun recommendedFeedbackTimeout(activity: Activity): Long {
    val access = activity.getSystemService(AccessibilityManager::class.java)
    if (Build.VERSION.SDK_INT < 29) return if (access?.isTouchExplorationEnabled == true) Int.MAX_VALUE.toLong() else 4_000L
    return (access?.getRecommendedTimeoutMillis(4_000,
        AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS) ?: 4_000).toLong()
}

/** Shared in-flow feedback with action-scoped viewport and lifecycle ownership. */
internal class LocalInlineFeedback(
    private val activity: Activity,
    private val host: () -> View,
    private val canShow: () -> Boolean,
    private val isBindingActive: (Any) -> Boolean,
    private val feedbackScheduler: LocalFeedbackScheduler = MainThreadFeedbackScheduler(),
    private val feedbackTimeoutMillis: (Activity) -> Long = ::recommendedFeedbackTimeout,
    private val postReveal: (View, Runnable) -> Unit = { view, task -> view.post(task) },
    private val tag: String,
) {
    private val view get() = host()
    internal data class ClickViewport(val view: View, val x: Int, val y: Int, val generation: Long, val binding: Any)
    private data class Feedback(@param:StringRes val message: Int, val sequence: Long, var click: ClickViewport?,
        val persistent: Boolean, val acknowledged: (() -> Unit)?, val formatArgument: Int?) {
        var revealAttempted = false
    }
    private var trackedViewport: View? = null
    private var viewportX = 0
    private var viewportY = 0
    private var viewportGeneration = 0L
    private var feedback by mutableStateOf<Feedback?>(null)
    private var feedbackSequence = 0L
    private var pendingExpiration: Runnable? = null
    private var expirationOwner: Feedback? = null
    private var feedbackBounds: Rect? = null
    private var scrollObserver: ViewTreeObserver? = null
    private fun recheckFeedbackVisibility() {
        val current = feedback
        val bounds = feedbackBounds
        if (current == null || bounds == null) return
        if (!fullyVisible(bounds) && expirationOwner === current && pendingExpiration != null) {
            pendingExpiration?.let(feedbackScheduler::remove)
            pendingExpiration = null
            expirationOwner = null
        }
        if (expirationOwner !== current) startFeedbackExpirationIfVisible(current, bounds)
    }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        observeViewportMovement()
        recheckFeedbackVisibility()
    }
    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        // A parent can reveal a laid-out footer without moving the Compose node.
        // Recheck before drawing as well as when Android reports a scroll.
        recheckFeedbackVisibility()
        true
    }

    fun attach(host: View) {
        removeScrollObserver()
        host.viewTreeObserver.also { observer ->
            scrollObserver = observer
            observer.addOnScrollChangedListener(scrollListener)
            observer.addOnPreDrawListener(preDrawListener)
        }
    }
    fun detach() { removeScrollObserver(); reset() }
    fun reset() { trackedViewport = null; clearFeedback() }
    fun show(@StringRes message: Int, click: ClickViewport?, persistent: Boolean = false,
             formatArgument: Int? = null, acknowledged: (() -> Unit)? = null) {
        if (!view.isAttachedToWindow || !view.isShown || activity.isFinishing || activity.isDestroyed || !canShow()) return
        clearFeedback()
        feedback = Feedback(message, ++feedbackSequence, click, persistent, acknowledged, formatArgument)
    }

    fun revealFromNavigation(click: ClickViewport) {
        val current = feedback ?: return
        current.click = click
        current.revealAttempted = false
        feedbackBounds?.let { feedbackLaidOut(current, it) }
    }

    @Composable fun Content() {
        val current = feedback
        if (current != null) key(current.sequence) {
            Snackbar(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                .onGloballyPositioned { coordinates ->
                    if (coordinates.isAttached) {
                        val origin = coordinates.positionInRoot()
                        val bounds = Rect(floor(origin.x).toInt(), floor(origin.y).toInt(),
                            ceil(origin.x + coordinates.size.width).toInt(),
                            ceil(origin.y + coordinates.size.height).toInt())
                        feedbackLaidOut(current, bounds)
                    }
                }.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
                dismissAction = {
                    TextButton(onClick = { acknowledge(current) },
                        modifier = Modifier.testTag("$tag-dismiss"),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) {
                        Text(activity.getString(R.string.close))
                    }
                }) { Text(current.formatArgument?.let { activity.getString(current.message, it) }
                    ?: activity.getString(current.message)) }
        }
    }

    private fun observeViewportMovement() {
        val viewport = trackedViewport ?: return
        if (viewport.scrollX != viewportX || viewport.scrollY != viewportY) {
            viewportX = viewport.scrollX
            viewportY = viewport.scrollY
            viewportGeneration++
        }
    }

    fun captureClickViewport(binding: Any): ClickViewport? {
        var ancestor = view.parent
        while (ancestor != null && ancestor !is ScrollView && ancestor !is NestedScrollView) ancestor = ancestor.parent
        val viewport = ancestor as? View ?: return null
        if (trackedViewport !== viewport) {
            trackedViewport = viewport
            viewportX = viewport.scrollX
            viewportY = viewport.scrollY
            viewportGeneration++
        } else observeViewportMovement()
        return ClickViewport(viewport, viewport.scrollX, viewport.scrollY, viewportGeneration, binding)
    }

    private fun fullyVisible(bounds: Rect): Boolean {
        val visible = Rect()
        return view.getLocalVisibleRect(visible) && visible.contains(bounds)
    }

    /** Reveal once only while the viewport still matches the actual button click. */
    private fun feedbackLaidOut(current: Feedback, bounds: Rect) {
        if (feedback !== current || !view.isAttachedToWindow || !view.isShown ||
            activity.isFinishing || activity.isDestroyed || !canShow()) return
        feedbackBounds = Rect(bounds)
        val click = current.click
        if (!current.revealAttempted && !fullyVisible(bounds) && click != null) {
            current.revealAttempted = true
            // Parent ScrollView needs its new content height before it can reveal the
            // footer. Recheck the click lease after layout and before moving anything.
            postReveal(view, Runnable {
                observeViewportMovement()
                val viewport = click.view
                val latestBounds = feedbackBounds
                if (feedback === current && isBindingActive(click.binding) &&
                    view.isAttachedToWindow && view.isShown && !activity.isFinishing && !activity.isDestroyed &&
                    canShow() && viewport === trackedViewport && viewport.isAttachedToWindow && viewport.isShown &&
                    viewportGeneration == click.generation && viewport.scrollX == click.x &&
                    viewport.scrollY == click.y && latestBounds != null && !fullyVisible(latestBounds)) {
                    // Immediate scrolling cannot continue after a later user gesture.
                    view.requestRectangleOnScreen(Rect(latestBounds), true)
                    startFeedbackExpirationIfVisible(current, latestBounds)
                }
            })
        }
        startFeedbackExpirationIfVisible(current, bounds)
    }

    /** Off-screen or clipped results remain available until the user reveals them. */
    private fun startFeedbackExpirationIfVisible(current: Feedback, bounds: Rect) {
        if (feedback !== current || expirationOwner === current ||
            !view.isAttachedToWindow || !view.isShown || activity.isFinishing || activity.isDestroyed ||
            !canShow() || !fullyVisible(bounds)) return
        expirationOwner = current
        if (current.persistent) return
        val timeout = feedbackTimeoutMillis(activity).coerceAtLeast(4_000L)
        // Android reports Int.MAX_VALUE when the user needs an indefinite timeout.
        if (timeout >= Int.MAX_VALUE.toLong()) return
        lateinit var expiration: Runnable
        expiration = Runnable {
            if (pendingExpiration !== expiration) return@Runnable
            val latestBounds = feedbackBounds
            if (feedback === current && latestBounds != null && canShow() && view.isShown &&
                view.isAttachedToWindow && !activity.isFinishing && !activity.isDestroyed && fullyVisible(latestBounds)) {
                acknowledge(current)
            } else if (feedback === current) {
                pendingExpiration = null
                expirationOwner = null
            }
        }
        pendingExpiration = expiration
        feedbackScheduler.postDelayed(expiration, timeout)
    }

    private fun acknowledge(current: Feedback) {
        if (feedback !== current) return
        clearFeedback()
        current.acknowledged?.invoke()
    }

    fun clearFeedback() {
        pendingExpiration?.let(feedbackScheduler::remove)
        pendingExpiration = null
        expirationOwner = null
        feedbackBounds = null
        feedback = null
    }

    private fun removeScrollObserver() {
        scrollObserver?.takeIf { it.isAlive }?.let {
            it.removeOnScrollChangedListener(scrollListener)
            it.removeOnPreDrawListener(preDrawListener)
        }
        scrollObserver = null
    }

 }
