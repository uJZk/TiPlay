package com.shilapi.xcertplay

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout

/** Adapter for existing native fields; Compose can supply HotspotEditableFields directly. */
internal object LocalHotspotNativeAutofill {
    fun attach(parent: LinearLayout, ssid: EditText, password: EditText, controlsParent: LinearLayout = parent,
        showHint: Boolean = true, reader: HotspotCredentialsReader = ::readSystemHotspot): LinearLayout =
        LocalHotspotAutofill.attach(parent, object : HotspotEditableFields {
            override fun ssid() = ssid.text.toString()
            override fun password() = password.text.toString()
            override fun setSsid(value: String) { ssid.setText(value) }
            override fun setPassword(value: String) { password.setText(value) }
        }, controlsParent, showHint, textColor = ssid.currentTextColor, reader = reader)

    fun attach(parent: LinearLayout, controlsParent: LinearLayout = parent): LinearLayout? {
        fun inputs(view: View): List<EditText> = when (view) {
            is EditText -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { inputs(view.getChildAt(it)) }
            else -> emptyList()
        }
        val fields = inputs(parent)
        return if (fields.size >= 2) attach(parent, fields.first(), fields.last(), controlsParent) else null
    }
}
