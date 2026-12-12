package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiLocalFieldsReadinessTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var page: BrowserMainSettingsMenu
    private val reader = A2uiTestHotspotReader()
    private val renderGate = AtomicReference(CompletableDeferred<Unit>())
    private val collectorEntered = CountDownLatch(1)
    private val collectorCount = AtomicInteger()
    private var changes = 0

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver", "tiplay_browser_network", "tiplay_hotspot_address"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Readiness local network")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "readiness-password")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        reader.reset()
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            settingsChanged = { changes++ }, localFieldsFactory = { host, fields, action, ready ->
                A2uiComposeNetworkFields(host, NetworkFieldsRole.LOCAL_FIELDS, fields, localAction = action,
                    onReadyChanged = ready, processorFactory = { catalog ->
                        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                        object : Processor by actual {
                            override suspend fun collectMessages() {
                                collectorCount.incrementAndGet()
                                collectorEntered.countDown()
                                renderGate.get().await()
                                actual.collectMessages()
                            }
                        }
                    })
            }, hotspotReader = reader::readExplicit)
        activity.setContentView(page.view)
    }
    @After fun cleanup() {
        renderGate.get().complete(Unit)
        page.dispose()
        assertTrue(LocalHotspotAutofill.awaitProbesForTest())
        shadowOf(Looper.getMainLooper()).idle()
        reader.reset()
        activity.finish()
    }
    private fun nodes(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private fun awaitReady() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        nodes("network-ssid").size == 1 && nodes("network-hotspot-read").size == 1
    }

    @Test fun probeCannotStartUntilRealFieldsAreReadyAndWorksOnceMounted() {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); collectorEntered.count == 0L }
        assertTrue(page.view.isAttachedToWindow)
        assertTrue(nodes("network-ssid").isEmpty())
        assertTrue(nodes("network-hotspot-read").isEmpty())
        assertEquals(0, reader.reads.get())
        renderGate.get().complete(Unit)
        awaitReady()
        compose.onNodeWithTag("network-hotspot-read").performClick()
        assertTrue(LocalHotspotAutofill.awaitProbesForTest())
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals(1, reader.reads.get())
        assertEquals(0, changes)

        val surface = BrowserMainSettingsMenu::class.java.getDeclaredField("localFieldsSurface")
            .apply { isAccessible = true }.get(page) as A2uiComposeNetworkFields
        val container = surface.view.parent as ViewGroup
        val nextRender = CompletableDeferred<Unit>()
        renderGate.set(nextRender)
        compose.runOnIdle { container.removeView(surface.view) }
        assertTrue(nodes("network-hotspot-read").isEmpty())
        compose.runOnIdle { container.addView(surface.view) }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); collectorCount.get() == 2 }
        assertTrue(page.view.isAttachedToWindow)
        assertTrue(nodes("network-ssid").isEmpty())
        assertTrue(nodes("network-hotspot-read").isEmpty())
        assertEquals(1, reader.reads.get())
        nextRender.complete(Unit)
        awaitReady()
        compose.onNodeWithTag("network-hotspot-read").performClick()
        assertTrue(LocalHotspotAutofill.awaitProbesForTest())
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals(2, reader.reads.get())
        assertEquals(0, changes)
    }

}
