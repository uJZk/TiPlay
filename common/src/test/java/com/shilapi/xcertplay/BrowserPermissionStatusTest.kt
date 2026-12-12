package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.PowerManager
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.location.BrowserLocationSettings
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BrowserPermissionStatusTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", false).commit()
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
        BrowserCarPlayAudioSettings.saveDisabled(context, false)
        BrowserLocationSettings.setDisabled(context, false)
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, false)
        ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
    }
    @Test fun missingChecklistIncludesAllApplicableRuntimeAndSpecialAccess() {
        assertEquals(setOf(R.string.nearby_devices, R.string.settings_permission_microphone,
            R.string.settings_permission_location, R.string.settings_permission_notifications,
            R.string.settings_ignore_battery_optimization, R.string.onboarding_usb_vpn),
            BrowserPermissionStatus.missingLabels(context).toSet())
    }
    @Test fun grantsAndRevocationAreReadLiveWithoutStoredCompletionFlags() {
        BrowserPermissionStatus.runtimeGroups(context).forEach { shadowOf(context).grantPermissions(*it.permissions.toTypedArray()) }
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        ShadowVpnService.setPrepareResult(null)
        assertTrue(BrowserPermissionStatus.missingLabels(context).isEmpty())
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(listOf(R.string.settings_permission_notifications), BrowserPermissionStatus.missingLabels(context))
    }
    @Test fun featureRequirementsFollowAudioLocationAndTransportChoices() {
        BrowserCarPlayAudioSettings.saveDisabled(context, true)
        BrowserLocationSettings.setDisabled(context, true)
        var missing = BrowserPermissionStatus.missingLabels(context)
        assertFalse(R.string.settings_permission_microphone in missing)
        assertFalse(R.string.settings_permission_location in missing)
        assertTrue(R.string.onboarding_usb_vpn in missing)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        missing = BrowserPermissionStatus.missingLabels(context)
        assertFalse(R.string.onboarding_usb_vpn in missing)
    }

    @Test fun disabledCarPlayDoesNotRequireMicrophoneButKeepsSharedPermissions() {
        BrowserCarPlaySettings.setDisabled(context, true)
        var missing = BrowserPermissionStatus.missingLabels(context)
        assertFalse(R.string.settings_permission_microphone in missing)
        assertTrue(R.string.nearby_devices in missing)
        assertFalse(R.string.settings_permission_location in missing)
        BrowserCarPlaySettings.setDisabled(context, false)
        missing = BrowserPermissionStatus.missingLabels(context)
        assertTrue(R.string.settings_permission_microphone in missing)
        assertTrue(R.string.settings_permission_location in missing)
    }

    @Test @Config(sdk = [29, 32, 33])
    fun locationRequirementFollowsCarPlayLocationAndTransportChoices() {
        for (carPlayDisabled in listOf(false, true)) {
            BrowserCarPlaySettings.setDisabled(context, carPlayDisabled)
            for (locationDisabled in listOf(false, true)) {
                BrowserLocationSettings.setDisabled(context, locationDisabled)
                for (mode in BrowserCarPlaySettings.Mode.entries) {
                    BrowserCarPlaySettings.saveMode(context, mode)
                    val expected = !carPlayDisabled && (!locationDisabled ||
                        (android.os.Build.VERSION.SDK_INT <= 32 && mode != BrowserCarPlaySettings.Mode.USB))
                    assertEquals(expected, BrowserPermissionStatus.needsLocation(context))
                    assertEquals(expected, R.string.settings_permission_location in BrowserPermissionStatus.missingLabels(context))
                }
            }
        }
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserLocationSettings.setDisabled(context, false)
        assertTrue(BrowserPermissionStatus.needsLocation(context))
    }

    @Test fun usbVpnRequirementFollowsCarPlayAndTransportIncludingWhenReenabled() {
        for (disabled in listOf(false, true)) {
            BrowserCarPlaySettings.setDisabled(context, disabled)
            for (mode in BrowserCarPlaySettings.Mode.entries) {
                BrowserCarPlaySettings.saveMode(context, mode)
                val expected = !disabled && mode != BrowserCarPlaySettings.Mode.WIRELESS
                assertEquals(expected, BrowserPermissionStatus.needsUsbCarPlayVpn(context))
                assertEquals(expected, R.string.onboarding_usb_vpn in BrowserPermissionStatus.missingLabels(context))
            }
        }
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
        assertTrue(R.string.onboarding_usb_vpn in BrowserPermissionStatus.missingLabels(context))
        ShadowVpnService.setPrepareResult(null)
        assertFalse(R.string.onboarding_usb_vpn in BrowserPermissionStatus.missingLabels(context))
    }

    @Test fun nearbyPermissionsFollowBothReceiversAndRefreshTheirLiveContents() {
        BrowserCarPlaySettings.setDisabled(context, true)
        context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", true).commit()
        val nearby = BrowserPermissionStatus.runtimeGroups(context).single { it.label == R.string.nearby_devices }
        assertFalse(nearby.enabled())
        assertFalse(R.string.nearby_devices in BrowserPermissionStatus.missingLabels(context))
        for ((carPlay, airPlay) in listOf(false to true, true to false, true to true)) {
            BrowserCarPlaySettings.setDisabled(context, !carPlay)
            context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", !airPlay).commit()
            assertTrue(nearby.enabled())
            assertTrue(R.string.nearby_devices in BrowserPermissionStatus.missingLabels(context))
            assertTrue(Manifest.permission.BLUETOOTH_CONNECT in nearby.permissions)
            assertFalse(Manifest.permission.NEARBY_WIFI_DEVICES in nearby.permissions)
            assertEquals(airPlay, Manifest.permission.BLUETOOTH_ADVERTISE in nearby.permissions)
        }
        BrowserCarPlaySettings.setDisabled(context, true)
        context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", true).commit()
        assertFalse(nearby.enabled())
    }

    @Test fun nearbyWifiTracksWirelessApiUseAcrossReceiverModesAndSources() {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val nearby = BrowserPermissionStatus.runtimeGroups(context).single { it.label == R.string.nearby_devices }
        for (carPlay in listOf(false, true)) for (airPlay in listOf(false, true)) {
            BrowserCarPlaySettings.setDisabled(context, !carPlay)
            context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", !airPlay).commit()
            for (mode in BrowserCarPlaySettings.Mode.entries) for (source in listOf(
                WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI, WirelessHotspotMode.WIFI_P2P)) {
                BrowserCarPlaySettings.saveMode(context, mode)
                AirPlayPersistence.saveWirelessHotspotMode(context, source)
                val expected = carPlay && mode != BrowserCarPlaySettings.Mode.USB && source == WirelessHotspotMode.WIFI_P2P
                assertEquals(expected, Manifest.permission.NEARBY_WIFI_DEVICES in nearby.permissions)
                assertEquals(expected, R.string.nearby_devices in BrowserPermissionStatus.missingLabels(context))
                assertEquals(carPlay || airPlay, nearby.enabled())
            }
        }
    }

    @Test @Config(sdk = [31, 32])
    fun nearbyWifiIsNeverRequestedOnPre33Systems() {
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.ALL)
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        val nearby = BrowserPermissionStatus.runtimeGroups(context).single { it.label == R.string.nearby_devices }
        assertTrue(nearby.enabled())
        assertFalse(Manifest.permission.NEARBY_WIFI_DEVICES in nearby.permissions)
    }

    @Test fun phoneSourceAndPersistedModeUseTheActualManagerMapping() {
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(context).source)
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.loadWirelessHotspotMode(context))
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.EXISTING_WIFI)
        assertEquals(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.load(context).source)
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, AirPlayPersistence.loadWirelessHotspotMode(context))
        // A retained Wi-Fi Direct configuration still uses that manager until edited.
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(context).source)
        assertEquals(WirelessHotspotMode.WIFI_P2P, AirPlayPersistence.loadWirelessHotspotMode(context))
        // The persistence API normalizes LOCAL_ONLY_HOTSPOT rather than selecting that manager.
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT)
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.loadWirelessHotspotMode(context))
    }

    @Test fun permissionsPageTracksCurrentSavedWirelessSource() {
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", true).commit()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_TiPlayNative) }
            val page = BrowserPermissionsPage(activity, LinearLayout(activity)) { }
            assertFalse(Manifest.permission.NEARBY_WIFI_DEVICES in page.missingRuntimePermissions())
            AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.EXISTING_WIFI)
            page.refresh()
            assertFalse(Manifest.permission.NEARBY_WIFI_DEVICES in page.missingRuntimePermissions())
            AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
            page.refresh()
            assertTrue(Manifest.permission.NEARBY_WIFI_DEVICES in page.missingRuntimePermissions())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun airPlayBeaconGrantIsRequestedOnlyWhenAirPlayIsEnabled() {
        assertTrue(Manifest.permission.BLUETOOTH_ADVERTISE in BrowserPermissionStatus.runtimeGroups(context).flatMap { it.permissions })
        context.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", true).commit()
        assertFalse(Manifest.permission.BLUETOOTH_ADVERTISE in BrowserPermissionStatus.runtimeGroups(context).flatMap { it.permissions })
    }
}
