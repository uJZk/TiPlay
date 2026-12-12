package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation

/** Validates the selected network only. Neither the result nor its type retains input values. */
internal object BrowserConnectionValidation {
    sealed interface Issue {
        data class Hotspot(val reason: ManualHotspotValidation.Error) : Issue
        data object SecuredPasswordLength : Issue
    }

    fun validate(wireless: Boolean, ssid: String, password: String, security: ManualHotspotSecurity): Issue? {
        if (!wireless) return null
        val effectivePassword = if (security == ManualHotspotSecurity.OPEN) "" else password
        ManualHotspotValidation.error(ssid, effectivePassword)?.let { return Issue.Hotspot(it) }
        if (security != ManualHotspotSecurity.OPEN && effectivePassword.length !in 8..63) {
            return Issue.SecuredPasswordLength
        }
        return null
    }
}
