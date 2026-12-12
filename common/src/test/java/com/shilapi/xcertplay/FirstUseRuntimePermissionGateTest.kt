package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstUseRuntimePermissionGateTest {
    @Test fun busyRequestDoesNotReplaceOwnerOrPermissionSet() {
        val gate = FirstUseRuntimePermissionGate()
        val first = gate.acquire(Any(), listOf("coarse", "fine"))!!
        assertNull(gate.acquire(Any(), listOf("notifications")))
        val wrong = gate.complete(mapOf("notifications" to true))!!
        assertSame(first, wrong.ticket)
        assertSame(FirstUseRuntimePermissionGate.Outcome.MISMATCH, wrong.outcome)
        assertNotNull(gate.acquire(Any(), listOf("notifications")))
    }

    @Test fun cancellationReleasesTicketAndNoRequestCannotBeConsumed() {
        val gate = FirstUseRuntimePermissionGate()
        val first = gate.acquire(Any(), listOf("local"))!!
        val canceled = gate.complete(emptyMap())!!
        assertSame(first, canceled.ticket)
        assertSame(FirstUseRuntimePermissionGate.Outcome.CANCELLED, canceled.outcome)
        assertNull(gate.complete(emptyMap()))
        assertNotNull(gate.acquire(Any(), listOf("local")))
    }

    @Test fun synchronousCallbackWinsOverLaunchException() {
        val gate = FirstUseRuntimePermissionGate()
        val first = gate.acquire(Any(), listOf("connect"))!!
        assertSame(first, gate.complete(mapOf("connect" to true))!!.ticket)
        val second = gate.acquire(Any(), listOf("connect"))!!
        assertFalse(gate.cancel(first))
        assertSame(second, gate.complete(mapOf("connect" to false))!!.ticket)
    }

    @Test fun failedLaunchReleasesOnlyItsOwnTicket() {
        val gate = FirstUseRuntimePermissionGate()
        val first = gate.acquire(Any(), listOf("microphone"))!!
        assertTrue(gate.cancel(first))
        val second = gate.acquire(Any(), listOf("microphone"))!!
        assertFalse(gate.cancel(first))
        assertSame(second, gate.complete(mapOf("microphone" to true))!!.ticket)
    }

    @Test fun lateRequestSpecificResultCannotConsumeNewTicket() {
        val gate = FirstUseRuntimePermissionGate()
        val old = gate.acquire(Any(), listOf("local"))!!
        assertTrue(gate.cancel(old))
        val current = gate.acquire(Any(), listOf("local"))!!
        assertNull(gate.complete(old, mapOf("local" to true)))
        assertTrue(gate.busy)
        assertSame(current, gate.complete(current, mapOf("local" to false))!!.ticket)
    }
}
