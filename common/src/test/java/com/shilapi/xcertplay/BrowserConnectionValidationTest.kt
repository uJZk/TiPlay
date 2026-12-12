package com.shilapi.xcertplay

import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserConnectionValidationTest {
    private fun draft(source: BrowserConnectionDraft.Source) = BrowserConnectionDraft(
        wireless = true,
        source = source,
        localSsid = "synthetic-local",
        localPassword = "synthetic-pass",
        localSecurity = ManualHotspotSecurity.WPA2,
        externalSsid = "synthetic-lan",
        externalPassword = "synthetic-pass",
        externalSecurity = ManualHotspotSecurity.WPA2,
    )

    private fun BrowserConnectionDraft.setSelected(ssid: String, password: String, security: ManualHotspotSecurity) {
        if (source == BrowserConnectionDraft.Source.LOCAL) {
            localSsid = ssid
            localPassword = password
            localSecurity = security
        } else {
            externalSsid = ssid
            externalPassword = password
            externalSecurity = security
        }
    }

    @Test fun securedNetworksDistinguishEmptyPasswordFromOtherLengthErrors() {
        for (source in BrowserConnectionDraft.Source.entries) {
            for (security in listOf(ManualHotspotSecurity.WPA2, ManualHotspotSecurity.WPA3_TRANSITION, ManualHotspotSecurity.WPA3)) {
                val input = draft(source)
                input.setSelected("synthetic", "", security)
                assertNull("empty secured password is not an upstream error", input.error())
                assertEquals(if (source == BrowserConnectionDraft.Source.LAN) R.string.settings_network_wifi_password_length
                    else R.string.wpa2_wpa3_password_must_be_8_63_characters, input.validationError())
                for (length in listOf(7, 64)) {
                    input.setSelected("synthetic", "x".repeat(length), security)
                    assertEquals(ManualHotspotValidation.Error.PASSWORD_LENGTH, input.error())
                    assertEquals(if (source == BrowserConnectionDraft.Source.LAN) R.string.settings_network_wifi_password_length
                        else R.string.hotspot_error_password_length, input.validationError())
                }
                for (length in listOf(8, 63)) {
                    input.setSelected("synthetic", "x".repeat(length), security)
                    assertNull(input.error())
                    assertNull(input.validationError())
                }
            }
        }
    }

    @Test fun openNetworksIgnoreRetainedPasswordAndInactiveSource() {
        for (source in BrowserConnectionDraft.Source.entries) {
            val input = draft(source)
            if (source == BrowserConnectionDraft.Source.LOCAL) {
                input.externalSsid = ""
                input.externalPassword = "bad"
            } else {
                input.localSsid = ""
                input.localPassword = "bad"
            }
            input.setSelected("synthetic", "stale\u0000password", ManualHotspotSecurity.OPEN)
            assertNull(input.validationError())
            // The raw draft retains the user's alternate value; validation does not rewrite it.
            assertEquals("stale\u0000password", if (source == BrowserConnectionDraft.Source.LOCAL) input.localPassword else input.externalPassword)
        }
    }

    @Test fun ssidUsesUtf8ByteLengthAndReportsNameErrorsBeforePasswordErrors() {
        for (source in BrowserConnectionDraft.Source.entries) {
            val input = draft(source)
            input.setSelected(" ", "bad", ManualHotspotSecurity.WPA2)
            assertEquals(if (source == BrowserConnectionDraft.Source.LAN) R.string.settings_network_wifi_name_required
                else R.string.settings_network_android_hotspot_name_required, input.validationError())
            input.setSelected("é".repeat(16), "x".repeat(8), ManualHotspotSecurity.WPA2)
            assertNull("32 UTF-8 bytes are allowed", input.validationError())
            input.setSelected("é".repeat(16) + "a", "bad", ManualHotspotSecurity.WPA2)
            val tooLong = if (source == BrowserConnectionDraft.Source.LAN) R.string.settings_network_wifi_name_too_long
                else R.string.hotspot_error_long_name
            assertEquals(tooLong, input.validationError())
            input.setSelected("a".repeat(32) + "\u0000", "bad", ManualHotspotSecurity.WPA2)
            assertEquals("length precedes NUL", tooLong, input.validationError())
            input.setSelected("synthetic\u0000name", "bad", ManualHotspotSecurity.WPA2)
            assertEquals("NUL precedes password length", R.string.hotspot_error_invalid_character, input.validationError())
            input.setSelected("synthetic", "bad\u0000", ManualHotspotSecurity.WPA2)
            assertEquals(R.string.hotspot_error_invalid_character, input.validationError())
        }
    }

    @Test fun passwordLengthRemainsKotlinStringLength() {
        val input = draft(BrowserConnectionDraft.Source.LAN)
        input.setSelected("synthetic", "🔐".repeat(4), ManualHotspotSecurity.WPA3)
        assertEquals(8, input.externalPassword.length)
        assertNull(input.validationError())
        input.externalPassword = "🔐".repeat(3)
        assertEquals(R.string.settings_network_wifi_password_length, input.validationError())
    }

    @Test fun wirelessFlagControlsValidationEvenWithAllTransportsSelected() {
        for (source in BrowserConnectionDraft.Source.entries) {
            val input = draft(source)
            input.setSelected("", "", ManualHotspotSecurity.WPA2)
            input.wireless = false
            input.allTransports = true
            assertNull(input.error())
            assertNull(input.validationError())
            input.wireless = true
            assertEquals(if (source == BrowserConnectionDraft.Source.LAN) R.string.settings_network_wifi_name_required
                else R.string.settings_network_android_hotspot_name_required, input.validationError())
        }
    }

    @Test fun validatingAnInactiveSourceUsesItsOwnNetworkWording() {
        val input = draft(BrowserConnectionDraft.Source.LOCAL).apply {
            wireless = false
            localSsid = ""
            externalSsid = ""
        }
        assertEquals(R.string.settings_network_android_hotspot_name_required,
            input.validationErrorFor(BrowserConnectionDraft.Source.LOCAL))
        assertEquals(R.string.settings_network_wifi_name_required,
            input.validationErrorFor(BrowserConnectionDraft.Source.LAN))
        assertEquals(BrowserConnectionDraft.Source.LOCAL, input.source)
        assertFalse(input.wireless)
    }

    @Test fun validationIssueDoesNotRetainNetworkNameOrPassword() {
        val network = "synthetic-sensitive-network"
        val password = "synthetic-sensitive\u0000password"
        val result = requireNotNull(BrowserConnectionValidation.validate(true, network, password, ManualHotspotSecurity.WPA2))
        assertFalse(result.toString().contains(network))
        assertFalse(result.toString().contains(password))
    }
}
