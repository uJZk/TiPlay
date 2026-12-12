package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ipv6NcmPacketLogTest {
    @Test fun endpointAndPortChangesDoNotChangeActualInboundOrOutboundLogs() {
        val first = packet(next = 6, pattern = 0x11)
        val second = packet(next = 6, pattern = 0x72)
        val framed = ByteArray(14) { 0x45 } + first
        val otherFrame = ByteArray(14) { 0x36 } + second
        ShadowLog.clear()
        Ipv6NcmPacketLog.inbound(framed, 14)
        Ipv6NcmPacketLog.inbound(otherFrame, 14)
        Ipv6NcmPacketLog.outbound(first)
        Ipv6NcmPacketLog.outbound(second)
        val entries = ShadowLog.getLogsForTag("xcertplay-usb").map { it.msg }
        // Compare only against fixed metadata, never include packet contents in assertion output.
        assertEquals(4, entries.size)
        assertTrue(entries.all { it == "ncm inbound bytes=48 next=6" || it == "ncm outbound bytes=48 next=6" })
        assertEquals(2, entries.count { it.startsWith("ncm inbound ") })
        assertEquals(2, entries.count { it.startsWith("ncm outbound ") })
    }

    @Test fun protocolAndTruncationRemainUsefulWithoutPacketContents() {
        ShadowLog.clear()
        Ipv6NcmPacketLog.outbound(packet(next = 17, pattern = 0x31))
        val icmp = packet(next = 58, pattern = 0x64).apply { this[40] = 135.toByte() }
        Ipv6NcmPacketLog.outbound(icmp)
        Ipv6NcmPacketLog.outbound(ByteArray(20) { 0x51 })
        val entries = ShadowLog.getLogsForTag("xcertplay-usb").map { it.msg }
        assertEquals(3, entries.size)
        assertTrue(entries[0] == "ncm outbound bytes=48 next=17")
        assertTrue(entries[1] == "ncm outbound bytes=48 next=58 icmp6=135")
        assertTrue(entries[2] == "ncm outbound truncated bytes=20")
    }

    private fun packet(next: Int, pattern: Int): ByteArray = ByteArray(48) { pattern.toByte() }.apply {
        this[0] = 0x60
        this[6] = next.toByte()
    }
}
