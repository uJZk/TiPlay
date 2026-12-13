package com.shilapi.xcertplay.receiver

import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.RtspMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.io.ByteArrayInputStream
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test

class ReceiverLegacyHandoffTest {
    private val probe = RtspMessage.Request("GET", "/info?txtAirPlay&txtRAOP", "RTSP/1.0",
        emptyMap(), byteArrayOf())

    @Test fun oldLeaseCloseCannotRemoveReplacement() {
        val old = ReceiverLegacyHandoff.register { profile("old") }
        val replacement = ReceiverLegacyHandoff.register { profile("replacement") }
        try {
            old.close()
            assertFalse(ReceiverLegacyHandoff.isCurrent(old))
            assertTrue(ReceiverLegacyHandoff.isCurrent(replacement))
        } finally { old.close(); replacement.close() }
        assertFalse(ReceiverLegacyHandoff.isCurrent(replacement))
    }

    @Test fun legacyAdmissionPreservesTheOriginalSocketInputAndQueuedRequests() {
        val config = profile("ordinary")
        val calls = AtomicInteger()
        Socket().use { socket ->
            val input = ByteArrayInputStream(byteArrayOf(1, 2, 3))
            val requests = listOf(probe.copy(method = "POST", path = "/fp-setup"), probe.copy(path = "/info"))
            val lease = ReceiverLegacyHandoff.register({ config }, { actualSocket, actualInput, actualRequests ->
                assertSame(socket, actualSocket)
                assertSame(input, actualInput)
                assertSame(requests, actualRequests)
                calls.incrementAndGet()
                true
            })
            try {
                assertTrue(ReceiverLegacyHandoff.isCurrent(lease))
                assertTrue(ReceiverLegacyHandoff.serveLegacyConnection(socket, input, requests))
                assertEquals(1, calls.get())
            } finally { lease.close() }
            assertFalse(ReceiverLegacyHandoff.isCurrent(lease))
            assertFalse(ReceiverLegacyHandoff.serveLegacyConnection(socket, input, requests))
        }
    }

    @Test fun providerFailureOrNonLegacyFirstRequestCannotInvokeTheSessionCallback() {
        val lease = ReceiverLegacyHandoff.register({ error("Closed provider") }, { _, _, _ -> error("Callback must not run") })
        try {
            Socket().use { socket ->
                val input = ByteArrayInputStream(byteArrayOf())
                for (request in listOf(probe, probe.copy(method = "POST", path = "/fp-setup"),
                    probe.copy(method = "GET", path = "/fp-setup"),
                    probe.copy(method = "POST", path = "/fp-setup?txtAirPlay"))) {
                    assertFalse(ReceiverLegacyHandoff.serveLegacyConnection(socket, input, listOf(request)))
                }
                assertFalse(ReceiverLegacyHandoff.serveLegacyConnection(socket, input, emptyList()))
            }
        } finally { lease.close() }
    }

    @Test fun replacementDuringProviderSnapshotCannotEnterTheRetiredSession() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val config = profile("old")
        val old = ReceiverLegacyHandoff.register({
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            config
        }, { _, _, _ -> error("Retired callback must not run") })
        Socket().use { socket ->
            val result = AtomicReference<Boolean>()
            val worker = Thread { result.set(ReceiverLegacyHandoff.serveLegacyConnection(socket,
                ByteArrayInputStream(byteArrayOf()), listOf(probe.copy(method = "POST", path = "/fp-setup")))) }
            var replacement: java.io.Closeable? = null
            try {
                worker.start()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                replacement = ReceiverLegacyHandoff.register { config.copy(name = "replacement") }
                release.countDown()
                worker.join(2_000)
                assertFalse(worker.isAlive)
                assertEquals(false, result.get())
            } finally { release.countDown(); worker.join(2_000); old.close(); replacement?.close() }
        }
    }

    private fun profile(name: String) = ReceiverConfig(name, "02:11:22:33:44:55", AirPlayIdentity.generate())
}
