package com.shilapi.xcertplay

import android.content.Context
import android.os.Bundle
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BrowserConnectionSelectiveSaveTest {
    private lateinit var context: Context

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        for (name in listOf("xcertplay_airplay", "tiplay_carplay", "tiplay_browser_network", "diplay")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
    }

    @Test fun editingLocalDoesNotRewriteUnchangedOpenLanPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "localpass")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "retained-lan-password")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.OPEN)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(localSsid = "local-edited").save(context, baseline)
        assertEquals("local-edited", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("lan", AirPlayPersistence.loadExistingWifiSsid(context))
        assertEquals("retained-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(context))
        assertEquals(ManualHotspotSecurity.OPEN, BrowserExistingWifiSettings.loadSecurity(context))
    }

    @Test fun bundleRestorationMarksOnlyLifecycleMetadata() {
        val original = BrowserConnectionDraft.load(context)
        val state = Bundle()
        original.retain(state)
        val restored = BrowserConnectionDraft.load(context, state)
        assertEquals(original, restored)
        assertEquals(true, restored.restoredFromState)
        assertEquals(false, BrowserConnectionDraft.load(context).restoredFromState)
    }

    @Test fun editingLanDoesNotRewriteUnchangedOpenLocalPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "retained-local-password")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.OPEN)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "lan-pass1")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(externalSsid = "lan-edited").save(context, baseline)
        assertEquals("retained-local-password", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals(ManualHotspotSecurity.OPEN, AirPlayPersistence.loadManualHotspotSecurity(context))
        assertEquals("lan-edited", AirPlayPersistence.loadExistingWifiSsid(context))
    }

    @Test fun editingOpenLocalNameRetainsThatGroupsStoredPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "retained-local-password")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.OPEN)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(localSsid = "local-edited").save(context, baseline)
        assertEquals("local-edited", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("retained-local-password", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals(ManualHotspotSecurity.OPEN, AirPlayPersistence.loadManualHotspotSecurity(context))
    }

    @Test fun editingOpenLanNameRetainsThatGroupsStoredPassword() {
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "retained-lan-password")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.OPEN)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(externalSsid = "lan-edited").save(context, baseline)
        assertEquals("lan-edited", AirPlayPersistence.loadExistingWifiSsid(context))
        assertEquals("retained-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(context))
        assertEquals(ManualHotspotSecurity.OPEN, BrowserExistingWifiSettings.loadSecurity(context))
    }

    @Test fun switchingAGroupToOpenPreservesBothSavedPasswords() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "localpass")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "lan-pass1")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(localSecurity = ManualHotspotSecurity.OPEN).save(context, baseline)
        assertEquals("localpass", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals("lan-pass1", AirPlayPersistence.loadExistingWifiPassphrase(context))
        val localOpen = BrowserConnectionDraft.load(context)
        localOpen.copy(externalSecurity = ManualHotspotSecurity.OPEN).save(context, localOpen)
        assertEquals("localpass", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals("lan-pass1", AirPlayPersistence.loadExistingWifiPassphrase(context))
    }

    @Test fun editingLocalDoesNotOverwriteNewerLanValuesFromAnotherWriter() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "localpass")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "lan-pass1")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        AirPlayPersistence.saveExistingWifiCredentials(context, "other-lan", "other-pass1")
        baseline.copy(localSsid = "local-edited").save(context, baseline)
        assertEquals("other-lan", AirPlayPersistence.loadExistingWifiSsid(context))
        assertEquals("other-pass1", AirPlayPersistence.loadExistingWifiPassphrase(context))
    }

    @Test fun editingSecuredLocalNameDoesNotRewriteNewerLocalPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "first-password")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        AirPlayPersistence.saveManualHotspotPassphrase(context, "newer-password")
        baseline.copy(localSsid = "edited-local").save(context, baseline)
        assertEquals("edited-local", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("newer-password", AirPlayPersistence.loadManualHotspotPassphrase(context))
    }

    @Test fun editingSecuredLocalPasswordDoesNotRewriteNewerLocalName() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "first-password")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        AirPlayPersistence.saveManualHotspotSsid(context, "newer-local")
        baseline.copy(localPassword = "edited-password").save(context, baseline)
        assertEquals("newer-local", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("edited-password", AirPlayPersistence.loadManualHotspotPassphrase(context))
    }

    @Test fun editingSecuredLanNameDoesNotRewriteNewerLanPassword() {
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "first-password")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        AirPlayPersistence.saveExistingWifiPassphrase(context, "newer-password")
        baseline.copy(externalSsid = "edited-lan").save(context, baseline)
        assertEquals("edited-lan", AirPlayPersistence.loadExistingWifiSsid(context))
        assertEquals("newer-password", AirPlayPersistence.loadExistingWifiPassphrase(context))
    }

    @Test fun editingSecuredLanPasswordDoesNotRewriteNewerLanName() {
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "first-password")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        AirPlayPersistence.saveExistingWifiSsid(context, "newer-lan")
        baseline.copy(externalPassword = "edited-password").save(context, baseline)
        assertEquals("newer-lan", AirPlayPersistence.loadExistingWifiSsid(context))
        assertEquals("edited-password", AirPlayPersistence.loadExistingWifiPassphrase(context))
    }

    @Test fun changingBetweenSecuredModesKeepsPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "local-pass1")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "lan-pass1")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.WPA2)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(localSecurity = ManualHotspotSecurity.WPA3,
            externalSecurity = ManualHotspotSecurity.WPA3).save(context, baseline)
        assertEquals("local-pass1", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals("lan-pass1", AirPlayPersistence.loadExistingWifiPassphrase(context))
        assertEquals(ManualHotspotSecurity.WPA3, AirPlayPersistence.loadManualHotspotSecurity(context))
        assertEquals(ManualHotspotSecurity.WPA3, BrowserExistingWifiSettings.loadSecurity(context))
    }

    @Test fun switchingOpenNetworkToSecuredWritesUserChosenPassword() {
        AirPlayPersistence.saveManualHotspotSsid(context, "local")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "retained-local")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.OPEN)
        AirPlayPersistence.saveExistingWifiCredentials(context, "lan", "retained-lan")
        BrowserExistingWifiSettings.saveSecurity(context, ManualHotspotSecurity.OPEN)
        val baseline = BrowserConnectionDraft.load(context)
        baseline.copy(localSecurity = ManualHotspotSecurity.WPA2,
            externalSecurity = ManualHotspotSecurity.WPA2).save(context, baseline)
        assertEquals("retained-local", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals("retained-lan", AirPlayPersistence.loadExistingWifiPassphrase(context))
        assertEquals(ManualHotspotSecurity.WPA2, AirPlayPersistence.loadManualHotspotSecurity(context))
        assertEquals(ManualHotspotSecurity.WPA2, BrowserExistingWifiSettings.loadSecurity(context))
    }
}
