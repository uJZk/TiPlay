package com.shilapi.xcertplay

import android.Manifest
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Test

class WirelessPermissionsTest {
    @Test fun hotspotModesReturnWirelessPermissionsWithoutDuplicatingLocalNetwork() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            ),
            WirelessPermissions.required(WirelessHotspotMode.MANUAL, 37),
        )
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            WirelessPermissions.required(WirelessHotspotMode.MANUAL, 29),
        )
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            WirelessPermissions.required(WirelessHotspotMode.MANUAL, 31),
        )
    }

    @Test fun existingWifiReturnsWirelessPermissionsWithoutDuplicatingLocalNetwork() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
            ),
            WirelessPermissions.required(WirelessHotspotMode.EXISTING_WIFI, 37),
        )
        assertEquals(emptyList<String>(), WirelessPermissions.required(WirelessHotspotMode.EXISTING_WIFI, 29))
    }

    @Test fun localNetworkIsComposedOnceOnlyWhenThePlatformActuallyEnforcesIt() {
        for (mode in listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI)) for (phoneBrowser in listOf(false, true)) {
            fun required(sdk: Int, target: Int, defined: Boolean): List<String> =
                LocalNetworkPermission.requiredForConnection(sdk, target) { defined } + WirelessPermissions.required(mode, sdk, phoneBrowser)
            assertEquals(1, required(37, 37, true).count { it == Manifest.permission.ACCESS_LOCAL_NETWORK })
            assertEquals(0, required(37, 37, false).count { it == Manifest.permission.ACCESS_LOCAL_NETWORK })
            assertEquals(0, required(37, 36, true).count { it == Manifest.permission.ACCESS_LOCAL_NETWORK })
            assertEquals(0, required(36, 37, true).count { it == Manifest.permission.ACCESS_LOCAL_NETWORK })
            assertEquals(0, required(29, 37, true).count { it == Manifest.permission.ACCESS_LOCAL_NETWORK })
        }
    }

    @Test fun phoneManualAndExistingWifiDoNotRequestNearbyWifiOnAndroid13Plus() {
        for (sdk in listOf(33, 37)) for (mode in listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI)) {
            val permissions = WirelessPermissions.required(mode, sdk, phoneBrowser = true)
            assertEquals(false, Manifest.permission.NEARBY_WIFI_DEVICES in permissions)
            assertEquals(true, Manifest.permission.BLUETOOTH_CONNECT in permissions)
            // Local network is composed by LocalNetworkPermission only where it applies.
            assertEquals(false, Manifest.permission.ACCESS_LOCAL_NETWORK in permissions)
        }
    }

    @Test fun realLocalOnlyAndWifiDirectKeepNearbyWifiOnAndroid13Plus() {
        for (sdk in listOf(33, 37)) for (mode in listOf(WirelessHotspotMode.LOCAL_ONLY_HOTSPOT, WirelessHotspotMode.WIFI_P2P)) {
            for (phoneBrowser in listOf(false, true)) {
                val permissions = WirelessPermissions.required(mode, sdk, phoneBrowser)
                assertEquals(true, Manifest.permission.NEARBY_WIFI_DEVICES in permissions)
                assertEquals(true, Manifest.permission.BLUETOOTH_CONNECT in permissions)
                assertEquals(false, Manifest.permission.ACCESS_LOCAL_NETWORK in permissions)
            }
        }
    }

    @Test fun earlierAndroidAndNativeManualKeepTheirExistingRequirements() {
        for (sdk in listOf(29, 31, 32)) for (mode in WirelessHotspotMode.entries) {
            assertEquals(WirelessPermissions.required(mode, sdk), WirelessPermissions.required(mode, sdk, phoneBrowser = true))
        }
        for (sdk in listOf(33, 37)) {
            assertEquals(true, Manifest.permission.NEARBY_WIFI_DEVICES in
                WirelessPermissions.required(WirelessHotspotMode.MANUAL, sdk, phoneBrowser = false))
        }
    }

    @Test fun aRefusalNamesOnlyTheAccessThatIsMissing() {
        val location = R.string.allow_precise_location_for_diplay_in_the_head_unit_s_app_p
        val nearby = R.string.allow_nearby_devices_for_diplay_in_the_head_unit_s_app_per
        val checkPermissions = R.string.could_not_start_carplay_return_to_diplay_and_check_app_per
        assertEquals(location, WirelessPermissions.refusalMessage(listOf(Manifest.permission.ACCESS_FINE_LOCATION)))
        // Android 12 asks for both; Location is named first, Nearby devices once Location is allowed.
        assertEquals(location, WirelessPermissions.refusalMessage(
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_COARSE_LOCATION)))
        assertEquals(nearby, WirelessPermissions.refusalMessage(listOf(Manifest.permission.BLUETOOTH_CONNECT)))
        assertEquals(nearby, WirelessPermissions.refusalMessage(
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_LOCAL_NETWORK)))
        // Android 17 with Nearby devices allowed: local network access alone is not under Nearby devices.
        assertEquals(checkPermissions, WirelessPermissions.refusalMessage(listOf(Manifest.permission.ACCESS_LOCAL_NETWORK)))
    }
}
