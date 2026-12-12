package com.shilapi.xcertplay

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class A2uiNetworkSourceViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var page: BrowserMainSettingsMenu
    private val reader = A2uiTestHotspotReader()
    private var settingsChanges = 0
    private val scheduler = BrowserEditTestScheduler()

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio")) {
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Local test network")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "local-secret-91")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "LAN test network", "lan-secret-84")
        BrowserExistingWifiSettings.saveSecurity(activity, ManualHotspotSecurity.WPA2)
        page = create(BrowserConnectionDraft.load(activity))
        activity.setContentView(page.view)
        awaitRadios()
    }

    @After fun cleanup() {
        page.dispose()
        activity.finish()
    }

    private fun create(draft: BrowserConnectionDraft) = BrowserMainSettingsMenu(activity, draft,
        requestPermissions = {}, advanced = {}, about = {}, settingsChanged = { settingsChanges++ }, editScheduler = scheduler,
        hotspotReader = reader::readExplicit)

    private fun label(source: BrowserConnectionDraft.Source) = activity.getString(when (source) {
        BrowserConnectionDraft.Source.LOCAL -> R.string.settings_network_android_hotspot
        BrowserConnectionDraft.Source.LAN -> R.string.existing_wifi_title
    })
    private fun sourceTag(source: BrowserConnectionDraft.Source) = "network-source-${source.name}"
    private fun selected(source: BrowserConnectionDraft.Source): Boolean =
        compose.onNodeWithTag(sourceTag(source)).fetchSemanticsNode().config[SemanticsProperties.Selected]
    private fun awaitRadios() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        BrowserConnectionDraft.Source.entries.all {
            compose.onAllNodes(hasTestTag(sourceTag(it))).fetchSemanticsNodes().size == 1
        } && compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1
    }
    private fun select(source: BrowserConnectionDraft.Source) {
        awaitRadios()
        compose.onNodeWithTag(sourceTag(source)).performClick()
        awaitRadios()
    }
    private fun sourceControl(): A2uiNetworkSourceView =
        BrowserMainSettingsMenu::class.java.getDeclaredField("networkSource").apply { isAccessible = true }.get(page) as A2uiNetworkSourceView
    @Suppress("UNCHECKED_CAST")
    private fun selectionCallback(control: A2uiNetworkSourceView): (BrowserConnectionDraft.Source) -> Unit =
        A2uiNetworkSourceView::class.java.getDeclaredField("activeSelection").apply { isAccessible = true }
            .get(control) as (BrowserConnectionDraft.Source) -> Unit
    private fun advanceEdits() = scheduler.advance(401)

    @Test fun sourceChoicesExposeLocalizedRadioRoleAndSelection() {
        for (source in BrowserConnectionDraft.Source.entries) {
            val node = compose.onNodeWithTag(sourceTag(source)).fetchSemanticsNode()
            assertEquals(Role.RadioButton, node.config[SemanticsProperties.Role])
            assertTrue(node.config.contains(SemanticsActions.OnClick))
            assertTrue("Radio row must support focus", node.config.contains(SemanticsActions.RequestFocus))
            assertTrue(node.config.contains(SemanticsProperties.Focused))
            assertTrue("Radio target should be at least 48 dp high", node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            assertTrue(hasText(label(source)).matches(compose.onNodeWithTag(sourceTag(source)).fetchSemanticsNode()))
            assertEquals(source == BrowserConnectionDraft.Source.LOCAL, selected(source))
        }
        val before = settingsChanges
        compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL)).performClick()
        assertTrue(selected(BrowserConnectionDraft.Source.LOCAL))
        assertFalse(selected(BrowserConnectionDraft.Source.LAN))
        assertEquals(before, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
    }

    @Test fun eachReceiverCombinationCanSelectEitherSourceWithoutChangingTheOtherSettings() {
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                BrowserCarPlaySettings.setDisabled(activity, carDisabled)
                AirPlayReceiverSettings.setDisabled(activity, airDisabled)
            }
            for (source in listOf(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.Source.LOCAL)) {
                val before = settingsChanges
                select(source)
                assertEquals(source, page.draft.source)
                assertEquals(source, BrowserConnectionDraft.load(activity).source)
                assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
                assertEquals(before + 1, settingsChanges)
                compose.waitUntil(5_000) { selected(source) }
            }
        }
    }

    @Test fun clickingCurrentSourceCommitsPendingValidEditOnceAndCancelsTimer() {
        compose.onNodeWithTag("network-ssid").performTextReplacement("New local hotspot")
        compose.runOnIdle {
            scheduler.advance(399)
            assertEquals("Local test network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals(0, settingsChanges)
        }
        compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL)).performClick()
        assertEquals("New local hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, settingsChanges)
        compose.runOnIdle { advanceEdits() }
        assertEquals(1, settingsChanges)
    }

    @Test fun invalidEditsBlockSourceChangeUntilRepairedWithoutOverwritingTheOtherNetwork() {
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        compose.runOnIdle { advanceEdits() }
        assertEquals("Local test network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, settingsChanges)
        compose.onNodeWithText(activity.getString(R.string.settings_network_android_hotspot_name_required)).assertExists()

        select(BrowserConnectionDraft.Source.LAN)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals("LAN test network", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        compose.onNodeWithTag("network-source-error").assertExists()
        compose.onNodeWithTag("network-ssid").performTextReplacement("Repaired local network")
        compose.runOnIdle { advanceEdits() }
        assertEquals("Repaired local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, settingsChanges)
        select(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-ssid").performTextReplacement("Draft LAN network")
        compose.onNodeWithTag("network-password").performTextReplacement("draft-lan-password")
        select(BrowserConnectionDraft.Source.LOCAL)
        assertEquals("Repaired local network", compose.onNodeWithTag("network-ssid").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals("Draft LAN network", page.draft.externalSsid)
        assertEquals("draft-lan-password", page.draft.externalPassword)
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.loadWirelessHotspotMode(activity))
        select(BrowserConnectionDraft.Source.LAN)
        assertEquals("Draft LAN network", compose.onNodeWithTag("network-ssid")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals("draft-lan-password".length, compose.onNodeWithTag("network-password")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text.length)
        assertEquals("draft-lan-password", page.draft.externalPassword)
    }

    @Test fun blockedTopSourceShowsFeedbackImmediatelyBelowTheAttemptedOption() {
        select(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        compose.runOnIdle { advanceEdits() }
        compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL)).performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("network-source-error")).fetchSemanticsNodes().size == 1
        }
        assertEquals(BrowserConnectionDraft.Source.LAN, page.draft.source)
        assertEquals("LAN test network", AirPlayPersistence.loadExistingWifiSsid(activity))
        val local = compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL)).fetchSemanticsNode().boundsInRoot
        val feedback = compose.onNodeWithTag("network-source-error").fetchSemanticsNode().boundsInRoot
        val lan = compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LAN)).fetchSemanticsNode().boundsInRoot
        assertTrue(feedback.top >= local.bottom)
        assertTrue(feedback.bottom <= lan.top)
    }

    @Test fun recreatePreservesInvalidDraftWithoutSavingOrReconnecting() {
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        val state = Bundle().also { page.draft.retain(it) }
        val before = settingsChanges
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity, state))
            activity.setContentView(page.view)
        }
        awaitRadios()
        assertEquals("", compose.onNodeWithTag("network-ssid").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals("local-secret-91", page.draft.localPassword)
        compose.runOnIdle { advanceEdits() }
        assertEquals("Local test network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(before, settingsChanges)
    }

    @Test fun restoredEditedNetworkWaitsForUserEditBeforeReplacingNewerStoredValue() {
        compose.onNodeWithTag("network-ssid").performTextReplacement("Uncommitted draft")
        val state = Bundle().also { page.draft.retain(it) }
        compose.runOnIdle {
            page.dispose()
            AirPlayPersistence.saveManualHotspotSsid(activity, "Changed elsewhere")
            page = create(BrowserConnectionDraft.load(activity, state))
            activity.setContentView(page.view)
        }
        awaitRadios()
        compose.runOnIdle { advanceEdits() }
        assertEquals("Changed elsewhere", AirPlayPersistence.loadManualHotspotSsid(activity))
        compose.onNodeWithText(activity.getString(R.string.settings_network_restored_review)).assertExists()
        compose.onNodeWithTag("network-ssid").performTextReplacement("Confirmed network")
        compose.runOnIdle { advanceEdits() }
        assertEquals("Confirmed network", AirPlayPersistence.loadManualHotspotSsid(activity))
    }

    @Test fun restoredUncommittedSourceShowsSavedSelectionAndPageNotice() {
        page.draft.source = BrowserConnectionDraft.Source.LAN
        val state = Bundle().also { page.draft.retain(it) }
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity, state))
            activity.setContentView(page.view)
        }
        awaitRadios()
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        compose.onNodeWithText(activity.getString(R.string.settings_network_restored_selection)).assertExists()
        assertEquals(0, settingsChanges)
    }

    @Test fun actualSourceMessagesContainNoCredentialOrNetworkName() {
        page.draft.localSsid = "private-local-network-741"
        page.draft.localPassword = "private-local-password-852"
        page.draft.externalSsid = "private-lan-network-963"
        page.draft.externalPassword = "private-lan-password-174"
        val secrets = listOf(page.draft.localSsid, page.draft.localPassword, page.draft.externalSsid, page.draft.externalPassword)
        for (source in BrowserConnectionDraft.Source.entries) {
            val messages = networkSourceMessages(activity, "test-catalog", source)
            assertFalse(messages.filterIsInstance<A2uiCreateSurfaceMessage>().single().shouldSendDataModel)
            val model = messages.filterIsInstance<A2uiUpdateDataModelMessage>().single()
            assertEquals("/source", model.path)
            assertEquals(listOf(source.name), model.value)
            val component = messages.filterIsInstance<A2uiUpdateComponentsMessage>().single().components.single()
            assertEquals("ChoicePicker", component.type)
            assertEquals(mapOf("path" to "/source"), component.properties["value"])
            @Suppress("UNCHECKED_CAST")
            val options = component.properties["options"] as List<Map<String, Any?>>
            assertEquals(setOf("LOCAL", "LAN"), options.map { it["value"] }.toSet())
            val serialized = messages.toString()
            for (secret in secrets) assertFalse(serialized.contains(secret))
        }
    }
    @Test fun actualA2uiModelControlsRadioWithoutSavingHostState() {
        val controlField = BrowserMainSettingsMenu::class.java.getDeclaredField("networkSource").apply { isAccessible = true }
        val control = controlField.get(page) as A2uiNetworkSourceView
        val updaterField = A2uiNetworkSourceView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateModel = updaterField.get(control) as (List<String>) -> Unit
        compose.runOnIdle { updateModel(listOf("LAN")) }
        compose.waitUntil(5_000) { selected(BrowserConnectionDraft.Source.LAN) }
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        assertEquals(0, settingsChanges)
    }

    @Test fun rapidSelectionsRetainSurfaceAndDiscardDetachedCallbacks() {
        val control = sourceControl()
        val originalView = control.view
        val localClick = requireNotNull(compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LOCAL))
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val lanClick = requireNotNull(compose.onNodeWithTag(sourceTag(BrowserConnectionDraft.Source.LAN))
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            repeat(30) { index -> if (index % 2 == 0) lanClick() else localClick() }
            assertSame(originalView, sourceControl().view)
        }
        assertEquals(30, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        val oldSelection = selectionCallback(control)
        compose.runOnIdle {
            activity.setContentView(android.widget.TextView(activity))
            oldSelection(BrowserConnectionDraft.Source.LAN)
        }
        assertEquals(30, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        compose.runOnIdle { activity.setContentView(page.view) }
        awaitRadios()
        compose.waitUntil(5_000) { selected(BrowserConnectionDraft.Source.LOCAL) }
        compose.runOnIdle { oldSelection(BrowserConnectionDraft.Source.LAN) }
        assertEquals(30, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        select(BrowserConnectionDraft.Source.LAN)
        assertEquals(31, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LAN, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.load(activity).source)
    }

    @Test fun hiddenAncestorRetiresOldSelectionAndNewVisibleSelectionWorks() {
        val wrapper = android.widget.FrameLayout(activity)
        compose.runOnIdle {
            activity.setContentView(android.widget.TextView(activity))
            wrapper.addView(page.view)
            activity.setContentView(wrapper)
        }
        awaitRadios()
        val oldSelection = selectionCallback(sourceControl())
        compose.runOnIdle {
            wrapper.visibility = View.GONE
            oldSelection(BrowserConnectionDraft.Source.LAN)
            wrapper.visibility = View.VISIBLE
        }
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        assertEquals(0, settingsChanges)
        awaitRadios()
        compose.runOnIdle { oldSelection(BrowserConnectionDraft.Source.LAN) }
        assertEquals(0, settingsChanges)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        select(BrowserConnectionDraft.Source.LAN)
        assertEquals(BrowserConnectionDraft.Source.LAN, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.load(activity).source)
        assertEquals(1, settingsChanges)
    }

    @Test fun finishingActivityRejectsCapturedSelection() {
        val oldSelection = selectionCallback(sourceControl())
        compose.runOnIdle {
            activity.finish()
            assertTrue(activity.isFinishing)
            oldSelection(BrowserConnectionDraft.Source.LAN)
        }
        assertEquals(BrowserConnectionDraft.Source.LOCAL, page.draft.source)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, BrowserConnectionDraft.load(activity).source)
        assertEquals(0, settingsChanges)
    }

    @Test fun hostPauseFlushesValidPendingEditOnce() {
        compose.onNodeWithTag("network-ssid").performTextReplacement("Pending name")
        compose.runOnIdle {
            page.applyPendingEdits() // CarPlayHostActivity.onPause uses this path.
            advanceEdits()
        }
        assertEquals("Pending name", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, settingsChanges)
    }

    @Test fun switchingSourceCancelsInFlightRootHotspotImport() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("stale-import-name", "stale-import-password")
        reader.gate = gate
        reader.entered = CountDownLatch(1)
        reader.completed.set(false)
        try {
            compose.runOnIdle {
                HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
                page.dispose()
                page = create(BrowserConnectionDraft.load(activity))
                activity.setContentView(page.view)
            }
            awaitRadios()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasTestTag("network-hotspot-read")).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("network-hotspot-read").assertIsEnabled()
            // Drain any prior non-blocking probe and its queued main-thread delivery.
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertTrue("Earlier hotspot probe did not finish", LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertEquals("Unexpected read before explicit click", 1L, reader.entered.count)
            assertEquals("Unexpected read before explicit click", 0, reader.reads.get())
            compose.onNodeWithTag("network-hotspot-read").performClick()
            compose.onNodeWithTag("network-hotspot-read").assertIsNotEnabled()
            val entered = reader.entered.await(5, TimeUnit.SECONDS)
            if (!entered) {
                val field = LocalHotspotAutofill::class.java.getDeclaredField("probes").apply { isAccessible = true }
                val tracker = field.get(null) as LatestSettingsProbe<*>
                fail("Probe worker did not reach blocking reader; idle=${tracker.awaitIdle(100)}")
            }
            assertEquals("The injected reader must be called once", 1, reader.reads.get())
            assertFalse("The injected reader must run off the main thread", reader.calledOnMain)
            select(BrowserConnectionDraft.Source.LAN)
            assertFalse(reader.completed.get())
            assertEquals(1, settingsChanges)
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertEquals(BrowserConnectionDraft.Source.LAN, page.draft.source)
            assertEquals("Local test network", page.draft.localSsid)
            assertEquals("local-secret-91", page.draft.localPassword)
            assertEquals("LAN test network", page.draft.externalSsid)
            assertEquals("lan-secret-84", page.draft.externalPassword)
            assertEquals("Local test network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals("LAN test network", AirPlayPersistence.loadExistingWifiSsid(activity))
            assertEquals("lan-secret-84", AirPlayPersistence.loadExistingWifiPassphrase(activity))
            assertEquals(1, settingsChanges)
        } finally {
            gate.countDown()
            val drained = LocalHotspotAutofill.awaitProbesForTest()
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
            assertTrue(drained)
        }
    }

    @Test fun disposedPageCannotChangeSourceWhileViewRemainsAttached() {
        val before = BrowserConnectionDraft.load(activity).source
        val control = sourceControl()
        val oldSelection = selectionCallback(control)
        compose.runOnIdle {
            assertTrue(control.view.isAttachedToWindow)
            page.dispose()
            oldSelection(BrowserConnectionDraft.Source.LAN)
            page.dispose() // disposal is terminal and idempotent
        }
        assertEquals(before, page.draft.source)
        assertEquals(before, BrowserConnectionDraft.load(activity).source)
        assertEquals(0, settingsChanges)
        assertEquals(View.GONE, control.view.visibility)
        assertFalse(control.view.isShown)
    }

    @Test fun disposedBeforeBootstrapCannotRegisterSourceCallbackLater() {
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity))
            page.dispose()
            activity.setContentView(page.view)
        }
        val control = BrowserMainSettingsMenu::class.java.getDeclaredField("networkSource").apply { isAccessible = true }.get(page) as A2uiNetworkSourceView
        compose.runOnIdle { control.view.createComposition() }
        compose.waitForIdle()
        val updater = A2uiNetworkSourceView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        assertNull(updater.get(control))
        assertEquals(View.GONE, control.view.visibility)
        assertFalse(control.view.isShown)
        assertEquals(BrowserConnectionDraft.load(activity).source, page.draft.source)
        assertEquals(0, settingsChanges)
    }

}
