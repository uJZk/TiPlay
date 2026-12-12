package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [ShortWriteConnectionShadow::class])
class Ch341ShortWritePrivacyTest {
    @Before fun reset() { ShortWriteReplay.reset(); ShadowLog.clear() }

    @Test fun shortWriteKeepsTransferAndProtocolFailureWithoutLoggingData() {
        val output = endpoint(4)
        val session = session(output)
        val synthetic = ByteArray(8) { (it * 19 + 7).toByte() }
        ShortWriteReplay.result = 3
        try {
            try {
                session.bulkWrite(synthetic, 876)
                fail("Short write must fail")
            } catch (error: I2cTransportException.Protocol) {
                assertEquals("CH341 bulk write transferred 3 of 8 bytes", error.message)
            }
            assertTrue("Original payload must reach the original endpoint unchanged", ShortWriteReplay.endpoint === output &&
                ShortWriteReplay.bytes?.contentEquals(synthetic) == true)
            assertEquals(8, ShortWriteReplay.length)
            assertEquals(876, ShortWriteReplay.timeout)
            val entries = ShadowLog.getLogsForTag("Ch341UsbHost").map { it.msg }
            assertEquals(1, entries.size)
            assertTrue("Log must contain only transfer counts", entries.single() == "bulk write sent 3 of 8 bytes")
        } finally { session.close() }
    }

    @Test fun successfulWriteDoesNotEmitShortWriteWarning() {
        val output = endpoint(4)
        val session = session(output)
        val synthetic = ByteArray(8) { (it * 13 + 11).toByte() }
        ShortWriteReplay.result = synthetic.size
        try {
            session.bulkWrite(synthetic, 501)
            assertTrue(ShortWriteReplay.endpoint === output && ShortWriteReplay.bytes?.contentEquals(synthetic) == true)
            assertEquals(501, ShortWriteReplay.timeout)
            assertTrue(ShadowLog.getLogsForTag("Ch341UsbHost").isEmpty())
        } finally { session.close() }
    }

    private fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, address), ClassParameter.from(Int::class.javaPrimitiveType, 2),
        ClassParameter.from(Int::class.javaPrimitiveType, 64), ClassParameter.from(Int::class.javaPrimitiveType, 0))

    private fun session(output: UsbEndpoint): Ch341UsbSession {
        val connection = ReflectionHelpers.callConstructor(UsbDeviceConnection::class.java,
            ClassParameter.from(UsbDevice::class.java, null))
        val iface = ReflectionHelpers.callConstructor(UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 0), ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(String::class.java, null), ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(Int::class.javaPrimitiveType, 0), ClassParameter.from(Int::class.javaPrimitiveType, 0))
        return Ch341UsbSession(connection, iface, endpoint(0x85), output)
    }
}

object ShortWriteReplay {
    var result = 0
    var endpoint: UsbEndpoint? = null
    var bytes: ByteArray? = null
    var length = 0
    var timeout = 0
    fun reset() { result = 0; endpoint = null; bytes = null; length = 0; timeout = 0 }
}

@Implements(UsbDeviceConnection::class)
class ShortWriteConnectionShadow {
    @Implementation fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int {
        ShortWriteReplay.endpoint = endpoint
        ShortWriteReplay.bytes = buffer.copyOf()
        ShortWriteReplay.length = length
        ShortWriteReplay.timeout = timeout
        return ShortWriteReplay.result
    }
    @Implementation fun releaseInterface(intf: UsbInterface) = true
    @Implementation fun close() = Unit
}
