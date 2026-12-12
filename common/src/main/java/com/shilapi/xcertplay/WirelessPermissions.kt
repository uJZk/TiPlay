package com.shilapi.xcertplay

import android.Manifest
import android.os.Build
import androidx.annotation.StringRes
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/**
 * Wireless-specific runtime permissions. The local network permission is added separately
 * by [LocalNetworkPermission] when the Android release, target and platform require it.
 */
internal object WirelessPermissions {
    fun required(hotspotMode: WirelessHotspotMode, sdkInt: Int, phoneBrowser: Boolean = false): List<String> = when {
        // The phone's MANUAL mode attaches to an already-running system hotspot;
        // it does not call startLocalOnlyHotspot or the Wi-Fi Direct APIs.
        hotspotMode == WirelessHotspotMode.EXISTING_WIFI ||
            (phoneBrowser && hotspotMode == WirelessHotspotMode.MANUAL && sdkInt >= Build.VERSION_CODES.TIRAMISU) ->
            if (sdkInt >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        sdkInt >= Build.VERSION_CODES.TIRAMISU -> listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        sdkInt >= Build.VERSION_CODES.S -> listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        else -> listOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    /**
     * What the CarPlay screen asks for once the wireless start permissions were refused (#290): Location,
     * or Nearby devices for Bluetooth and Nearby Wi-Fi devices. Anything else, such as Android 17's local
     * network access, is not under Nearby devices, so the screen only says to check the app permissions.
     */
    @StringRes
    fun refusalMessage(missing: Collection<String>): Int = when {
        Manifest.permission.ACCESS_FINE_LOCATION in missing || Manifest.permission.ACCESS_COARSE_LOCATION in missing ->
            R.string.allow_precise_location_for_diplay_in_the_head_unit_s_app_p
        Manifest.permission.BLUETOOTH_CONNECT in missing || Manifest.permission.NEARBY_WIFI_DEVICES in missing ->
            R.string.allow_nearby_devices_for_diplay_in_the_head_unit_s_app_per
        else -> R.string.could_not_start_carplay_return_to_diplay_and_check_app_per
    }
}
