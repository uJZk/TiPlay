package com.shilapi.xcertplay.orchestration

import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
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
class CarPlayControllerTracePrivacyTest {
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

    @Test fun realSessionTraceStaysOnCallbackAndNeverEntersSystemLog() {
        val captured = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { captured.add(message) }
        })
        val session = AirPlaySession(Socket(), airPlay, identity, PairingStore(), null,
            events(host), object : AirPlayMediaHandler {}).also { sessions.add(it) }
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        ShadowLog.clear()
        session.logTrace("headers=synthetic bodyHex=$marker")
        assertTrue("Expected trace callback was not preserved", captured.single() == "TRACE headers=synthetic bodyHex=$marker")
        assertFalse("Raw trace reached a system log", ShadowLog.getLogs().any { it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker) })
    }

    @Test fun forwardedMessagesNeverDependOnPrefixSpelling() {
        val captured = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { captured.add(message) }
        })
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val messages = listOf("TRACE $marker", "trace $marker", "  TRACE $marker", "\nTRACE $marker", marker)
        ShadowLog.clear()
        messages.forEach(events(host)::onDebugLog)
        assertTrue("Original callback values must remain unchanged", captured == messages)
        assertFalse("Forwarded data reached a system log", ShadowLog.getLogs().any { it.msg.orEmpty().contains(marker) })
    }

    @Test fun safeSessionEventStillAppearsOnceAndForwardsOnce() {
        val captured = mutableListOf<String>()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { captured.add(message) }
        })
        val session = AirPlaySession(Socket(), airPlay, identity, PairingStore(), null,
            events(host), object : AirPlayMediaHandler {}).also { sessions.add(it) }
        val safe = "airplay control encryption enabled"
        val method = AirPlaySession::class.java.getDeclaredMethod("debugLog", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        ShadowLog.clear()
        method.invoke(session, safe, true)
        assertEquals(listOf(safe), captured)
        assertEquals(1, ShadowLog.getLogs().count { it.msg == safe && it.type == Log.INFO })
    }

    @Test fun callbackExceptionCannotEchoForwardedDataIntoSystemLog() {
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val host = controller(object : AirPlaySessionListener {
            override fun onDebugLog(message: String) { throw IllegalStateException(message) }
        })
        ShadowLog.clear()
        events(host).onDebugLog(marker)
        assertTrue(ShadowLog.getLogs().any { it.msg.orEmpty().contains("debug log callback failed type=IllegalStateException") })
        assertFalse("Callback exception echoed data into system log", ShadowLog.getLogs().any { it.msg.orEmpty().contains(marker) || it.throwable?.message.orEmpty().contains(marker) })
    }
}
