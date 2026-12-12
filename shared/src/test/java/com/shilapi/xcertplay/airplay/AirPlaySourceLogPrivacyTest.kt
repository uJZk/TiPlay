package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySourceLogPrivacyTest {
    private val config = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480))
    private val identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test")

    private fun session(socket: Socket, callback: (String) -> Unit, media: AirPlayMediaHandler = object : AirPlayMediaHandler {}) =
        AirPlaySession(socket, config, identity, PairingStore(), null,
            object : AirPlaySessionListener {
                override fun onDebugLog(message: String) { callback(message) }
            }, media)

    private fun invokeHandle(session: AirPlaySession, method: String, path: String, body: ByteArray): RtspMessage.Response =
        AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java)
            .apply { isAccessible = true }.invoke(session,
                RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body)) as RtspMessage.Response

    private fun noMarkerInLogs(marker: String) = ShadowLog.getLogs().none {
        it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker)
    }

    @Test fun decodedInfoAndSetupObjectsStayOutOfSystemLogButReachCallback() {
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val received = mutableListOf<String>()
        val current = session(Socket(), { received.add(it) }, object : AirPlayMediaHandler {
            override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>) = emptyMap<String, Any?>()
        })
        try {
            ShadowLog.clear()
            val info = BplistCodec.encode(mapOf("opaque" to marker))
            assertEquals(200, invokeHandle(current, "GET", "/info", info).status ?: 200)
            val setup = BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 100, "opaque" to marker))))
            assertEquals(200, invokeHandle(current, "SETUP", "/stream", setup).status ?: 200)
            assertTrue("Original /info data must remain available to the callback", received.any { it.startsWith("airplay /info request=") && it.contains(marker) })
            assertTrue("Original SETUP data must remain available to the callback", received.any { it.startsWith("airplay SETUP stream type=") && it.contains(marker) })
            assertTrue("Expected safe /info event", ShadowLog.getLogs().any { it.msg.orEmpty().startsWith("airplay /info request bodyBytes=") })
            assertTrue("Expected safe SETUP event", ShadowLog.getLogs().any { it.msg.orEmpty().startsWith("airplay SETUP stream type=100") })
            assertTrue("Raw decoded objects reached a system log", noMarkerInLogs(marker))
        } finally { current.close() }
    }

    @Test fun peerVersionValuesStayOutOfSystemLogWithoutChangingSetup() {
        val marker = "7" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        val received = mutableListOf<String>()
        val current = session(Socket(), { received.add(it) })
        try {
            val body = BplistCodec.encode(mapOf("osVersion" to marker, "sourceVersion" to marker, "timingPort" to 0))
            val request = RtspMessage.Request("SETUP", "/session", "RTSP/1.0", mapOf("cseq" to "1"), body)
            val handle = AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java).apply { isAccessible = true }
            ShadowLog.clear()
            val response = handle.invoke(current, request) as RtspMessage.Response
            assertEquals(200, response.status ?: 200)
            assertTrue("Original version metadata must remain in the callback", received.any {
                it.startsWith("Phone display peer") && it.contains(marker)
            })
            assertTrue("Safe peer status must remain in the system log", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("osVersionReported=true sourceVersionReported=true")
            })
            assertTrue("Peer supplied version reached a system log", noMarkerInLogs(marker))
        } finally { current.close() }
    }

    @Test fun decodedTeardownMapStaysOutOfSystemLogAndProtocolStillResponds() {
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val received = mutableListOf<String>()
        val current = session(Socket(), { received.add(it) })
        try {
            val body = BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 999, "opaque" to marker))))
            ShadowLog.clear()
            val response = invokeHandle(current, "TEARDOWN", "/stream", body)
            assertEquals(200, response.status ?: 200)
            assertTrue("Original TEARDOWN data must remain available to the callback", received.any {
                it.startsWith("airplay TEARDOWN types=") && it.contains(marker)
            })
            assertTrue("A fixed TEARDOWN summary must remain in the system log", ShadowLog.getLogs().any {
                it.msg.orEmpty().startsWith("airplay TEARDOWN all=")
            })
            assertTrue("Raw TEARDOWN data reached a system log", noMarkerInLogs(marker))
        } finally { current.close() }
    }

    @Test fun callbackAndTeardownFailuresLogOnlyTypesAndKeepTeardownWorking() {
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        var teardownCalls = 0
        val current = session(Socket(), { throw IllegalStateException(marker) }, object : AirPlayMediaHandler {
            override fun onSessionClosed(session: AirPlaySession) {
                teardownCalls++
                throw IllegalArgumentException(marker)
            }
        })
        ShadowLog.clear()
        // A callback exception must not echo its contents into logcat.
        current.logDebug("safe event")
        current.close()
        assertEquals(1, teardownCalls)
        assertTrue("Callback failure must retain its type", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains("debug log callback failed type=IllegalStateException")
        })
        assertTrue("Teardown failure must retain its type", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains("airplay media stream teardown failed type=IllegalArgumentException")
        })
        assertTrue("Exception content reached a system log", noMarkerInLogs(marker))
    }

    @Test fun realSocketRequestPathAndSequenceNeverEnterSystemLog() {
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val received = CopyOnWriteArrayList<String>()
        val called = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { peer ->
                peer.soTimeout = 3_000
                val current = session(server.accept(), { text ->
                    received.add(text)
                    if (text.startsWith("airplay rx ") && text.contains(marker)) called.countDown()
                })
                try {
                    ShadowLog.clear()
                    current.start()
                    val request = "GET /unknown?x=$marker RTSP/1.0\r\nCSeq: $marker\r\nContent-Length: 0\r\n\r\n"
                    peer.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
                    assertTrue("Actual control request did not reach callback", called.await(3, TimeUnit.SECONDS))
                    val response = peer.getInputStream().bufferedReader().readLine()
                    assertTrue("Control response must remain available", response.startsWith("RTSP/"))
                    assertTrue("Raw request callback must remain available", received.any { it.startsWith("airplay rx ") && it.contains(marker) })
                    assertTrue("Expected classified route event", ShadowLog.getLogs().any { it.msg.orEmpty().contains("airplay control request method=GET route=other") })
                    assertTrue("Request path or sequence reached a system log", noMarkerInLogs(marker))
                } finally { current.close() }
            }
        }
    }
}
