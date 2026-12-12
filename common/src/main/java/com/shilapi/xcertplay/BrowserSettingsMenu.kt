package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Switch
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import com.shilapi.xcertplay.host.R

/** Immediate browser/link settings are independent of the host menu's connection/video draft. */
internal object BrowserSettingsMenu {
    private fun colors(activity: Activity) = TextView(activity).currentTextColor.let {
        HotspotExtraAddressCard.Colors(muted = it, warning = it, ready = it)
    }

    private fun note(context: Context, text: String) = TextView(context).apply {
        this.text = text
    }

    private fun button(parent: LinearLayout, text: String, click: () -> Unit) = Button(parent.context).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { click() }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = TiPlayNativeUi(parent.context).dp(8)
        })
    }

    fun addHotspotAddress(parent: LinearLayout, activity: Activity, methodParent: LinearLayout? = null,
        onMethodChanged: (() -> Unit)? = null,
        showHints: () -> Boolean = { true }, browserConnected: () -> Boolean = { false },
        newHintReporter: (() -> ((String, String?) -> Unit))? = null,
        isCurrentPage: () -> Boolean = { true },
        onAuthorizationCleanup: ((() -> Unit) -> Unit) = {},
        onMethodControl: (A2uiHotspotMethodView) -> Unit = {}): () -> Unit {
        var currentCard: HotspotExtraAddressCard? = null
        onAuthorizationCleanup { currentCard?.disposeAuthorizationObservation() }
        val methodPicker = newHintReporter?.let {
            A2uiHotspotMethodView(activity, select = { method, result, current ->
                currentCard?.chooseFromPicker(method, result, current)
            }, canRestore = isCurrentPage)
        }
        // Keep the picker outside the rebuilt rows so a successful selection does not dismiss its own result.
        methodPicker?.let(onMethodControl)
        if (methodPicker != null) (methodParent ?: parent).addView(methodPicker.view, LinearLayout.LayoutParams(-1, -2))
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(rows, LinearLayout.LayoutParams(-1, -2))
        val methodRows = methodParent?.takeIf { methodPicker == null }?.let { target ->
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                target.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = TiPlayNativeUi(activity).dp(12) })
            }
        }
        val feedback = newHintReporter?.let { HotspotOperationFeedback() }
        var previousApplicability = showHints()
        fun render() {
            if (previousApplicability != showHints()) feedback?.cancel()
            previousApplicability = showHints()
            rows.removeAllViews()
            methodRows?.removeAllViews()
            val reporter = newHintReporter?.invoke()
            feedback?.onChanged = {
                val method = HotspotExtraAddressSettings.method(activity)
                if (feedback.owns(method) && !feedback.hasIndependentRuntimeFailure(method)) reporter?.invoke("method", null)
            }
            val card = HotspotExtraAddressCard(activity, indexing = false, colors = colors(activity),
                note = { note(activity, it) },
                settingRow = { target, text, click -> button(target, text, click); Unit },
                actionButton = ::button, rerender = onMethodChanged ?: ::render, showEndpoint = false,
                hintReporter = reporter, showOperationalHints = showHints, browserConnected = browserConnected,
                operationFeedback = feedback, methodPicker = methodPicker, isCurrentPage = isCurrentPage,
            )
            currentCard = card
            card.build(rows)
            methodPicker?.refresh()
            // The inherited native chooser remains on the upstream path.
            val chooser = if (methodPicker == null) (0 until rows.childCount).map(rows::getChildAt).firstOrNull { it is Button } else null
            if (chooser != null) {
                rows.removeView(chooser)
                if (methodRows == null) rows.addView(chooser, 0) else methodRows.addView(chooser)
            }
            BrowserNativeSettingsUi(activity).normalizeSpacing(rows, recursive = true)
            methodRows?.let { BrowserNativeSettingsUi(activity).normalizeSpacing(it, recursive = true) }
        }
        render()
        return ::render
    }

    fun addBrowserLink(parent: LinearLayout, activity: Activity,
        newHintReporter: (() -> ((String, String?) -> Unit))? = null,
        pairingProcessorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        },
        onPairingControl: (A2uiBrowserPairingView) -> Unit = {},
        onEndpointControl: (A2uiHotspotEndpointEditor) -> Unit = {},
        localNetworkControl: BrowserLocalNetworkPermission? = null,
        requestLocalNetwork: () -> Unit): () -> Unit {
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(rows, LinearLayout.LayoutParams(-1, -2))
        // This row owns the system result and must survive rebuilds of the address card.
        if (localNetworkControl?.shouldShow() == true) {
            parent.addView(localNetworkControl.view, LinearLayout.LayoutParams(-1, -2))
        }
        lateinit var refreshCard: () -> Unit
        val pairing = newHintReporter?.let { A2uiBrowserPairingView(activity, { refreshCard() }, pairingProcessorFactory) }
        // The stable parent outlives rows rebuilt after an endpoint edit.
        val endpoint = newHintReporter?.let { A2uiHotspotEndpointEditor(activity, parent) { refreshCard() } }
        endpoint?.let(onEndpointControl)
        pairing?.let {
            onPairingControl(it)
            parent.addView(it.dialogHost, LinearLayout.LayoutParams(-1, -2))
        }
        fun render() {
            rows.removeAllViews()
            val heading = if (newHintReporter != null) {
                A2uiAboutTextView(activity, "browser-link-heading",
                    listOf(AboutTextLine(activity.getString(R.string.settings_tesla_browser), "h3")))
                    .view.also(BrowserNativeSettingsUi(activity)::section)
            } else {
                note(activity, activity.getString(R.string.settings_tesla_browser)).apply {
                    setTextAppearance(android.R.style.TextAppearance_Material_Large)
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                }
            }
            rows.addView(heading, LinearLayout.LayoutParams(-1, -2))
            TeslaBrowserLinkCard(activity, indexing = false, colors = colors(activity),
                note = { note(activity, it) },
                settingRow = { target, text, click -> button(target, text, click); Unit },
                actionRow = { target, text, click -> button(target, text, click); Unit },
                requestLocalNetwork = requestLocalNetwork, rerender = ::render, compactEndpoint = true,
                hintReporter = newHintReporter?.invoke(), pairingControl = pairing, endpointControl = endpoint,
                localNetworkControl = localNetworkControl,
            ).build(rows)
            BrowserNativeSettingsUi(activity).normalizeSpacing(rows, recursive = true)
        }
        refreshCard = ::render
        render()
        return ::render
    }

    fun addAutoStartOnBoot(parent: LinearLayout) {
        parent.addView(Switch(parent.context).apply {
            setText(R.string.auto_start_on_boot)
            isChecked = AirPlayPersistence.loadAutoStartOnBoot(parent.context)
            minHeight = TiPlayNativeUi(parent.context).dp(48)
            setOnCheckedChangeListener { _, checked -> AirPlayPersistence.saveAutoStartOnBoot(parent.context, checked) }
        }, LinearLayout.LayoutParams(-1, -2))
        parent.addView(note(parent.context, parent.context.getString(R.string.settings_browser_boot_hint)))
    }
}
