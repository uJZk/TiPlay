package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import com.shilapi.xcertplay.host.R

internal object CarBluetoothPreference {
    private const val PREFS = "tiplay_car_bluetooth"
    fun address(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("address", null)
    fun name(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("name", null)
    fun save(context: Context, address: String?, name: String?, retrySelected: Boolean = false,
        notify: (Context, Boolean) -> Unit = { target, retry -> CarBluetoothConnection.selectionChanged(target, forceRetry = retry) }) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("address", address).putString("name", name).apply()
        notify(context, retrySelected)
    }
}

/** Selects a device paired from the car; selecting never scans or starts pairing. */
@SuppressLint("MissingPermission")
internal class CarBluetoothSelection(
    private val activity: Activity,
    private val changed: () -> Unit,
) {
    private fun permitted() = Build.VERSION.SDK_INT < 31 ||
        activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @StringRes fun select(address: String): Int? {
        if (!permitted()) return R.string.settings_car_bluetooth_permission
        if (address.equals(DiPlayPreferences.phoneAddress(activity), true)) {
            return R.string.settings_car_bluetooth_not_iphone
        }
        val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter
        if (runCatching { adapter?.isEnabled }.getOrNull() != true) {
            return R.string.settings_car_bluetooth_enable
        }
        val selection = runCatching {
            val device = adapter?.bondedDevices?.firstOrNull { it.address.equals(address, true) }
                ?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED } ?: return@runCatching null
            device.address to device.name.orEmpty().ifBlank { activity.getString(R.string.paired_device) }
        }.getOrNull()
        if (selection == null) {
            return if (permitted()) R.string.settings_car_bluetooth_pair_first else R.string.settings_car_bluetooth_permission
        }
        // Re-selecting the same paired car is an explicit retry, even when the
        // platform accepted the earlier request without ever connecting it.
        CarBluetoothPreference.save(activity, selection.first, selection.second, retrySelected = true)
        changed()
        return null
    }
}
