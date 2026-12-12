package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.UUID

/** Local-only values: do not log, persist or send these records as A2UI events. */
internal class IphonePairedDevice(val address: String, val name: String?)

internal sealed interface IphoneDeviceRead {
    class Ready(val devices: List<IphonePairedDevice>) : IphoneDeviceRead
    data object PermissionMissing : IphoneDeviceRead
    data object BluetoothOff : IphoneDeviceRead
    data object Unavailable : IphoneDeviceRead
}

/** read() obtains a complete fresh snapshot or a typed failure. */
internal fun interface IphonePairedDeviceSource {
    fun read(): IphoneDeviceRead
}

/** Does not hold an Activity and performs no scanning or pairing. */
internal class AndroidIphonePairedDeviceSource(context: Context) : IphonePairedDeviceSource {
    private val app = context.applicationContext

    private fun permitted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // Rechecked before access; the OS can still revoke it in between.
    override fun read(): IphoneDeviceRead {
        if (!permitted()) return IphoneDeviceRead.PermissionMissing
        return try {
            val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return IphoneDeviceRead.Unavailable
            if (!adapter.isEnabled) return IphoneDeviceRead.BluetoothOff
            val devices = adapter.bondedDevices.mapNotNull { device ->
                if (device.bondState != BluetoothDevice.BOND_BONDED) null
                else IphonePairedDevice(device.address, device.name)
            }.sortedBy { it.name ?: "" }
            IphoneDeviceRead.Ready(devices)
        } catch (_: SecurityException) {
            if (!permitted()) IphoneDeviceRead.PermissionMissing else IphoneDeviceRead.Unavailable
        } catch (_: IllegalStateException) {
            IphoneDeviceRead.Unavailable
        }
    }
}

/** Opaque id is the only selection value placed into A2UI. Label remains local display data. */
internal class IphoneDeviceOption(val id: String, val label: String)

internal sealed interface IphonePickerOpen {
    class Ready(val session: IphoneDeviceSession, val options: List<IphoneDeviceOption>, val selectedId: String?) : IphonePickerOpen
    data object PermissionMissing : IphonePickerOpen
    data object BluetoothOff : IphonePickerOpen
    data object Unavailable : IphonePickerOpen
}

internal sealed interface IphoneDeviceSelection {
    /** This value stays local to the initiating page; it must never be logged or serialized. */
    class Selected(val address: String, val name: String?) : IphoneDeviceSelection
    data object PermissionMissing : IphoneDeviceSelection
    data object BluetoothOff : IphoneDeviceSelection
    data object Unavailable : IphoneDeviceSelection
    data object NoLongerPaired : IphoneDeviceSelection
    data object Expired : IphoneDeviceSelection
}

/**
 * One picker owns this short-lived table. Call close on cancel, replacement or page retirement.
 * A successful selection consumes the session. A recoverable validation failure
 * keeps it open, and the next attempt obtains a fresh authoritative snapshot.
 */
internal class IphoneDeviceSession private constructor(
    private val source: IphonePairedDeviceSource,
    private val devicesById: MutableMap<String, IphonePairedDevice>,
) {
    private var closed = false

    fun close() {
        closed = true
        devicesById.clear()
    }

    fun select(id: String): IphoneDeviceSelection {
        if (closed) return IphoneDeviceSelection.Expired
        val target = devicesById[id] ?: return IphoneDeviceSelection.Expired
        val current = source.read()
        // Reading the platform can re-enter a page that retires this session.
        if (closed) return IphoneDeviceSelection.Expired
        return when (current) {
            IphoneDeviceRead.PermissionMissing -> IphoneDeviceSelection.PermissionMissing
            IphoneDeviceRead.BluetoothOff -> IphoneDeviceSelection.BluetoothOff
            IphoneDeviceRead.Unavailable -> IphoneDeviceSelection.Unavailable
            is IphoneDeviceRead.Ready -> {
                val device = current.devices.firstOrNull { it.address.equals(target.address, ignoreCase = true) }
                    ?: return IphoneDeviceSelection.NoLongerPaired
                close()
                IphoneDeviceSelection.Selected(device.address, device.name)
            }
        }
    }

    companion object {
        fun open(source: IphonePairedDeviceSource, unnamedLabel: String, selectedAddress: String? = null): IphonePickerOpen = when (val read = source.read()) {
            IphoneDeviceRead.PermissionMissing -> IphonePickerOpen.PermissionMissing
            IphoneDeviceRead.BluetoothOff -> IphonePickerOpen.BluetoothOff
            IphoneDeviceRead.Unavailable -> IphonePickerOpen.Unavailable
            is IphoneDeviceRead.Ready -> {
                val lookup = linkedMapOf<String, IphonePairedDevice>()
                var selectedId: String? = null
                val options = read.devices.map { device ->
                    val id = UUID.randomUUID().toString()
                    lookup[id] = device
                    if (selectedAddress != null && device.address.equals(selectedAddress, ignoreCase = true)) selectedId = id
                    IphoneDeviceOption(id, "${device.name ?: unnamedLabel} · ${device.address.takeLast(5)}")
                }
                IphonePickerOpen.Ready(IphoneDeviceSession(source, lookup), options, selectedId)
            }
        }
    }
}
