package com.shilapi.xcertplay

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Uses local synthetic identities; only opaque IDs are passed to the picker. */
class IphoneSelectedIdentityMappingTest {
    private val firstAddress = "AA:10:20:30:11:22"
    private val secondAddress = "BB:10:20:30:11:22"
    private val repeatedName = "Synthetic repeated phone"
    private fun source(): IphonePairedDeviceSource = IphonePairedDeviceSource {
        IphoneDeviceRead.Ready(listOf(IphonePairedDevice(firstAddress, repeatedName),
            IphonePairedDevice(secondAddress, repeatedName)))
    }
    private fun opened(selectedAddress: String?) =
        IphoneDeviceSession.open(source(), "Unnamed", selectedAddress = selectedAddress) as IphonePickerOpen.Ready

    @Test fun sameNameAndSuffixStillMapTheCurrentIdentityToTheCorrectOpaqueRow() {
        val first = opened(firstAddress.lowercase())
        try {
            assertEquals(2, first.options.size)
            assertEquals("Identical labels must not imply identical devices", first.options[0].label, first.options[1].label)
            assertNotEquals(first.options[0].id, first.options[1].id)
            first.options.forEach { option ->
                assertEquals(option.id, UUID.fromString(option.id).toString())
                assertFalse("An option ID must not contain local identity", option.id.contains(firstAddress, ignoreCase = true))
                assertFalse("An option ID must not contain local identity", option.id.contains(secondAddress, ignoreCase = true))
                assertFalse("An option ID must not contain the name", option.id.contains(repeatedName))
            }
            val selected = requireNotNull(first.selectedId)
            assertTrue(first.options.any { it.id == selected })
            val result = first.session.select(selected) as IphoneDeviceSelection.Selected
            assertTrue("The selected opaque row must refer to the persisted device", result.address.equals(firstAddress, ignoreCase = true))
        } finally { first.session.close() }

        val second = opened(firstAddress)
        try {
            val selected = requireNotNull(second.selectedId)
            val other = second.options.single { it.id != selected }.id
            val result = second.session.select(other) as IphoneDeviceSelection.Selected
            assertTrue("The other identical-looking row must refer to the other identity", result.address.equals(secondAddress, ignoreCase = true))
        } finally { second.session.close() }
    }

    @Test fun missingIdentityAndNewSessionsDoNotReuseSelectionTokens() {
        val first = opened(firstAddress)
        val firstId = requireNotNull(first.selectedId)
        val second = opened(firstAddress)
        try {
            assertNotEquals("Each picker must use fresh local IDs", firstId, second.selectedId)
            assertSame("A previous session's token must not select in a new one",
                IphoneDeviceSelection.Expired, second.session.select(firstId))
            val current = requireNotNull(second.selectedId)
            assertTrue("The current selected token must remain usable", second.session.select(current) is IphoneDeviceSelection.Selected)
        } finally { first.session.close(); second.session.close() }
        val missing = opened("CC:10:20:30:11:22")
        try { assertNull("An identity no longer paired must not mark a row selected", missing.selectedId) }
        finally { missing.session.close() }
        val none = opened(null)
        try { assertNull("No prior choice means no selected row", none.selectedId) }
        finally { none.session.close() }
    }
}
