package com.shilapi.xcertplay

import android.content.Context
import android.os.Bundle
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** Product network choices map onto upstream transports; invalid edits stay local until valid. */
internal data class BrowserConnectionDraft(
    var wireless: Boolean,
    var source: Source,
    var localSsid: String,
    var localPassword: String,
    var localSecurity: ManualHotspotSecurity,
    var externalSsid: String,
    var externalPassword: String,
    var externalSecurity: ManualHotspotSecurity = if (externalPassword.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2,
    var phoneAddress: String? = null,
    var phoneName: String = "iPhone",
    var allTransports: Boolean = false,
) {
    override fun toString() = "Browser connection draft (redacted)"

    // This flag is lifecycle metadata, not a preference or part of data-class equality.
    internal var restoredFromState: Boolean = false

    enum class Source { LOCAL, LAN }
    var externalSecured: Boolean
        get() = externalSecurity != ManualHotspotSecurity.OPEN
        set(value) { externalSecurity = if (value) ManualHotspotSecurity.WPA2 else ManualHotspotSecurity.OPEN }
    val mode get() = if (source == Source.LOCAL) WirelessHotspotMode.MANUAL else WirelessHotspotMode.EXISTING_WIFI
    private val localConnectionPassword get() = if (localSecurity == ManualHotspotSecurity.OPEN) "" else localPassword
    private val externalConnectionPassword get() = if (externalSecured) externalPassword else ""
    private fun validationIssue(): BrowserConnectionValidation.Issue? =
        BrowserConnectionValidation.validate(
            wireless = wireless,
            ssid = if (source == Source.LOCAL) localSsid else externalSsid,
            password = if (source == Source.LOCAL) localPassword else externalPassword,
            security = if (source == Source.LOCAL) localSecurity else externalSecurity,
        )

    fun error(): ManualHotspotValidation.Error? =
        (validationIssue() as? BrowserConnectionValidation.Issue.Hotspot)?.reason

    fun validationError(): Int? = when (val issue = validationIssue()) {
        is BrowserConnectionValidation.Issue.Hotspot -> when (issue.reason) {
            ManualHotspotValidation.Error.EMPTY_NAME -> if (source == Source.LOCAL)
                com.shilapi.xcertplay.host.R.string.settings_network_android_hotspot_name_required
            else com.shilapi.xcertplay.host.R.string.settings_network_wifi_name_required
            ManualHotspotValidation.Error.LONG_NAME -> if (source == Source.LAN)
                com.shilapi.xcertplay.host.R.string.settings_network_wifi_name_too_long
            else issue.reason.messageResource()
            ManualHotspotValidation.Error.PASSWORD_LENGTH -> if (source == Source.LAN)
                com.shilapi.xcertplay.host.R.string.settings_network_wifi_password_length
            else issue.reason.messageResource()
            ManualHotspotValidation.Error.INVALID_CHARACTER -> issue.reason.messageResource()
        }
        BrowserConnectionValidation.Issue.SecuredPasswordLength ->
            if (source == Source.LAN) com.shilapi.xcertplay.host.R.string.settings_network_wifi_password_length
            else com.shilapi.xcertplay.host.R.string.wpa2_wpa3_password_must_be_8_63_characters
        null -> null
    }
    /** Validate an edited network independently of the currently selected transport. */
    fun validationErrorFor(source: Source): Int? = copy(wireless = true, source = source).validationError()

    fun hasNetworkChange(baseline: BrowserConnectionDraft, source: Source): Boolean = when (source) {
        Source.LOCAL -> localSsid != baseline.localSsid || localPassword != baseline.localPassword ||
            localSecurity != baseline.localSecurity
        Source.LAN -> externalSsid != baseline.externalSsid || externalPassword != baseline.externalPassword ||
            externalSecurity != baseline.externalSecurity
    }

    /** Advance only the network group actually saved, including OPEN password normalization. */
    fun updatePersistedNetworkFrom(saved: BrowserConnectionDraft, source: Source) {
        when (source) {
            Source.LOCAL -> {
                localSsid = saved.localSsid
                if (saved.localSecurity != ManualHotspotSecurity.OPEN) localPassword = saved.localConnectionPassword
                localSecurity = saved.localSecurity
            }
            Source.LAN -> {
                externalSsid = saved.externalSsid
                if (saved.externalSecurity != ManualHotspotSecurity.OPEN) externalPassword = saved.externalConnectionPassword
                externalSecurity = saved.externalSecurity
            }
        }
    }

    /** A baseline avoids rewriting untouched stored credentials, including retained OPEN passwords. */
    fun save(context: Context, baseline: BrowserConnectionDraft? = null) {
        if (baseline == null || phoneAddress != baseline.phoneAddress || phoneName != baseline.phoneName) {
            phoneAddress?.let { DiPlayPreferences.savePhone(context, it, phoneName) }
        }
        val localNameChanged = baseline == null || localSsid != baseline.localSsid
        val localSecurityChanged = baseline == null || localSecurity != baseline.localSecurity
        val localPasswordChanged = localSecurity != ManualHotspotSecurity.OPEN &&
            (baseline == null || baseline.localSecurity == ManualHotspotSecurity.OPEN ||
                localPassword != baseline.localPassword)
        if (localNameChanged) {
            AirPlayPersistence.saveManualHotspotSsid(context, localSsid)
        }
        if (localPasswordChanged) AirPlayPersistence.saveManualHotspotPassphrase(context, localConnectionPassword)
        if (localSecurityChanged) AirPlayPersistence.saveManualHotspotSecurity(context, localSecurity)
        val lanNameChanged = baseline == null || externalSsid != baseline.externalSsid
        val lanSecurityChanged = baseline == null || externalSecurity != baseline.externalSecurity
        val lanPasswordChanged = externalSecurity != ManualHotspotSecurity.OPEN &&
            (baseline == null || baseline.externalSecurity == ManualHotspotSecurity.OPEN ||
                externalPassword != baseline.externalPassword)
        when {
            lanNameChanged && lanPasswordChanged ->
                AirPlayPersistence.saveExistingWifiCredentials(context, externalSsid, externalConnectionPassword)
            lanNameChanged -> AirPlayPersistence.saveExistingWifiSsid(context, externalSsid)
            lanPasswordChanged -> AirPlayPersistence.saveExistingWifiPassphrase(context, externalConnectionPassword)
        }
        if (lanSecurityChanged) BrowserExistingWifiSettings.saveSecurity(context, externalSecurity)
        if (baseline == null || source != baseline.source) {
            AirPlayPersistence.saveWirelessHotspotMode(context, mode)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("source", source.name).apply()
        }
        // Publish transport only after its edited credentials and source. These separate
        // preferences are not a cross-process transaction.
        if (baseline == null || allTransports != baseline.allTransports || wireless != baseline.wireless) {
            BrowserCarPlaySettings.saveMode(context, if (allTransports) BrowserCarPlaySettings.Mode.ALL
                else if (wireless) BrowserCarPlaySettings.Mode.WIRELESS else BrowserCarPlaySettings.Mode.USB)
        }
    }
    fun retain(state: Bundle) {
        state.putBundle("browser_main_draft", Bundle().apply {
            putBoolean("allTransports", allTransports); putBoolean("wireless", wireless); putString("source", source.name)
            putString("localSsid", localSsid); putString("localPassword", localPassword)
            putString("security", localSecurity.name); putString("externalSsid", externalSsid)
            putString("externalPassword", externalPassword); putString("externalSecurity", externalSecurity.name); putString("phoneAddress", phoneAddress); putString("phoneName", phoneName)
        })
    }
    companion object {
        private const val PREFS = "tiplay_browser_network"
        fun load(context: Context, state: Bundle? = null): BrowserConnectionDraft {
            val savedMode = AirPlayPersistence.loadWirelessHotspotMode(context)
            val source = if (savedMode != WirelessHotspotMode.EXISTING_WIFI) Source.LOCAL else
                runCatching { Source.valueOf(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("source", Source.LAN.name)!!) }.getOrDefault(Source.LAN).let {
                    if (it == Source.LOCAL) Source.LAN else it
                }
            val draft = BrowserConnectionDraft(AirPlayPersistence.loadWirelessEnabled(context), source,
                AirPlayPersistence.loadManualHotspotSsid(context), AirPlayPersistence.loadManualHotspotPassphrase(context),
                AirPlayPersistence.loadManualHotspotSecurity(context), AirPlayPersistence.loadExistingWifiSsid(context),
                AirPlayPersistence.loadExistingWifiPassphrase(context), BrowserExistingWifiSettings.loadSecurity(context))
            draft.allTransports = BrowserCarPlaySettings.mode(context) == BrowserCarPlaySettings.Mode.ALL
            if (draft.allTransports) draft.wireless = true
            draft.phoneAddress = DiPlayPreferences.phoneAddress(context)
            draft.phoneName = DiPlayPreferences.phoneName(context)
            state?.getBundle("browser_main_draft")?.let {
                draft.restoredFromState = true
                draft.allTransports = it.getBoolean("allTransports", draft.allTransports)
                draft.wireless = it.getBoolean("wireless", draft.wireless)
                // Older drafts used EXTERNAL_AP for the same existing-Wi-Fi transport.
                draft.source = if (it.getString("source") == "EXTERNAL_AP") Source.LAN else
                    runCatching { Source.valueOf(it.getString("source")!!) }.getOrDefault(draft.source)
                draft.localSsid = it.getString("localSsid", draft.localSsid)
                draft.localPassword = it.getString("localPassword", draft.localPassword)
                draft.localSecurity = runCatching { ManualHotspotSecurity.valueOf(it.getString("security")!!) }.getOrDefault(draft.localSecurity)
                draft.externalSsid = it.getString("externalSsid", draft.externalSsid)
                draft.externalPassword = it.getString("externalPassword", draft.externalPassword)
                draft.externalSecurity = ManualHotspotSecurity.entries.firstOrNull { security -> security.name == it.getString("externalSecurity") }
                    ?: if (it.getBoolean("externalSecured", draft.externalPassword.isNotEmpty())) ManualHotspotSecurity.WPA2 else ManualHotspotSecurity.OPEN
                draft.phoneAddress = it.getString("phoneAddress", draft.phoneAddress)
                draft.phoneName = it.getString("phoneName", draft.phoneName)
            }
            return draft
        }
    }
}
