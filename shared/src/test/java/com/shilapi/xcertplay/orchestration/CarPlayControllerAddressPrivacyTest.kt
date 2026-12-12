package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.net.InetAddress
import java.net.Socket
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerAddressPrivacyTest {
    private val airPlay = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480))
    private val identity = AirPlayIdentity(ByteArray(32), ByteArray(32), "test")
    private val controllers = mutableListOf<CarPlayController>()
    private val sessions = mutableListOf<AirPlaySession>()

    @After fun close() {
        sessions.forEach { it.close() }
        controllers.forEach { it.close(); assertTrue(it.awaitClosed(2_000)) }
    }

    private fun controller(listener: AirPlaySessionListener): CarPlayController =
        CarPlayController(RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, headUnitIntegrations = false,
                identification = Iap2IdentificationConfig("test", "test", "test", "test", "1", "1", 3)),
            airPlay, identity, PairingStore(), listener, object : AirPlayMediaHandler {}, {})
            .also { controllers.add(it) }

    private fun events(controller: CarPlayController): AirPlaySessionListener =
        ReflectionHelpers.getField(controller, "sessionListener")

    @Test fun actualSessionLifecycleRetainsPrivateCallbackWithoutSystemIdentityOrAddress() {
        val received = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { received.add(message) }
        })
        val identityMarker = "synthetic-id-" + java.util.UUID.randomUUID()
        val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 42))
        val session = AirPlaySession(object : Socket() {
            override fun getInetAddress(): InetAddress = address
        }, airPlay, identity, PairingStore(), null,
            object : AirPlaySessionListener {}, object : AirPlayMediaHandler {}).also { sessions.add(it) }
        ReflectionHelpers.setField(session.pairVerify, "controllerId", identityMarker)
        ShadowLog.clear()
        events(host).onSessionActive(session)
        events(host).onSessionEnded(session)
        assertTrue("Original session identity and address must reach the callback", received.any {
            it.startsWith("AirPlay session active") && it.contains(identityMarker) && it.contains(address.hostAddress)
        })
        assertTrue("System diagnostics must retain the active event", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains("AirPlay session active controllerPresent=true peerPresent=true")
        })
        assertTrue("System diagnostics must retain the ended event", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains("AirPlay session ended peerPresent=true")
        })
        assertFalse("Session identity/address reached system logs", ShadowLog.getLogs().any {
            val logText = it.msg.orEmpty() + it.throwable?.message.orEmpty()
            logText.contains(identityMarker) || logText.contains(address.hostAddress)
        })
    }

    @Test fun wirelessSensitiveEventPreservesPrivateCallbackAndOnlyWritesSafeStatus() {
        val received = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { received.add(message) }
        })
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val privateMessage = "wireless selected Bluetooth target name=$marker address=$marker"
        val safeMessage = "wireless selected Bluetooth target present=true"
        val method = CarPlayController::class.java.getDeclaredMethod("debugSensitiveLog", String::class.java, String::class.java).apply { isAccessible = true }
        ShadowLog.clear()
        method.invoke(host, privateMessage, safeMessage)
        assertTrue("Private value must be preserved in the callback", received.single() == privateMessage)
        assertTrue(ShadowLog.getLogs().any { it.msg == safeMessage })
        assertFalse("Wireless private data reached system logs", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker)
        })
        val ncmPrivate = "ncm using hostMac=$marker"
        method.invoke(host, ncmPrivate, "ncm host MAC configured")
        assertTrue("NCM host value must be preserved in the callback", received.last() == ncmPrivate)
        assertTrue(ShadowLog.getLogs().any { it.msg == "ncm host MAC configured" })
        assertFalse("NCM host value reached system logs", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker)
        })
        val attachPrivate = "wired VPN/NCM transport attach result=failed $marker detail=$marker"
        method.invoke(host, attachPrivate, "wired VPN/NCM transport attach result=failed")
        assertTrue("Attach detail must remain available to the callback", received.last() == attachPrivate)
        assertTrue(ShadowLog.getLogs().any { it.msg == "wired VPN/NCM transport attach result=failed" })
        assertFalse("Attach detail reached system logs", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker)
        })
    }

    @Test fun sensitiveFailureDoesNotLogExceptionMessagesOrCausesButForwardsThem() {
        val received = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { received.add(message) }
        })
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val error = java.io.IOException(marker, IllegalArgumentException(marker))
        val method = CarPlayController::class.java.getDeclaredMethod("debugSensitiveFailure", String::class.java, Throwable::class.java).apply { isAccessible = true }
        ShadowLog.clear()
        method.invoke(host, "wireless bring-up failed", error)
        assertTrue("Private failure detail must reach the callback", received.single().contains(marker))
        assertTrue("System diagnostics must retain failure type", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains("wireless bring-up failed type=IOException")
        })
        assertFalse("Exception content reached system logs", ShadowLog.getLogs().any {
            it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker)
        })
    }
}
