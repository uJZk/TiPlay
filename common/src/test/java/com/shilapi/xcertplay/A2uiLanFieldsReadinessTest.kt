package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiUserAction
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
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
class A2uiLanFieldsReadinessTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: org.robolectric.android.controller.ActivityController<ComponentActivity>
    private lateinit var page: BrowserMainSettingsMenu
    private var wifiDispatches = 0
    private val wifiGate = WifiGate()
    private class WifiGate {
        val armed = AtomicBoolean(false)
        val held = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val interceptor = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (armed.compareAndSet(true, false)) return withContext(NonCancellable) {
                        val release = CompletableDeferred<Unit>()
                        held += release
                        release.await()
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
    }
    private val allowRender = CompletableDeferred<Unit>()
    private val entered = CountDownLatch(1)
    private var changes = 0

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver", "tiplay_browser_network"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Readiness LAN", "readiness-password")
        BrowserExistingWifiSettings.saveSecurity(activity, ManualHotspotSecurity.WPA2)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            settingsChanged = { changes++ }, wifiSettingsDispatchObserved = { wifiDispatches++ },
            wifiSettingsProcessorFactory = wifiGate::create,
            lanFieldsFactory = { host, fields, ready ->
                A2uiComposeNetworkFields(host, NetworkFieldsRole.LAN_FIELDS, fields, onReadyChanged = ready,
                    processorFactory = { catalog ->
                        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                        object : Processor by actual {
                            override suspend fun collectMessages() {
                                entered.countDown()
                                allowRender.await()
                                actual.collectMessages()
                            }
                        }
                    })
            })
        activity.setContentView(page.view)
        controller.visible().windowFocusChanged(true)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.hasWindowFocus()
        }
    }
    @After fun cleanup() {
        allowRender.complete(Unit)
        wifiGate.held.forEach { it.complete(Unit) }
        page.dispose()
        activity.finish()
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun awaitWifi() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val host = page.view.findViewWithTag<View>("browser_wifi_settings_action")
        val nodes = compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes()
        compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
            host?.let { it.isAttachedToWindow && it.isShown } == true &&
            nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
    }
    private fun clickWifiAndAwaitIntent() {
        compose.onNodeWithTag("browser_wifi_settings_action").assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(activity).peekNextStartedActivity() != null
        }
    }

    private fun beginHeldWifi(expectedHeld: Int) {
        wifiGate.armed.set(true)
        compose.onNodeWithTag("browser_wifi_settings_action").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); wifiGate.held.size == expectedHeld }
    }
    private fun releaseHeldWifi(index: Int, expectedProcessed: Int) {
        wifiGate.held[index].complete(Unit)
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); wifiGate.processed.get() >= expectedProcessed }
    }

    @Test fun wifiSettingsUnavailableBeforeMountAndAvailableAfter() {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); entered.count == 0L }
        val wifi = requireNotNull(page.view.findViewWithTag<View>("browser_wifi_settings_action"))
        assertTrue(page.view.isAttachedToWindow)
        assertTrue(compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().isEmpty())
        assertFalse("The settings action must be hidden while the real field surface is not ready", wifi.isShown)
        assertTrue("The actual hidden host remains attached", wifi.isAttachedToWindow)
        assertEquals(View.GONE, wifi.visibility)
        // Robolectric can retain a zero-size semantic node for the attached
        // GONE host. Exercise that live node's real click action instead of
        // assuming it disappears from the semantics tree.
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes()
                .singleOrNull()?.config?.contains(SemanticsActions.OnClick) == true
        }
        val hiddenClick = requireNotNull(compose.onNodeWithTag("browser_wifi_settings_action")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { hiddenClick() }
        assertEquals("The hidden action must never dispatch", 0, wifiDispatches)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(0, changes)
        allowRender.complete(Unit)
        awaitWifi()

        beginHeldWifi(1)
        compose.runOnIdle { page.view.visibility = View.GONE }
        assertNull(shadowOf(activity).nextStartedActivity)
        compose.runOnIdle { page.view.visibility = View.VISIBLE }
        awaitWifi()
        clickWifiAndAwaitIntent()
        assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        releaseHeldWifi(0, 2)
        assertNull("The hidden-session event must not open another screen", shadowOf(activity).nextStartedActivity)
        compose.runOnIdle { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); activity.window.decorView.hasWindowFocus() }

        beginHeldWifi(2)
        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        assertNull(shadowOf(activity).nextStartedActivity)
        compose.runOnIdle {
            activity.setContentView(page.view)
            controller.windowFocusChanged(true)
        }
        awaitWifi()
        clickWifiAndAwaitIntent()
        assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        releaseHeldWifi(1, 4)
        assertNull("The detached-session event must not open another screen", shadowOf(activity).nextStartedActivity)
        compose.runOnIdle { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); activity.window.decorView.hasWindowFocus() }

        beginHeldWifi(3)
        compose.runOnIdle { page.dispose() }
        releaseHeldWifi(2, 5)
        assertNull("The disposed page must not launch settings", shadowOf(activity).nextStartedActivity)
        assertEquals(0, changes)
    }
}
