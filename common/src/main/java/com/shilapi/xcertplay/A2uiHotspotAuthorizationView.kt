package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/** The page retains the result; the shared A2UI button renders it without moving the viewport. */
internal class A2uiHotspotAuthorizationView(
    private val activity: Activity,
    method: HotspotAddressMethod,
    label: Int,
    private val canInvoke: () -> Boolean,
    private val onAction: () -> Unit,
    processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    private val onDismiss: (Int, Any?) -> Unit = { _, _ -> },
) {
    private lateinit var button: A2uiLocalActionButtonView
    private var message: Int? = null
    private var lease: Any? = null
    private var revision = 0L
    private var shown = false
    private var stopMethodObserver: (() -> Unit)? = null
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) tryShow()
    }

    val view: FrameLayout = object : FrameLayout(activity) {
        init { tag = "hotspot_authorization_host" }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (!::button.isInitialized) return
            if (visibility != View.VISIBLE) retire() else tryShow()
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!::button.isInitialized) return
            if (!isVisible) retire() else tryShow()
        }
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!::button.isInitialized) return
            if (!hasWindowFocus) retire() else tryShow()
        }
    }

    init {
        val action = when (method) {
            HotspotAddressMethod.SHIZUKU -> LocalSettingsAction.HOTSPOT_SHIZUKU
            HotspotAddressMethod.VPN -> LocalSettingsAction.HOTSPOT_VPN
            else -> error("Unsupported authorization method")
        }
        button = A2uiLocalActionButtonView(activity, action,
            onAction = { if (ready()) onAction() }, processorFactory = processorFactory,
            buttonTag = "hotspot-authorization-action", feedbackTag = "hotspot-authorization-feedback",
            onBindingReady = { shown = false; tryShow() }, beforeLocalDispatch = ::ready)
        button.setLabel(activity.getString(label))
        view.addView(button.view, FrameLayout.LayoutParams(-1, -2))
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycle?.addObserver(observer)
                stopMethodObserver?.invoke()
                stopMethodObserver = HotspotExtraAddressSettings.observeMethod(activity.applicationContext) { retire() }
            }
            override fun onViewDetachedFromWindow(v: View) {
                lifecycle?.removeObserver(observer)
                stopMethodObserver?.invoke()
                stopMethodObserver = null
                retire()
            }
        })
    }

    private fun ready() = view.isAttachedToWindow && view.isShown && !activity.isFinishing &&
        !activity.isDestroyed && activity.hasWindowFocus() && canInvoke()

    fun showFeedback(value: Int?, owner: Any? = null) {
        if (message != value || lease !== owner) {
            message = value
            lease = owner
            revision++
            shown = false
            button.clearFeedback()
        }
        tryShow()
    }

    fun setEnabled(value: Boolean) = button.setEnabled(value)

    private fun tryShow() {
        val current = message ?: return
        if (shown || !ready()) return
        val owner = revision
        val presentedLease = lease
        shown = button.showPersistentFeedbackWithoutReveal(current) {
            if (revision == owner && lease === presentedLease && ready()) {
                message = null
                lease = null
                revision++
                shown = false
                onDismiss(current, presentedLease)
            }
        }
    }

    private fun retire() {
        shown = false
        button.visibilityLost()
    }
}
