package com.shilapi.xcertplay

import android.app.Activity
import android.os.Bundle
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
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiLanFieldsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: org.robolectric.android.controller.ActivityController<ComponentActivity>
    private lateinit var page: BrowserMainSettingsMenu
    private var wifiDispatches = 0
    private var changes = 0
    private val scheduler = TestEditScheduler()

    /** A virtual main-thread queue; Compose's own idling does not advance this clock. */
    private class TestEditScheduler : BrowserEditScheduler {
        private class Pending(val action: Runnable, val due: Long)
        private val pending = mutableListOf<Pending>()
        private var now = 0L
        var lastDelay = -1L
            private set
        val pendingCount get() = pending.size

        override fun postDelayed(action: Runnable, delayMillis: Long) {
            require(delayMillis >= 0)
            lastDelay = delayMillis
            pending.add(Pending(action, now + delayMillis))
        }
        override fun remove(action: Runnable) { pending.removeAll { it.action === action } }
        fun advance(millis: Long) {
            require(millis >= 0)
            val target = now + millis
            while (true) {
                val next = pending.filter { it.due <= target }.minByOrNull { it.due } ?: break
                pending.remove(next)
                now = next.due
                next.action.run()
            }
            now = target
        }
    }

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio")) {
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Initial local network")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "local-secret-91")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Initial LAN network", "lan-secret-84")
        BrowserExistingWifiSettings.saveSecurity(activity, ManualHotspotSecurity.WPA2)
        page = create(BrowserConnectionDraft.load(activity))
        activity.setContentView(page.view)
        controller.visible().windowFocusChanged(true)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.hasWindowFocus()
        }
        awaitFields(BrowserConnectionDraft.Source.LAN)
    }

    @After fun cleanup() {
        page.dispose()
        activity.finish()
    }

    private class WifiGate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await(); handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }
    private fun create(draft: BrowserConnectionDraft, gate: WifiGate? = null) = BrowserMainSettingsMenu(activity, draft,
        requestPermissions = {}, advanced = {}, about = {}, settingsChanged = { changes++ }, editScheduler = scheduler,
        wifiSettingsDispatchObserved = { wifiDispatches++ }, wifiSettingsProcessorFactory = { catalog, handler ->
            gate?.create(catalog, handler) ?: A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(handler))
        })
    private fun installGate(): WifiGate {
        val gate = WifiGate()
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity), gate)
            activity.setContentView(page.view)
            controller.windowFocusChanged(true)
        }
        awaitFields(BrowserConnectionDraft.Source.LAN)
        return gate
    }
    private fun beginHeldWifi(gate: WifiGate) {
        compose.onNodeWithTag("browser_wifi_settings_action").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.entered.isCompleted }
    }
    private fun releaseHeldWifi(gate: WifiGate, count: Int) {
        gate.release.complete(Unit)
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.processed.get() >= count }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun wifiButton(): View = requireNotNull(page.view.findViewWithTag("browser_wifi_settings_action"))
    private fun clickWifiAndAwaitSystemIntent() {
        compose.onNodeWithTag("browser_wifi_settings_action").assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(activity).peekNextStartedActivity() != null
        }
    }
    private fun sourceTag(source: BrowserConnectionDraft.Source) = "network-source-${source.name}"
    private fun sourceReady(source: BrowserConnectionDraft.Source) =
        compose.onAllNodes(hasTestTag(sourceTag(source))).fetchSemanticsNodes().size == 1
    private fun assertSourceSelection(selected: BrowserConnectionDraft.Source) {
        for (source in BrowserConnectionDraft.Source.entries) {
            val node = compose.onNodeWithTag(sourceTag(source)).fetchSemanticsNode()
            assertEquals(Role.RadioButton, node.config[SemanticsProperties.Role])
            assertEquals(source == selected, node.config[SemanticsProperties.Selected])
        }
    }
    private fun lanNodes(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private fun lanName() = compose.onNodeWithTag("network-ssid").fetchSemanticsNode()
        .config[SemanticsProperties.EditableText].text
    private fun lanPasswordValue() = ReflectionHelpers.getField<ComposeNetworkFieldsState>(page, "lanFieldsState").password()
    private fun awaitFields(expected: BrowserConnectionDraft.Source) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val controlsReady = sourceReady(BrowserConnectionDraft.Source.LOCAL) && sourceReady(BrowserConnectionDraft.Source.LAN)
        if (page.draft.source != expected || !controlsReady) false
        else if (expected == BrowserConnectionDraft.Source.LOCAL) {
            val inputs = lanNodes("network-ssid")
            inputs.size == 1 && inputs.single().config[SemanticsProperties.EditableText].text == page.draft.localSsid
        } else {
            val inputs = lanNodes("network-ssid")
            val password = lanNodes("network-password")
            val wifi = page.view.findViewWithTag<View>("browser_wifi_settings_action")
            val nodes = compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes()
            inputs.size == 1 && inputs.single().config[SemanticsProperties.EditableText].text == page.draft.externalSsid &&
                password.size == (if (page.draft.externalSecurity == ManualHotspotSecurity.OPEN) 0 else 1) &&
                wifi?.let { it.isAttachedToWindow && it.isShown } == true &&
                nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
    }
    private fun advance(millis: Long) = scheduler.advance(millis)
    private fun select(chosen: BrowserConnectionDraft.Source) {
        compose.onNodeWithTag(sourceTag(chosen)).performClick()
        awaitFields(chosen)
        assertSourceSelection(chosen)
    }
    private fun lanName(value: String) = compose.onNodeWithTag("network-ssid").performTextReplacement(value)
    private fun lanPassword(value: String) = compose.onNodeWithTag("network-password").performTextReplacement(value)
    private fun chooseSecurity(index: Int) {
        val security = ManualHotspotSecurity.entries[index]
        compose.onNodeWithTag("network-security").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            lanNodes("network-security-${security.name}").size == 1
        }
        compose.onNodeWithTag("network-security-${security.name}").performClick()
        awaitFields(BrowserConnectionDraft.Source.LAN)
    }
    private fun assertLanError(tag: String) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            lanNodes(tag).singleOrNull()?.config?.contains(SemanticsProperties.Error) == true
        }
    }

    @Test fun composeFieldsMaskPasswordAndWifiActionOpensSystemSettings() {
        val password = compose.onNodeWithTag("network-password").fetchSemanticsNode()
        assertTrue(password.config.contains(SemanticsProperties.Password))
        val wifi = wifiButton()
        assertTrue(wifi.isAttachedToWindow && wifi.isShown && wifi.isEnabled)
        assertFalse(descendants(page.view).filterIsInstance<Button>().any {
            it.text == activity.getString(R.string.settings_hotspot_read)
        })
        clickWifiAndAwaitSystemIntent()
        assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertEquals(0, changes)
    }

    @Test fun detachedWifiButtonCannotOpenSettingsAndWorksAgainAfterReattachment() {
        val gate = installGate()
        try {
            val old = wifiButton()
            assertTrue(old.isAttachedToWindow && old.isShown)
            beginHeldWifi(gate)
            compose.runOnIdle {
                activity.setContentView(View(activity))
                assertFalse(old.isAttachedToWindow)
                assertNull(shadowOf(activity).nextStartedActivity)
                activity.setContentView(page.view)
                controller.windowFocusChanged(true)
            }
            try {
                awaitFields(BrowserConnectionDraft.Source.LAN)
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val wifi = page.view.findViewWithTag<View>("browser_wifi_settings_action")
                val nodes = compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes()
                val fields = ReflectionHelpers.getField<A2uiComposeNetworkFields?>(page, "lanFieldsSurface")
                val ssid = lanNodes("network-ssid")
                val password = lanNodes("network-password")
                val lengthMatches = ssid.singleOrNull()?.let { node ->
                    node.config.contains(SemanticsProperties.EditableText) &&
                        node.config[SemanticsProperties.EditableText].text.length == page.draft.externalSsid.length
                } == true
                throw AssertionError("LAN reattach stalled: sourceIsLan=${page.draft.source == BrowserConnectionDraft.Source.LAN} " +
                    "localRadio=${sourceReady(BrowserConnectionDraft.Source.LOCAL)} " +
                    "lanRadio=${sourceReady(BrowserConnectionDraft.Source.LAN)} " +
                    "ssidCount=${ssid.size} ssidLengthMatches=$lengthMatches passwordCount=${password.size} " +
                    "passwordCountMatches=${password.size == (if (page.draft.externalSecurity == ManualHotspotSecurity.OPEN) 0 else 1)} " +
                    "fieldAccepts=${fields?.canAcceptInput()} windowFocus=${activity.window.decorView.hasWindowFocus()} " +
                    "wifiPresent=${wifi != null} wifiAttached=${wifi?.isAttachedToWindow} " +
                    "wifiShown=${wifi?.isShown} wifiVisibility=${wifi?.visibility} " +
                    "wifiNodes=${nodes.size} wifiDisabled=${nodes.singleOrNull()?.config?.contains(SemanticsProperties.Disabled)}",
                    failure)
            }
            assertTrue(wifiButton().isAttachedToWindow && wifiButton().isShown)
            // The replacement is usable while the old real event is held.
            clickWifiAndAwaitSystemIntent()
            assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
            releaseHeldWifi(gate, 2)
            assertNull("Detached event must not open a second screen", shadowOf(activity).nextStartedActivity)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldWifiButtonCannotOpenSettingsAfterSourceSwitchOrReturnToLan() {
        val gate = installGate()
        try {
            val old = wifiButton()
            beginHeldWifi(gate)
            select(BrowserConnectionDraft.Source.LOCAL)
            assertNull(shadowOf(activity).nextStartedActivity)
            select(BrowserConnectionDraft.Source.LAN)
            val current = wifiButton()
            assertNotSame(old, current)
            assertTrue(current.isAttachedToWindow && current.isShown)
            clickWifiAndAwaitSystemIntent()
            assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
            releaseHeldWifi(gate, 2)
            assertNull("Old generation must not open a second screen", shadowOf(activity).nextStartedActivity)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun disposedPageWifiButtonCannotOpenSettings() {
        val gate = installGate()
        try {
            val old = wifiButton()
            assertTrue(old.isAttachedToWindow && old.isShown)
            beginHeldWifi(gate)
            compose.runOnIdle { page.dispose() }
            releaseHeldWifi(gate, 1)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally { gate.release.complete(Unit) }
    }

    private fun networkHint(): String? {
        val host = ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        val expected = host.messages.firstOrNull { it.first == "network" }?.second
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = runCatching { compose.onAllNodes(hasTestTag("connection_hint:network"),
                useUnmergedTree = true).fetchSemanticsNodes() }.getOrNull()
            if (expected == null) nodes != null && nodes.isEmpty()
            else nodes?.singleOrNull()?.let { node ->
                node.config.contains(SemanticsProperties.Text) &&
                    node.config[SemanticsProperties.Text].joinToString("") { it.text } == expected
            } == true
        }
        if (expected != null) {
            val node = compose.onNodeWithTag("connection_hint:network", useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
        }
        return expected
    }

    @Test fun ssidHintUpdatesBeforeDebounceAndValidEditSavesExactlyOnce() {
        lanName("")
        assertNull(networkHint())
        lanName("A unique LAN for hint testing")
        val hint = requireNotNull(networkHint())
        assertTrue(hint in listOf(
            activity.getString(R.string.settings_hint_wifi_disconnected),
            activity.getString(R.string.settings_hint_wifi_unknown),
            activity.getString(R.string.settings_hint_wifi_mismatch)))
        lanPassword("updated-lan-password")
        assertEquals(400L, scheduler.lastDelay)
        assertEquals(1, scheduler.pendingCount)
        compose.runOnIdle {
            advance(399)
            assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
            assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
            assertEquals(0, changes)
            advance(1)
        }
        assertEquals("A unique LAN for hint testing", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("updated-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals(1, changes)
        compose.runOnIdle { advance(401) }
        assertEquals(1, changes)
    }

    @Test fun laterTypingRestartsTheFullDebounceWindow() {
        lanName("First edit")
        assertEquals(400L, scheduler.lastDelay)
        assertEquals(1, scheduler.pendingCount)
        compose.runOnIdle { advance(399) }
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)

        lanName("Second edit")
        assertEquals(400L, scheduler.lastDelay)
        assertEquals(1, scheduler.pendingCount)
        // The first edit's old 400 ms deadline must no longer commit anything.
        compose.runOnIdle { advance(1) }
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)
        assertEquals(1, scheduler.pendingCount)
        compose.runOnIdle { advance(398) }
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)
        compose.runOnIdle { advance(1) }
        assertEquals("Second edit", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(1, changes)
        assertEquals(0, scheduler.pendingCount)
        compose.runOnIdle { advance(401) }
        assertEquals(1, changes)
    }

    @Test fun selectingCurrentSecurityFlushesAValidPendingEditOnce() {
        lanName("Pending LAN edit")
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)
        chooseSecurity(1) // WPA2 is already selected.
        assertEquals("Pending LAN edit", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(1, changes)
        assertEquals(0, scheduler.pendingCount)
        compose.runOnIdle { advance(401) }
        assertEquals(1, changes)
    }

    @Test fun leavingAnInvalidSsidShowsAnErrorWithoutSaving() {
        compose.onNodeWithTag("network-ssid").performClick()
        lanName("")
        compose.onNodeWithTag("network-password").performClick()
        assertLanError("network-ssid")
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)
    }

    @Test fun invalidWirelessCredentialsStayLocalUntilBothFieldsAreValid() {
        lanName("é".repeat(17))
        compose.runOnIdle { advance(400) }
        assertLanError("network-ssid")
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(0, changes)
        lanName("é".repeat(16))
        lanPassword("1234567")
        compose.runOnIdle { advance(400) }
        assertLanError("network-password")
        assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals(0, changes)
        lanPassword("12345678")
        compose.runOnIdle { advance(400) }
        assertEquals("é".repeat(16), AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("12345678", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals(1, changes)
    }

    @Test fun openModeRetainsStoredAndDraftPasswordsAndRestoresDraft() {
        lanPassword("typed-lan-password")
        chooseSecurity(0)
        assertEquals(ManualHotspotSecurity.OPEN, page.draft.externalSecurity)
        assertEquals("typed-lan-password", page.draft.externalPassword)
        assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        compose.onNodeWithTag("network-password").assertDoesNotExist()
        assertEquals(1, changes)
        chooseSecurity(1)
        compose.onNodeWithTag("network-password").assertExists()
        assertEquals("typed-lan-password", lanPasswordValue())
        assertEquals("typed-lan-password", page.draft.externalPassword)
        assertEquals("typed-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals(2, changes)
    }

    @Test fun restoredOpenPasswordMustBeReviewedBeforeEnablingSecuredNetwork() {
        val restored = Bundle()
        compose.runOnIdle {
            page.draft.externalSecurity = ManualHotspotSecurity.OPEN
            page.draft.externalPassword = "older-draft-password"
            page.draft.retain(restored)
            page.dispose()
            AirPlayPersistence.saveExistingWifiCredentials(activity, "Initial LAN network", "newer-stored-password")
            BrowserExistingWifiSettings.saveSecurity(activity, ManualHotspotSecurity.OPEN)
            page = create(BrowserConnectionDraft.load(activity, restored))
            activity.setContentView(page.view)
        }
        awaitFields(BrowserConnectionDraft.Source.LAN)
        chooseSecurity(1)
        assertLanError("network-password")
        compose.onNodeWithText(activity.getString(R.string.settings_network_password_review)).assertExists()
        assertEquals(ManualHotspotSecurity.OPEN, BrowserExistingWifiSettings.loadSecurity(activity))
        assertEquals("newer-stored-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        lanPassword("user-confirmed-password")
        compose.runOnIdle { advance(400) }
        assertEquals(ManualHotspotSecurity.WPA2, BrowserExistingWifiSettings.loadSecurity(activity))
        assertEquals("user-confirmed-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
    }

    @Test fun invalidLanDraftBlocksSourceSwitchWithoutOverwritingSavedCredentials() {
        lanName("")
        lanPassword("unsaved-lan-password")
        compose.runOnIdle { advance(400) }
        assertEquals(0, changes)
        compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL)).performClick()
        assertSourceSelection(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-source-error").assertExists()
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals("", lanName())
        assertEquals("unsaved-lan-password", lanPasswordValue())
        lanName("Repaired LAN network")
        compose.runOnIdle { advance(400) }
        assertEquals("Repaired LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("unsaved-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        select(BrowserConnectionDraft.Source.LOCAL)
        assertEquals("Initial local network", lanName())
        select(BrowserConnectionDraft.Source.LAN)
        assertEquals("Repaired LAN network", lanName())
        assertEquals("unsaved-lan-password", lanPasswordValue())
        assertEquals("unsaved-lan-password", page.draft.externalPassword)
    }

    @Test fun recreationKeepsInvalidLanDraftWithoutApplyingIt() {
        lanName("")
        lanPassword("unsaved-lan-password")
        val state = Bundle().also { page.draft.retain(it) }
        val before = changes
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity, state))
            activity.setContentView(page.view)
        }
        awaitFields(BrowserConnectionDraft.Source.LAN)
        compose.runOnIdle { advance(401) }
        assertEquals("", lanName())
        assertEquals("unsaved-lan-password", lanPasswordValue())
        assertEquals("unsaved-lan-password", page.draft.externalPassword)
        assertEquals("Initial LAN network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(before, changes)
    }
}
