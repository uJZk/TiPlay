package com.shilapi.xcertplay

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.host.R

/** Reader work must not retain an Activity or View. The Boolean selects an explicit request. */
internal typealias HotspotCredentialsReader = (Context, Boolean) -> LocalHotspotSettings.Credentials?

internal fun readSystemHotspot(context: Context, explicit: Boolean): LocalHotspotSettings.Credentials? =
    if (explicit) LocalHotspotSettings.readExplicit(context) else LocalHotspotSettings.read(context)

/** Optional import alongside the original editable fields. Results never overwrite concurrent typing. */
internal object LocalHotspotAutofill {
    private val probes = LatestSettingsProbe<LocalHotspotSettings.Credentials?>("tiplay-hotspot-read")
    internal fun awaitProbesForTest(): Boolean = probes.awaitIdle()

    // Main-thread ownership mirrors LatestSettingsProbe; replacing a request retires its UI owner.
    private var activeToken: LatestSettingsProbe.Token? = null
    private var superseded: (() -> Unit)? = null
    private var requestGeneration = 0L

    /** Callbacks are delivered on the main thread; cancellation releases the callback immediately. */
    internal fun requestRead(context: Context, replace: Boolean,
        onSuperseded: () -> Unit = {},
        reader: HotspotCredentialsReader = ::readSystemHotspot,
        deliver: (LocalHotspotSettings.Credentials?) -> Unit): LatestSettingsProbe.Token {
        val previous = superseded
        val generation = ++requestGeneration
        val app = context.applicationContext
        val token = probes.request(
            work = { runCatching { reader(app, replace) }.getOrNull() },
            deliver = { result ->
                if (generation == requestGeneration) {
                    activeToken = null
                    superseded = null
                    deliver(result)
                }
            },
        )
        activeToken = token
        superseded = onSuperseded
        // Install this request first: a callback that starts another request must
        // supersede this one, rather than being silently replaced by it afterward.
        previous?.invoke()
        return token
    }

    internal fun cancelRead(token: LatestSettingsProbe.Token?) {
        if (token != null && activeToken === token) {
            activeToken = null
            superseded = null
            requestGeneration++
        }
        probes.cancel(token)
    }

    fun attach(parent: LinearLayout, fields: HotspotEditableFields, controlsParent: LinearLayout = parent,
        showHint: Boolean = true, textColor: Int? = null, reader: HotspotCredentialsReader = ::readSystemHotspot): LinearLayout {
        val fieldController = HotspotAutofillFieldsController(fields)
        val status = TextView(parent.context).apply {
            setText(R.string.settings_hotspot_read_hint)
            textColor?.let(::setTextColor)
            visibility = if (showHint) View.VISIBLE else View.GONE
        }
        val button = Button(parent.context).apply { setText(R.string.settings_hotspot_read); isAllCaps = false }
        val controls = LinearLayout(parent.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(button)
            addView(status)
        }
        controlsParent.addView(controls, if (controlsParent === parent) 0 else minOf(1, controlsParent.childCount))
        val app = parent.context.applicationContext
        var token: LatestSettingsProbe.Token? = null
        fun read(replace: Boolean) {
            if (!parent.isShown || !parent.isAttachedToWindow) return
            if (!replace && HotspotExtraAddressSettings.method(app) == HotspotAddressMethod.ROOT) return
            button.isEnabled = false
            status.setText(R.string.settings_hotspot_reading)
            status.visibility = if (showHint || replace) View.VISIBLE else View.GONE
            val before = fieldController.snapshot()
            token = requestRead(app, replace, reader = reader, onSuperseded = {
                button.isEnabled = true
                status.setText(R.string.settings_hotspot_read_hint)
                status.visibility = if (showHint) View.VISIBLE else View.GONE
            }, deliver = { result ->
                    button.isEnabled = true
                    if (parent.isShown && parent.isAttachedToWindow) {
                        status.setText(when {
                            result == null -> R.string.settings_hotspot_read_unavailable
                            result.password == null -> R.string.settings_hotspot_read_partial
                            else -> R.string.settings_hotspot_read_success
                        })
                        status.visibility = if (showHint || replace || result == null) View.VISIBLE else View.GONE
                        if (result != null) fieldController.applyIfUnchanged(before, result, replace)
                    }
                })
        }
        button.setOnClickListener { read(true) }
        parent.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { view.post { read(false) } }
            override fun onViewDetachedFromWindow(view: View) {
                cancelRead(token)
                token = null
                button.isEnabled = true
            }
        })
        if (parent.isAttachedToWindow) parent.post { read(false) }
        return controls
    }

}
