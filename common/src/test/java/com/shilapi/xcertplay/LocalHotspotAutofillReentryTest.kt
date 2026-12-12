package com.shilapi.xcertplay

import android.content.Context
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalHotspotAutofillReentryTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test fun reentrantRequestOwnsTheProbeAndNotifiesSupersededOuterRequest() {
        val events = mutableListOf<String>()
        var inner: LatestSettingsProbe.Token? = null
        val first = LocalHotspotAutofill.requestRead(app, replace = false,
            onSuperseded = {
                events += "first superseded"
                inner = LocalHotspotAutofill.requestRead(app, replace = false,
                    onSuperseded = { events += "inner superseded" }) { events += "inner delivered" }
            }) { events += "first delivered" }
        val outer = LocalHotspotAutofill.requestRead(app, replace = false,
            onSuperseded = { events += "outer superseded" }) { events += "outer delivered" }
        try {
            assertEquals(listOf("first superseded", "outer superseded"), events)
            // Cancelling either retired request must not cancel the reentrant owner.
            LocalHotspotAutofill.cancelRead(first)
            LocalHotspotAutofill.cancelRead(outer)
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("first superseded", "outer superseded", "inner delivered"), events)
        } finally {
            LocalHotspotAutofill.cancelRead(inner)
        }
    }

    @Test fun cancellingReentrantOwnerSuppressesItsPendingDelivery() {
        val events = mutableListOf<String>()
        var inner: LatestSettingsProbe.Token? = null
        val first = LocalHotspotAutofill.requestRead(app, replace = false,
            onSuperseded = {
                events += "first superseded"
                inner = LocalHotspotAutofill.requestRead(app, replace = false,
                    onSuperseded = { events += "inner superseded" }) { events += "inner delivered" }
            }) { events += "first delivered" }
        val outer = LocalHotspotAutofill.requestRead(app, replace = false,
            onSuperseded = { events += "outer superseded" }) { events += "outer delivered" }
        try {
            assertEquals(listOf("first superseded", "outer superseded"), events)
            LocalHotspotAutofill.cancelRead(inner)
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("first superseded", "outer superseded"), events)
        } finally {
            LocalHotspotAutofill.cancelRead(first)
            LocalHotspotAutofill.cancelRead(outer)
            LocalHotspotAutofill.cancelRead(inner)
        }
    }
}
