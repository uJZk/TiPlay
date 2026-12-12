package com.shilapi.xcertplay.airplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class MediaPacketLogPrivacyTest {
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun actualEncryptedVideoFrameReachesListenerWithoutLoggingPlaintext() {
        val key = ByteArray(32) { 5 }
        val payload = byteArrayOf(0, 0, 0, 16) + ByteArray(16) { (it * 11 + 3).toByte() }
        val expected = byteArrayOf(0, 0, 0, 1) + payload.copyOfRange(4, payload.size)
        val marker = hex(payload)
        val received = AtomicReference<ByteArray>()
        val latch = CountDownLatch(1)
        val screen = ScreenStream(key)
        ShadowLog.clear()
        val port = screen.listen(object : ScreenStream.Listener {
            override fun onFrame(naluBytes: ByteArray) { received.set(naluBytes.copyOf()); latch.countDown() }
        })
        try {
            Socket(InetAddress.getByName("::1"), port).use { socket ->
                val header = ByteArray(128)
                val sealedSize = payload.size + 16
                for (i in 0..3) header[i] = (sealedSize ushr (8 * i)).toByte()
                val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(0), payload, header)
                socket.getOutputStream().apply { write(header); write(sealed); flush() }
                assertTrue("Encrypted video did not reach the actual frame listener", latch.await(5, TimeUnit.SECONDS))
                assertTrue("Decoded video bytes must be preserved", received.get()?.contentEquals(expected) == true)
                val entries = ShadowLog.getLogsForTag("xcertplay-usb").map { it.msg.orEmpty() }
                assertTrue("First frame event must retain lengths", entries.any {
                    it.contains("video first decrypted frame sealed=") && it.contains("plain=${payload.size}")
                })
                assertTrue("System logs must omit video bytes", entries.none {
                    it.contains("head=") || it.contains(marker, ignoreCase = true)
                })
            }
        } finally { screen.close() }
    }

    @Test fun actualEncryptedAudioAndFailedPacketReachListenerWithoutLoggingData() {
        val key = ByteArray(32) { 9 }
        val payload = ByteArray(16) { (it * 13 + 5).toByte() }
        val header = ByteArray(12).apply { this[0] = 0x80.toByte(); this[1] = 0x60 }
        val shortNonce = ByteArray(8) { (it + 1).toByte() }
        val nonce = ByteArray(12).also { shortNonce.copyInto(it, 4) }
        val encrypted = AirPlayCrypto.chachaSeal(key, nonce, payload, header.copyOfRange(4, 12))
        val good = header + encrypted + shortNonce
        val bad = good.copyOf().apply { this[12] = (this[12].toInt() xor 1).toByte() }
        val packets = CountDownLatch(2)
        val goodRaw = AtomicReference<ByteArray>()
        val badRaw = AtomicReference<ByteArray>()
        val delivered = AtomicReference<ByteArray>()
        val stream = AudioStream(key, 100)
        ShadowLog.clear()
        val (port, _) = stream.listen(object : AudioStream.Listener {
            override fun onPacket(wire: ByteArray, rtp: ByteArray?, sample: Int?, error: Throwable?) {
                if (error == null) { goodRaw.set(wire.copyOf()); delivered.set(rtp?.copyOf()) }
                else badRaw.set(wire.copyOf())
                packets.countDown()
            }
        })
        try {
            DatagramSocket().use { socket ->
                val target = InetAddress.getByName("::1")
                socket.send(DatagramPacket(bad, bad.size, target, port))
                socket.send(DatagramPacket(good, good.size, target, port))
                assertTrue("Audio success and failure must reach the actual packet listener", packets.await(5, TimeUnit.SECONDS))
                assertTrue("Failed packet bytes must remain available to capture", badRaw.get()?.contentEquals(bad) == true)
                assertTrue("Valid packet bytes must remain available to capture", goodRaw.get()?.contentEquals(good) == true)
                assertTrue("Delivered decrypted RTP must be unchanged", delivered.get()?.contentEquals(header + payload) == true)
                val entries = ShadowLog.getLogsForTag("xcertplay-usb")
                assertTrue("System logs must retain safe failure type and length", entries.any {
                    it.msg.orEmpty().contains("first decrypt failure wireBytes=${bad.size} type=") && it.throwable == null
                })
                assertTrue("System logs must retain safe packet lengths", entries.any {
                    it.msg.orEmpty().contains("payloadBytes=${payload.size}")
                })
                val payloadMarker = hex(payload)
                val wireMarker = hex(bad)
                assertTrue("System logs must omit audio bytes", entries.none {
                    val message = it.msg.orEmpty()
                    message.contains("payloadHead=") || message.contains("wire=") ||
                        message.contains(payloadMarker, ignoreCase = true) || message.contains(wireMarker, ignoreCase = true)
                })
            }
        } finally { stream.close() }
    }
}
