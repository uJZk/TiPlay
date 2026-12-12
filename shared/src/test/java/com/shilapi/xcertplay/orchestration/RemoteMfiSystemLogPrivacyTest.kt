package com.shilapi.xcertplay.orchestration

import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RemoteMfiSystemLogPrivacyTest {
    private val airPlay = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480))
    private val identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test")

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
        close()
    }

    private fun controller(address: String, token: String, listener: AirPlaySessionListener,
                           status: (CarPlayStatus) -> Unit): CarPlayController =
        CarPlayController(RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.REMOTE, remoteMfiServer = address, remoteMfiToken = token,
                transport = CarPlayTransport.WIRELESS, headUnitIntegrations = false,
                identification = Iap2IdentificationConfig("test", "test", "test", "test", "1", "1", 3)),
            airPlay, identity, PairingStore(), listener, object : AirPlayMediaHandler {}, status)

    private fun logsExclude(vararg privateValues: String): Boolean = ShadowLog.getLogs().none { entry ->
        val text = entry.msg.orEmpty() + entry.throwable?.message.orEmpty()
        privateValues.any { text.contains(it) }
    }

    @Test fun configuredRemoteServerSuccessKeepsPrivateCallbackAndSafeSystemEvents() {
        val marker = "synthetic-" + UUID.randomUUID().toString().replace("-", "")
        val token = "synthetic-token-" + UUID.randomUUID()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        val requestsAuthenticated = AtomicBoolean(true)
        val reset = CountDownLatch(1)
        val certificate = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val callbacks = CopyOnWriteArrayList<String>()
        val payload = ByteArray(64) { (it + 1).toByte() }
        val payload64 = Base64.getEncoder().encodeToString(payload)
        val digest = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        server.createContext("/$marker/mfi/reset") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") requestsAuthenticated.set(false)
            exchange.respond(200, "{}")
            reset.countDown()
        }
        server.createContext("/$marker/mfi/certificate") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") requestsAuthenticated.set(false)
            exchange.respond(200, "{\"protocolMajor\":3,\"certificate\":\"$payload64\",\"certificateSha256\":\"$digest\"}")
            certificate.countDown()
        }
        server.start()
        val address = "http://127.0.0.1:${server.address.port}/$marker"
        lateinit var host: CarPlayController
        host = controller(address, token, object : AirPlaySessionListener {
            override fun onDebugLog(message: String) {
                callbacks.add(message)
                if (message.startsWith("mfi remote service ready")) {
                    host.close() // stop before unrelated wireless startup can run
                    ready.countDown()
                }
            }
        }, {})
        try {
            ShadowLog.clear()
            host.start()
            assertTrue("Reset did not reach local test service", reset.await(5, TimeUnit.SECONDS))
            assertTrue("Certificate request did not reach local test service", certificate.await(5, TimeUnit.SECONDS))
            assertTrue("Remote provider did not reach ready", ready.await(5, TimeUnit.SECONDS))
            assertTrue("Credentials must still be sent to the configured local service", requestsAuthenticated.get())
            assertTrue("Original discovery callback was not preserved", callbacks.any { it.startsWith("mfi discovery backend=Remote") && it.contains(address) })
            assertTrue("Original ready callback was not preserved", callbacks.any { it.startsWith("mfi remote service ready") && it.contains(address) })
            assertTrue("Safe discovery event is missing", ShadowLog.getLogs().any { it.msg.orEmpty().startsWith("mfi discovery backend=Remote") })
            assertTrue("Safe ready event is missing", ShadowLog.getLogs().any { it.msg.orEmpty().startsWith("mfi remote service ready") })
            assertTrue("Private configured values reached the system log", logsExclude(address, marker, token))
        } finally {
            host.close()
            assertTrue(host.awaitClosed(5_000))
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test fun configuredRemoteServerFailureKeepsFailureOutcomeAndNoAddressInSystemLog() {
        val marker = "synthetic-" + UUID.randomUUID().toString().replace("-", "")
        val token = "synthetic-token-" + UUID.randomUUID()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        val reset = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val authenticated = AtomicBoolean(false)
        val callbacks = CopyOnWriteArrayList<String>()
        server.createContext("/$marker/mfi/reset") { exchange ->
            authenticated.set(exchange.requestHeaders.getFirst("Authorization") == "Bearer $token")
            exchange.respond(503, "{\"detail\":\"unavailable\"}")
            reset.countDown()
        }
        server.start()
        val address = "http://127.0.0.1:${server.address.port}/$marker"
        val host = controller(address, token, object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { callbacks.add(message) }
        }, { status -> if (status is CarPlayStatus.Failed) failed.countDown() })
        try {
            ShadowLog.clear()
            host.start()
            assertTrue("Failure request did not reach local test service", reset.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (failed.count > 0 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                failed.await(25, TimeUnit.MILLISECONDS)
            }
            assertTrue("Failed remote request must keep failure outcome", failed.count == 0L)
            assertTrue("Credentials must still reach the configured local service", authenticated.get())
            assertTrue("Original discovery callback was not preserved", callbacks.any { it.startsWith("mfi discovery backend=Remote") && it.contains(address) })
            assertFalse("A failed reset must not report ready", callbacks.any { it.startsWith("mfi remote service ready") })
            assertTrue("Safe discovery event is missing", ShadowLog.getLogs().any { it.msg.orEmpty().startsWith("mfi discovery backend=Remote") })
            assertTrue("Private configured values reached the system log", logsExclude(address, marker, token))
        } finally {
            host.close()
            assertTrue(host.awaitClosed(5_000))
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
