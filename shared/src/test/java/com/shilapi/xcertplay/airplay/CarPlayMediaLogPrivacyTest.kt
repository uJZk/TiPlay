package com.shilapi.xcertplay.airplay

import java.net.Socket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayMediaLogPrivacyTest {
    private fun session(media: AirPlayMediaHandler, callbacks: MutableList<String>, socket: Socket = Socket(),
                        videoInCar: Boolean = false): AirPlaySession = AirPlaySession(
        socket = socket,
        config = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480), videoInCar = videoInCar),
        identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test"),
        pairings = PairingStore(), mfi = null,
        listener = object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { callbacks.add(message) }
        }, media = media,
    )

    private fun handle(session: AirPlaySession, body: ByteArray): RtspMessage.Response =
        AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java)
            .apply { isAccessible = true }.invoke(session,
                RtspMessage.Request("SETUP", "/stream", "RTSP/1.0", emptyMap(), body)) as RtspMessage.Response

    private fun noMarkerInLogs(marker: String) = ShadowLog.getLogs().none { item ->
        item.msg.orEmpty().contains(marker, ignoreCase = true) ||
            generateSequence(item.throwable) { it.cause }.take(8).any {
                it.message.orEmpty().contains(marker, ignoreCase = true)
            }
    }

    @Test fun realAudioSetupRetainsProtocolAndCallbackButOmitsPeerDataFromSystemLog() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = mutableListOf<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val session = session(media, callbacks)
        ReflectionHelpers.setField(session.pairVerify, "sharedSecret", ByteArray(32) { 7 })
        try {
            ShadowLog.clear()
            val stream = mapOf("type" to 100, "streamConnectionID" to 7L,
                "audioType" to marker, "input" to marker, "vocoderInfo" to marker,
                marker to "synthetic-value")
            val body = BplistCodec.encode(mapOf("streams" to listOf(stream)))
            val response = handle(session, body)
            assertEquals(200, response.status ?: 200)
            val decoded = BplistCodec.decode(response.body) as Map<*, *>
            val entries = decoded["streams"] as List<*>
            assertEquals(1, entries.size)
            val returned = entries.single() as Map<*, *>
            assertEquals(100, (returned["type"] as Number).toInt())
            assertTrue("Real audio SETUP must return bound ports", (returned["dataPort"] as Number).toInt() > 0 && (returned["controlPort"] as Number).toInt() > 0)
            assertTrue("Original callback must retain private fields", callbacks.any {
                it.startsWith("Audio: setup") && it.contains(marker, ignoreCase = true)
            })
            assertTrue("System log must retain the safe audio event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("Audio: setup type=100 audioType=other input=unknown")
            })
            assertTrue("Untrusted stream values reached a system log", noMarkerInLogs(marker))
        } finally { session.close() }
    }

    @Test fun realAudioSetupRetainsAllowedTypeAndBooleanDiagnostics() {
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val session = session(media, callbacks)
        withSharedSecret(session)
        try {
            ShadowLog.clear()
            val response = handle(session, BplistCodec.encode(mapOf("streams" to listOf(
                mapOf("type" to 100, "streamConnectionID" to 8L, "audioType" to "default", "input" to true)))))
            assertEquals(200, response.status ?: 200)
            val decoded = BplistCodec.decode(response.body) as Map<*, *>
            val stream = (decoded["streams"] as List<*>).single() as Map<*, *>
            assertTrue("A normal audio stream must remain accepted", (stream["dataPort"] as? Number)?.toInt()?.let { it > 0 } == true)
            assertTrue("Safe known audio classification must remain useful", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("Audio: setup type=100 audioType=default input=true")
            })
            assertTrue("Original setup callback must be retained", callbacks.any {
                it.startsWith("Audio: setup type=100 audioType=default input=true")
            })
        } finally { session.close() }
    }

    @Test fun realBufferedSetupAcceptsStreamWithoutLoggingClientIdentity() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = mutableListOf<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val socket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 1)
        }
        val session = session(media, callbacks, socket)
        try {
            ShadowLog.clear()
            val result = media.onBufferedAudio(session, mapOf("shk" to ByteArray(32),
                "audioFormat" to 0x800000L, "clientID" to marker))
            assertNotNull("Real buffered stream must remain accepted", result)
            assertTrue("Accepted stream must retain its bound port", (result?.get("dataPort") as? Number)?.toInt()?.let { it > 0 } == true)
            assertTrue("System log must retain safe buffered-stream state", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("buffered audio stream clientPresent=true")
            })
            assertTrue("Untrusted buffered client identity reached a system log", noMarkerInLogs(marker))
        } finally { session.close() }
    }

    private fun loopbackSocket(): Socket = object : Socket() {
        override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()
        override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 1)
    }

    private fun withSharedSecret(session: AirPlaySession) {
        ReflectionHelpers.setField(session.pairVerify, "sharedSecret", ByteArray(32) { 7 })
    }

    @Test fun realIapSetupKeepsResponseAndPrivateCallbackWithoutExposingIdentifiersOrAddress() {
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val socket = loopbackSocket()
        val session = session(media, callbacks, socket)
        val seed = 8723456701L
        val connection = 9876543211L
        withSharedSecret(session)
        media.setIapTunnelHandler { true }
        try {
            ShadowLog.clear()
            val response = media.onDataStream(session, mapOf("clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2",
                "type" to 130, "seed" to seed, "streamConnectionID" to connection))
            assertNotNull("Real iAP SETUP must be accepted", response)
            assertTrue("The response must preserve the connection identifier", (response?.get("streamConnectionID") as? Number)?.toLong() == connection)
            assertTrue("A real listener must be bound", (response?.get("dataPort") as? Number)?.toInt()?.let { it > 0 } == true)
            assertTrue("The existing private setup callback must be preserved", callbacks.any {
                it.startsWith("AirPlay iAP SETUP ") && it.contains(seed.toString()) && it.contains(connection.toString())
            })
            assertTrue("The existing private listener callback must be preserved", callbacks.any {
                it.startsWith("AirPlay iAP tunnel listening address=") && it.contains(socket.localAddress.hostAddress)
            })
            assertTrue("Expected safe iAP setup event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("AirPlay iAP SETUP seedPresent=true connectionIdPresent=true")
            })
            assertTrue("Expected safe iAP listener event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("AirPlay iAP tunnel listening family=")
            })
            assertTrue("Identifiers or address reached a system log", ShadowLog.getLogs().none {
                val line = it.msg.orEmpty() + it.throwable?.message.orEmpty()
                line.contains(seed.toString()) || line.contains(connection.toString()) || line.contains(socket.localAddress.hostAddress)
            })
        } finally { session.close(); socket.close() }
    }

    @Test fun realScreenCloseCallbackRetiresSessionWithoutLoggingIdentifierOrException() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val session = session(media, callbacks)
        val connection = 9712345601L
        withSharedSecret(session)
        try {
            ShadowLog.clear()
            val port = media.onScreen(session, 110, mapOf("streamConnectionID" to connection))
            assertTrue("Real screen SETUP must bind a listener", port != null && port > 0)
            @Suppress("UNCHECKED_CAST")
            val streams = ReflectionHelpers.getField<Map<CarPlayMediaEngine.StreamKey, Closeable>>(media, "streams")
            val screen = streams[CarPlayMediaEngine.StreamKey(session, 110)] as ScreenStream
            val listener = ReflectionHelpers.getField<ScreenStream.Listener>(screen, "listener")
            listener.onClosed(IOException(marker))
            assertTrue("The real screen close path must retire the session", session.isClosed)
            assertTrue("Expected safe screen setup event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("airplay screen key connectionIdPresent=true")
            })
            assertTrue("Expected safe screen close event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("screen stream ended type=110 failureType=IOException")
            })
            assertTrue("Screen identifier or failure text reached a system log", ShadowLog.getLogs().none {
                val line = it.msg.orEmpty() + it.throwable?.message.orEmpty()
                line.contains(marker, ignoreCase = true) || line.contains(connection.toString())
            })
        } finally { session.close() }
    }

    @Test fun realVideoSettingsCallbackKeepsPrivateFailureButSystemLogHasOnlyCategory() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val socket = loopbackSocket()
        val session = session(media, callbacks, socket, videoInCar = true)
        withSharedSecret(session)
        ReflectionHelpers.setField(session, "videoPlaybackNegotiated", true)
        try {
            val response = media.onDataStream(session, mapOf("clientTypeUUID" to VideoInCar.SETTINGS_CHANNEL_UUID,
                "type" to 130, "seed" to 7L))
            assertNotNull("Real video-settings SETUP must be accepted", response)
            val channels = ReflectionHelpers.getField<Map<AirPlaySession, *>>(media, "videoSettingsChannels")
            val settings = requireNotNull(channels[session])
            val channel = ReflectionHelpers.getField<VideoSettingsChannel>(settings, "channel")
            val callback = ReflectionHelpers.getField<(String) -> Unit>(channel, "log")
            ShadowLog.clear()
            callback("video settings channel ended: $marker")
            assertTrue("Original callback must retain failure text", callbacks.any {
                it.startsWith("video settings channel ended:") && it.contains(marker)
            })
            assertTrue("System log must retain safe category", ShadowLog.getLogs().any {
                it.msg.orEmpty() == "video settings channel ended"
            })
            assertTrue("Video-settings failure text reached a system log", noMarkerInLogs(marker))
        } finally { session.close(); socket.close() }
    }

    @Test fun realIapCloseCallbackRetiresSessionWithoutLoggingExceptionText() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val socket = loopbackSocket()
        val session = session(media, callbacks, socket)
        withSharedSecret(session)
        try {
            val response = media.onDataStream(session, mapOf("clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2",
                "type" to 130, "seed" to 7L))
            assertNotNull("Real iAP SETUP must be accepted before close", response)
            @Suppress("UNCHECKED_CAST")
            val streams = ReflectionHelpers.getField<Map<CarPlayMediaEngine.StreamKey, Closeable>>(media, "streams")
            val tunnel = streams[CarPlayMediaEngine.StreamKey(session, 130)] as IapTunnel
            val listener = ReflectionHelpers.getField<IapTunnel.Listener>(tunnel, "listener")
            ShadowLog.clear()
            listener.onClosed(IOException(marker))
            assertTrue("iAP close path must retire the session", session.isClosed)
            assertTrue("System log must retain exception class", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("iAP tunnel ended failureType=IOException")
            })
            assertTrue("iAP close exception reached a system log", noMarkerInLogs(marker))
        } finally { session.close(); socket.close() }
    }

    @Test fun realIapHandlerFailureClosesSessionWithoutLoggingExceptionText() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = CopyOnWriteArrayList<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val socket = loopbackSocket()
        val session = session(media, callbacks, socket)
        withSharedSecret(session)
        media.setIapTunnelHandler { throw IllegalStateException(marker) }
        try {
            val response = media.onDataStream(session, mapOf("clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2",
                "type" to 130, "seed" to 7L))
            assertNotNull("Real iAP SETUP must be accepted before handler dispatch", response)
            ShadowLog.clear()
            media.onSetupResponseSent(session)
            assertTrue("Rejected handler must retire the session", session.isClosed)
            assertTrue("System log must retain exception class", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("iAP tunnel relay attachment failed type=IllegalStateException")
            })
            assertTrue("iAP handler exception reached a system log", noMarkerInLogs(marker))
        } finally { session.close(); socket.close() }
    }

    @Test fun realBufferedSetupRejectsNonNumericFormatWithoutLoggingIt() {
        val marker = "synthetic-" + UUID.randomUUID().toString().lowercase()
        val callbacks = mutableListOf<String>()
        val media = CarPlayMediaEngine(object : MediaSink {})
        val session = session(media, callbacks)
        try {
            ShadowLog.clear()
            val result = media.onBufferedAudio(session, mapOf("shk" to ByteArray(32), "audioFormat" to marker))
            assertNull(result)
            assertTrue("Expected the safe rejection event", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("buffered audio format invalid; declined")
            })
            assertTrue("Untrusted format reached a system log", noMarkerInLogs(marker))
        } finally { session.close() }
    }
}
