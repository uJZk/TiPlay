package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test

class IphoneBluetoothSnapshotTest {
    private val exampleAddress = "00:00:00:00:00:01"
    private val otherAddress = "00:00:00:00:00:02"
    private val exampleName = "Example"

    private class Fake(var value: IphoneDeviceRead) : IphonePairedDeviceSource {
        var reads = 0
        override fun read(): IphoneDeviceRead { reads++; return value }
    }
    private fun ready(vararg devices: IphonePairedDevice) = IphoneDeviceRead.Ready(devices.toList())
    private fun opened(fake: Fake) = IphoneDeviceSession.open(fake, "Unnamed") as IphonePickerOpen.Ready
    private fun fake() = Fake(ready(IphonePairedDevice(exampleAddress, exampleName)))

    @Test fun selectionRechecksFreshListAndConsumesSession() {
        val source = fake()
        val open = opened(source)
        assertEquals(1, source.reads)
        val option = open.options.single()
        assertFalse(option.id.contains(exampleAddress))
        assertFalse(option.id.contains(exampleName))
        source.value = ready(IphonePairedDevice(exampleAddress, "Updated"))
        val selection = open.session.select(option.id) as IphoneDeviceSelection.Selected
        assertEquals(exampleAddress, selection.address)
        assertEquals("Updated", selection.name)
        assertEquals(2, source.reads)
        assertSame(IphoneDeviceSelection.Expired, open.session.select(option.id))
        assertEquals(2, source.reads)
    }

    @Test fun revokeDisableUnreadableAndUnpairAreDistinct() {
        val outcomes = listOf(
            IphoneDeviceRead.PermissionMissing to IphoneDeviceSelection.PermissionMissing,
            IphoneDeviceRead.BluetoothOff to IphoneDeviceSelection.BluetoothOff,
            IphoneDeviceRead.Unavailable to IphoneDeviceSelection.Unavailable,
            ready(IphonePairedDevice(otherAddress, exampleName)) to IphoneDeviceSelection.NoLongerPaired,
        )
        for ((next, expected) in outcomes) {
            val source = fake()
            val open = opened(source)
            source.value = next
            val id = open.options.single().id
            assertSame(expected, open.session.select(id))
            assertEquals(2, source.reads)
            source.value = ready(IphonePairedDevice(exampleAddress, exampleName))
            val selected = open.session.select(id) as IphoneDeviceSelection.Selected
            assertEquals(exampleAddress, selected.address)
            assertEquals(3, source.reads)
            assertSame(IphoneDeviceSelection.Expired, open.session.select(id))
            assertEquals(3, source.reads)
        }
    }

    @Test fun replacementSessionCannotUseRetiredOpaqueId() {
        val source = fake()
        val first = opened(source)
        val second = opened(source)
        val firstId = first.options.single().id
        val secondId = second.options.single().id
        assertNotEquals(firstId, secondId)
        first.session.close()
        assertSame(IphoneDeviceSelection.Expired, first.session.select(firstId))
        assertSame(IphoneDeviceSelection.Expired, second.session.select(firstId))
        assertTrue(second.session.select(secondId) is IphoneDeviceSelection.Selected)
    }

    @Test fun emptyAndUnavailableDoNotMisrepresentEachOther() {
        val source = Fake(ready())
        val open = opened(source)
        assertTrue(open.options.isEmpty())
        open.session.close()
        source.value = IphoneDeviceRead.PermissionMissing
        assertSame(IphonePickerOpen.PermissionMissing, IphoneDeviceSession.open(source, "Unnamed"))
        source.value = IphoneDeviceRead.BluetoothOff
        assertSame(IphonePickerOpen.BluetoothOff, IphoneDeviceSession.open(source, "Unnamed"))
        source.value = IphoneDeviceRead.Unavailable
        assertSame(IphonePickerOpen.Unavailable, IphoneDeviceSession.open(source, "Unnamed"))
    }
}
