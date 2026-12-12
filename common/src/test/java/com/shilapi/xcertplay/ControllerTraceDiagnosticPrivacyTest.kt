package com.shilapi.xcertplay

import com.github.luben.zstd.ZstdInputStream
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.nio.file.Files
import java.util.Base64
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
class ControllerTraceDiagnosticPrivacyTest {
    @Test fun sessionTraceIsFilteredFromStandardAndPreservedOnlyInOptInCapture() {
        val root = Files.createTempDirectory("controller-trace-privacy").toFile()
        val file = root.resolve("diplay.log")
        val journal = root.resolve("capture.tsv.zst")
        val log = SessionLogFile(file)
        val previous = DiagnosticLogPolicy.level
        val marker = "synthetic-marker-" + java.util.UUID.randomUUID()
        val trace = "TRACE synthetic-protocol bodyHex=$marker"
        val controller = CarPlayController(RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, headUnitIntegrations = false,
                identification = Iap2IdentificationConfig("test", "test", "test", "test", "1", "1", 3)),
            AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity(ByteArray(32), ByteArray(32), "test"), PairingStore(),
            object : AirPlaySessionListener {
                override fun onDebugLog(message: String) { AsyncDiagnosticLog.append(log, message) }
            }, object : AirPlayMediaHandler {}, {})
        val listener: AirPlaySessionListener = ReflectionHelpers.getField(controller, "sessionListener")
        try {
            DiagnosticLogPolicy.level = DiagnosticLogLevel.STANDARD
            log.reset("started")
            ShadowLog.clear()
            listener.onDebugLog(trace)
            assertTrue(AsyncDiagnosticLog.awaitIdle(2_000))
            assertFalse("Trace reached ordinary metadata", file.readText().contains(marker))
            assertFalse("Trace reached a system log", ShadowLog.getLogs().any { it.msg.orEmpty().contains(marker) })

            RawTraffic.configure(journal, true, compressed = true)
            listener.onDebugLog(trace)
            assertTrue(AsyncDiagnosticLog.awaitIdle(2_000))
            RawTraffic.configure(journal, false, compressed = true)
            val records = ZstdInputStream(journal.inputStream()).bufferedReader().use { it.readText() }
            val retained = records.lineSequence().filter { it.contains("\tandroid/log\t") }.any { line ->
                runCatching { String(Base64.getDecoder().decode(line.substringAfterLast('\t'))) == trace }.getOrDefault(false)
            }
            assertTrue("Opt-in capture must preserve the callback", retained)
            assertFalse("Trace reached ordinary metadata", file.readText().contains(marker))
            assertFalse("Trace reached a system log", ShadowLog.getLogs().any { it.msg.orEmpty().contains(marker) })
        } finally {
            RawTraffic.configure(journal, false, compressed = true)
            DiagnosticLogPolicy.level = previous
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
            log.close()
            root.deleteRecursively()
        }
    }
}
