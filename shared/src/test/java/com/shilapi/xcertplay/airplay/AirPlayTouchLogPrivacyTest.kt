package com.shilapi.xcertplay.airplay

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayTouchLogPrivacyTest {
    @Test fun firstTouchIsSentUnchangedButSystemLogContainsOnlyCountAndLength() {
        val callbacks = mutableListOf<String>()
        val output = ByteArrayOutputStream()
        val socket = object : Socket() {
            override fun getOutputStream(): OutputStream = output
        }
        val current = AirPlaySession(Socket(),
            AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity(ByteArray(32), ByteArray(32), "test"), PairingStore(), null,
            object : AirPlaySessionListener {
                override fun onDebugLog(message: String) { callbacks.add(message) }
            }, object : AirPlayMediaHandler {})
        try {
            val trackerField = AirPlaySession::class.java.getDeclaredField("commandResults").apply { isAccessible = true }
            val tracker = trackerField.get(current) as CarPlayCommandResults
            val generation = tracker.open().first
            fun setField(name: String, value: Any) {
                AirPlaySession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(current, value)
            }
            setField("eventSocket", socket)
            setField("eventCipher", ControlCipher(ByteArray(32), ByteArray(32)))
            setField("eventGeneration", generation)
            val contacts = listOf(AirPlayContact(1, .321, .432, true))
            val expected = AirPlayHid.touchReport(contacts.map { it.copy(x = it.x * 800, y = it.y * 480) })
            val encoded = expected.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            ShadowLog.clear()
            assertTrue("The touch must be sent", current.sendTouch(contacts))
            val decoded = ControlCipher(ByteArray(32), ByteArray(32)).decrypt(output.toByteArray()).data
            val packet = RtspMessage.parseMessages(decoded).messages.single()
            val message = BplistCodec.decode(packet.body) as Map<*, *>
            assertTrue("Decoded event must be an HID report", message["type"] == "hidSendReport")
            assertTrue("Decoded event must contain binary report data", message["hidReport"] is ByteArray)
            val report = message["hidReport"] as ByteArray
            assertTrue("Sent HID report must be byte-for-byte unchanged", report.contentEquals(expected))
            assertTrue("Original private trace callback must remain available", callbacks.any { it.startsWith("TRACE ") && it.contains(encoded, ignoreCase = true) })
            assertTrue("System log must retain safe touch count and byte length", ShadowLog.getLogs().any {
                it.msg.orEmpty().contains("airplay touch report sent contacts=1 reportBytes=${expected.size}")
            })
            assertFalse("System log must omit touch coordinates and report contents", ShadowLog.getLogs().any {
                val text = it.msg.orEmpty()
                text.contains("first=(") || text.contains(encoded, ignoreCase = true)
            })
        } finally { current.close(); socket.close() }
    }
}
