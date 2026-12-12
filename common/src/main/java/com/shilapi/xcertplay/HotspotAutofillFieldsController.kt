package com.shilapi.xcertplay

/** Host-owned field access; implementations may use Views or Compose state. Main thread only. */
internal interface HotspotEditableFields {
    fun ssid(): String
    fun password(): String
    fun setSsid(value: String)
    fun setPassword(value: String)
}

/** Merge each result independently so an asynchronous read does not overwrite concurrent edits. */
internal class HotspotAutofillFieldsController(private val fields: HotspotEditableFields) {
    // Do not use a data class: generated toString would expose credential values.
    class Snapshot(val ssid: String, val password: String)

    fun snapshot() = Snapshot(fields.ssid(), fields.password())

    fun applyIfUnchanged(before: Snapshot, result: LocalHotspotSettings.Credentials, replace: Boolean) {
        if (fields.ssid() == before.ssid && (replace || before.ssid.isBlank())) fields.setSsid(result.ssid)
        if (fields.password() == before.password && (replace || before.password.isBlank())) {
            result.password?.let(fields::setPassword)
        }
    }
}
