package com.shilapi.xcertplay

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiLocalFieldsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var page: BrowserMainSettingsMenu
    private val reader = A2uiTestHotspotReader()
    private var changes = 0
    private val scheduler = BrowserEditTestScheduler()
    private val pickerDiagnostic = IphonePickerDiagnostic()
    private var pickerActionGate: HoldFirstPickerAction? = null

    private inner class HoldFirstPickerAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await()
                        interceptor.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return interceptor.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return pickerDiagnostic.create(catalog, gate)
        }
    }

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
        AirPlayPersistence.saveManualHotspotSsid(activity, "Initial local network")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "local-secret-91")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Initial LAN network", "lan-secret-84")
        BrowserExistingWifiSettings.saveSecurity(activity, ManualHotspotSecurity.WPA2)
        page = create(BrowserConnectionDraft.load(activity))
        activity.setContentView(page.view)
        awaitFieldsAndSources()
    }

    @After fun cleanup() {
        page.dispose()
        activity.finish()
    }

    private fun create(draft: BrowserConnectionDraft) = BrowserMainSettingsMenu(activity, draft,
        requestPermissions = {}, advanced = {}, about = {}, settingsChanged = { changes++ }, editScheduler = scheduler,
        hotspotReader = reader::readExplicit, iphonePickerProcessorFactory = { catalog, interceptor ->
            pickerActionGate?.create(catalog, interceptor) ?: pickerDiagnostic.create(catalog, interceptor)
        })

    private fun installPickerGate(gate: HoldFirstPickerAction) {
        compose.runOnUiThread {
            page.dispose()
            pickerActionGate = gate
            page = create(BrowserConnectionDraft.load(activity))
            activity.setContentView(page.view)
        }
        awaitFieldsAndSources()
    }
    private fun savedNetwork() = BrowserConnectionDraft.load(activity).copy(phoneAddress = null, phoneName = "")

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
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
    private fun fieldsState() = ReflectionHelpers.getField<ComposeNetworkFieldsState>(page, "localFieldsState")
    private fun localSurface() = ReflectionHelpers.getField<A2uiComposeNetworkFields>(page, "localFieldsSurface")
    private fun nodes(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private val iphoneOption = SemanticsMatcher("one ephemeral iPhone option") { node ->
        node.config.contains(SemanticsProperties.TestTag) &&
            node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
    }
    private fun windowFocus(view: View, focused: Boolean) {
        val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(view, "getViewRootImpl"))
        Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(focused)
    }
    private fun openIphonePicker() {
        compose.runOnUiThread { windowFocus(activity.window.decorView, true) }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); activity.window.decorView.hasWindowFocus() && nodes("iphone_choose_action").size == 1 }
        compose.onNodeWithTag("iphone_choose_action").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); nodes("iphone-picker-dialog").size == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread { windowFocus(activity.window.decorView, false); windowFocus(decor, true) }
        var focused = false
        var options = -1
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                focused = decor.hasWindowFocus()
                options = compose.onAllNodes(iphoneOption).fetchSemanticsNodes().size
                focused && options == 1
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val ownerPresent = runCatching { ReflectionHelpers.getField<Any?>(page, "iphoneOwner") != null }.getOrNull()
            val progress = runCatching { compose.onAllNodes(SemanticsMatcher("progress") {
                it.config.contains(SemanticsProperties.ProgressBarRangeInfo)
            }).fetchSemanticsNodes().size }.getOrDefault(-1)
            val processor = runCatching { pickerDiagnostic.snapshot() }.getOrDefault("unavailable")
            val session = pickerDiagnostic.sessionSnapshot(page)
            throw AssertionError("Picker timeout: focused=$focused, options=$options, progress=$progress, " +
                "pageShown=${page.view.isShown}, ownerPresent=$ownerPresent, processor=$processor, session=$session", failure)
        }
    }
    private fun cancelIphonePicker() {
        compose.onNodeWithTag("iphone-picker-cancel").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); nodes("iphone-picker-dialog").isEmpty() }
    }
    private fun inputText(tag: String): String =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun awaitFieldsAndSources() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val ssid = nodes("network-ssid")
        val password = nodes("network-password")
        val local = page.draft.source == BrowserConnectionDraft.Source.LOCAL
        val expectedSsid = if (local) page.draft.localSsid else page.draft.externalSsid
        val secured = if (local) page.draft.localSecurity != ManualHotspotSecurity.OPEN else page.draft.externalSecured
        ssid.size == 1 && ssid.single().config[SemanticsProperties.EditableText].text == expectedSsid &&
            password.size == (if (secured) 1 else 0) &&
            sourceReady(BrowserConnectionDraft.Source.LOCAL) && sourceReady(BrowserConnectionDraft.Source.LAN)
    }
    private fun advance(millis: Long) = scheduler.advance(millis)
    private fun select(chosen: BrowserConnectionDraft.Source) {
        awaitFieldsAndSources()
        compose.onNodeWithTag(sourceTag(chosen)).performClick()
        awaitFieldsAndSources()
        assertSourceSelection(chosen)
    }
    private fun input(tag: String, value: String) = compose.onNodeWithTag(tag).performTextReplacement(value)
    private fun chooseSecurity(index: Int) {
        compose.onNodeWithTag("network-security").performClick()
        val option = "network-security-${ManualHotspotSecurity.entries[index].name}"
        compose.waitUntil(5_000) { nodes(option).size == 1 }
        compose.onNodeWithTag(option).performClick()
        awaitFieldsAndSources()
    }
    private fun assertError(tag: String) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        nodes(tag).singleOrNull()?.config?.contains(SemanticsProperties.Error) == true
    }

    @Test fun networkLabelsRemainAssociatedAcrossSourceAndSecurityChanges() {
        fun check(ssidLabel: Int, secured: Boolean) {
            assertTrue(hasText(activity.getString(ssidLabel)).matches(compose.onNodeWithTag("network-ssid").fetchSemanticsNode()))
            if (secured) {
                assertTrue(hasText(activity.getString(R.string.hotspot_password)).matches(compose.onNodeWithTag("network-password").fetchSemanticsNode()))
                assertTrue(compose.onNodeWithTag("network-password").fetchSemanticsNode().config.contains(SemanticsProperties.Password))
            } else compose.onNodeWithTag("network-password").assertDoesNotExist()
        }
        for ((source, ssidLabel) in listOf(
            BrowserConnectionDraft.Source.LOCAL to R.string.hotspot_ssid,
            BrowserConnectionDraft.Source.LAN to R.string.existing_wifi_ssid,
        )) {
            select(source)
            check(ssidLabel, secured = true)
            chooseSecurity(0)
            check(ssidLabel, secured = false)
            chooseSecurity(1)
            check(ssidLabel, secured = true)
        }
    }

    @Test fun localInputPersistsOnceAfterDebounceAndMasksPassword() {
        assertTrue(compose.onNodeWithTag("network-password").fetchSemanticsNode().config.contains(SemanticsProperties.Password))
        input("network-ssid", "Updated local network")
        input("network-password", "updated-local-password")
        compose.runOnIdle { advance(399) }
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(0, changes)
        compose.runOnIdle { advance(1) }
        assertEquals("Updated local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals("updated-local-password", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(1, changes)
        compose.runOnIdle { advance(401) }
        assertEquals(1, changes)
    }

    @Test fun validationUsesUtf8SsidBytesAndPasswordLengthBeforeSaving() {
        input("network-ssid", "x".repeat(33))
        compose.runOnIdle { advance(400) }
        assertError("network-ssid")
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, changes)
        input("network-ssid", "é".repeat(16)) // 32 UTF-8 bytes
        input("network-password", "1234567")
        compose.runOnIdle { advance(400) }
        assertError("network-password")
        assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(0, changes)
        input("network-password", "12345678")
        compose.runOnIdle { advance(400) }
        assertEquals("é".repeat(16), AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals("12345678", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(1, changes)
    }

    @Test fun openSecurityRetainsStoredAndDraftPasswordsAndRestoresDraft() {
        input("network-password", "typed-local-password")
        chooseSecurity(0)
        assertEquals(ManualHotspotSecurity.OPEN, page.draft.localSecurity)
        assertEquals("typed-local-password", page.draft.localPassword)
        assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        compose.onNodeWithTag("network-password").assertDoesNotExist()
        assertEquals(1, changes)
        chooseSecurity(1)
        compose.onNodeWithTag("network-password").assertExists()
        assertEquals("typed-local-password".length, inputText("network-password").length)
        assertEquals("typed-local-password", fieldsState().password())
        assertEquals("typed-local-password", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(2, changes)
    }

    @Test fun sourceSwitchKeepsTwoIndependentCredentialDrafts() {
        input("network-ssid", "Pending local network")
        input("network-password", "pending-local-password")
        select(BrowserConnectionDraft.Source.LAN)
        assertEquals("Initial LAN network", inputText("network-ssid"))
        assertEquals("lan-secret-84".length, inputText("network-password").length)
        assertEquals("lan-secret-84", page.draft.externalPassword)
        input("network-ssid", "Pending LAN network")
        input("network-password", "pending-lan-password")
        select(BrowserConnectionDraft.Source.LOCAL)
        assertEquals("Pending local network", inputText("network-ssid"))
        assertEquals("pending-local-password".length, inputText("network-password").length)
        assertEquals("pending-local-password", fieldsState().password())
        assertEquals("Pending LAN network", page.draft.externalSsid)
        assertEquals("pending-lan-password", page.draft.externalPassword)
    }

    @Test fun oldFieldCannotEditAfterSwitchingAwayAndBack() {
        val oldFieldState = fieldsState()
        select(BrowserConnectionDraft.Source.LAN)
        select(BrowserConnectionDraft.Source.LOCAL)
        val previousChanges = changes
        compose.runOnIdle {
            oldFieldState.editName(TextFieldValue("Stale local edit"))
            advance(401)
        }
        assertEquals("Initial local network", oldFieldState.ssid())
        assertEquals("Initial local network", page.draft.localSsid)
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(previousChanges, changes)
        input("network-ssid", "Current local edit")
        compose.runOnIdle { page.applyPendingEdits() }
        assertEquals("Current local edit", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(previousChanges + 1, changes)
    }

    @Test fun currentSurfaceCanDetachAndRemountWithoutInvalidatingItsFields() {
        val state = fieldsState()
        val surface = localSurface().view
        compose.runOnIdle {
            val parent = surface.parent as ViewGroup
            val index = parent.indexOfChild(surface)
            parent.removeView(surface)
            parent.addView(surface, index)
        }
        awaitFieldsAndSources()
        assertSame(state, fieldsState())
        assertEquals("Initial local network", inputText("network-ssid"))
        input("network-ssid", "After remount")
        compose.runOnIdle { page.applyPendingEdits() }
        assertEquals("After remount", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
    }

    @Test fun oldSecurityCallbackCannotSelectAfterSurfaceReplacementButCurrentMenuCan() {
        val oldState = fieldsState()
        compose.onNodeWithTag("network-security").performClick()
        compose.waitUntil(5_000) { nodes("network-security-OPEN").size == 1 }
        select(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-security-OPEN").assertDoesNotExist()
        select(BrowserConnectionDraft.Source.LOCAL)
        val previousChanges = changes
        compose.runOnIdle { oldState.chooseSecurity(ManualHotspotSecurity.OPEN) }
        assertEquals(ManualHotspotSecurity.WPA2, oldState.security)
        assertEquals(ManualHotspotSecurity.WPA2, page.draft.localSecurity)
        assertEquals(previousChanges, changes)
        chooseSecurity(0)
        assertEquals(ManualHotspotSecurity.OPEN, page.draft.localSecurity)
        assertEquals(previousChanges + 1, changes)
    }

    @Test fun replacedOrCancelledBluetoothDialogCannotSelectButCurrentDialogCan() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val device = adapter.getRemoteDevice("02:00:00:00:00:01").also {
            shadowOf(it).setName("iPhone")
            shadowOf(it).setBondState(BluetoothDevice.BOND_BONDED)
        }
        shadowOf(adapter).setBondedDevices(setOf(device))
        val gate = HoldFirstPickerAction()
        installPickerGate(gate)
        val before = page.draft.copy()
        val persistedBefore = DiPlayPreferences.phoneAddress(activity)
        val networkBefore = savedNetwork()
        try {
            openIphonePicker()
            compose.onNode(iphoneOption).performClick()
            compose.waitUntil(5_000) { gate.entered.isCompleted }
            cancelIphonePicker()
            assertEquals(before, page.draft)
            assertEquals(persistedBefore, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(0, changes)

            openIphonePicker()
            compose.onNode(iphoneOption).performClick()
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.processed.get() == 1 && page.draft.phoneAddress == device.address }
            assertEquals(device.address, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(1, changes)
            gate.release.complete(Unit)
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.processed.get() == 2 }
            assertEquals("The old event must not replace the newer choice", device.address, page.draft.phoneAddress)
            assertEquals(device.address, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(1, changes)
            assertTrue(nodes("iphone-picker-dialog").isEmpty())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldSecurityCallbackCannotChangeDraftAfterSourceSwitch() {
        val oldState = fieldsState()
        compose.onNodeWithTag("network-security").performClick()
        compose.waitUntil(5_000) { nodes("network-security-OPEN").size == 1 }
        select(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-security-OPEN").assertDoesNotExist()
        val previousChanges = changes
        compose.runOnIdle { oldState.chooseSecurity(ManualHotspotSecurity.OPEN) }
        assertEquals(ManualHotspotSecurity.WPA2, oldState.security)
        assertEquals(ManualHotspotSecurity.WPA2, page.draft.localSecurity)
        assertEquals(BrowserConnectionDraft.Source.LAN, page.draft.source)
        assertEquals(previousChanges, changes)
    }

    @Test fun oldSecurityCallbackCannotChangeDraftAfterPageReplacement() {
        val oldState = fieldsState()
        compose.onNodeWithTag("network-security").performClick()
        compose.waitUntil(5_000) { nodes("network-security-OPEN").size == 1 }
        compose.runOnIdle {
            val retainedDraft = page.draft
            page.dispose()
            page = create(retainedDraft)
            activity.setContentView(page.view)
        }
        awaitFieldsAndSources()
        compose.onNodeWithTag("network-security-OPEN").assertDoesNotExist()
        compose.runOnIdle { oldState.chooseSecurity(ManualHotspotSecurity.OPEN) }
        assertEquals(ManualHotspotSecurity.WPA2, oldState.security)
        assertEquals(ManualHotspotSecurity.WPA2, page.draft.localSecurity)
        assertEquals(0, changes)
        chooseSecurity(0)
        assertEquals(ManualHotspotSecurity.OPEN, page.draft.localSecurity)
        assertEquals(1, changes)
    }

    @Test fun oldBluetoothDialogCannotChangeDraftAfterPageReplacement() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val device = adapter.getRemoteDevice("02:00:00:00:00:01").also {
            shadowOf(it).setName("iPhone")
            shadowOf(it).setBondState(BluetoothDevice.BOND_BONDED)
        }
        shadowOf(adapter).setBondedDevices(setOf(device))
        val gate = HoldFirstPickerAction()
        installPickerGate(gate)
        val oldPage = page
        val before = oldPage.draft.copy()
        val persistedBefore = DiPlayPreferences.phoneAddress(activity)
        val networkBefore = savedNetwork()
        try {
            openIphonePicker()
            compose.onNode(iphoneOption).performClick()
            compose.waitUntil(5_000) { gate.entered.isCompleted }
            compose.runOnUiThread {
                oldPage.dispose()
                page = create(before.copy())
                activity.setContentView(page.view)
            }
            awaitFieldsAndSources()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                nodes("iphone-picker-dialog").isEmpty()
            }
            assertEquals(before, oldPage.draft)
            assertEquals(before, page.draft)
            assertEquals(persistedBefore, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(0, changes)

            openIphonePicker()
            compose.onNode(iphoneOption).performClick()
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.processed.get() == 1 && page.draft.phoneAddress == device.address }
            assertEquals(before, oldPage.draft)
            assertEquals(device.address, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(1, changes)
            gate.release.complete(Unit)
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); gate.processed.get() == 2 }
            assertEquals(before, oldPage.draft)
            assertEquals(device.address, page.draft.phoneAddress)
            assertEquals(device.address, DiPlayPreferences.phoneAddress(activity))
            assertEquals(networkBefore, savedNetwork())
            assertEquals(1, changes)
            assertTrue(nodes("iphone-picker-dialog").isEmpty())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun disposedPageFieldCannotChangeOrCommitReplacementDraft() {
        val oldState = fieldsState()
        compose.runOnIdle {
            val retainedDraft = page.draft
            page.dispose()
            page = create(retainedDraft)
            activity.setContentView(page.view)
            oldState.editName(TextFieldValue("Stale field edit"))
            advance(401)
        }
        awaitFieldsAndSources()
        assertEquals("Initial local network", page.draft.localSsid)
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, changes)
        input("network-ssid", "Current field edit")
        compose.runOnIdle { page.applyPendingEdits() }
        assertEquals("Current field edit", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
    }

    @Test fun hiddenAttachedSurfaceRejectsStaleEditsUntilVisibleAgain() {
        val state = fieldsState()
        assertTrue(page.view.isAttachedToWindow && page.view.isShown)
        compose.runOnIdle {
            page.view.visibility = View.GONE
            assertTrue(page.view.isAttachedToWindow)
            state.editName(TextFieldValue("Hidden stale edit"))
            state.editPassword(TextFieldValue("hidden-stale-password"))
            state.chooseSecurity(ManualHotspotSecurity.OPEN)
            advance(401)
        }
        assertEquals("Initial local network", state.ssid())
        assertEquals("local-secret-91", state.password())
        assertEquals(ManualHotspotSecurity.WPA2, state.security)
        assertEquals("Initial local network", page.draft.localSsid)
        assertEquals("local-secret-91", page.draft.localPassword)
        assertEquals(ManualHotspotSecurity.WPA2, page.draft.localSecurity)
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, changes)
        compose.runOnIdle { page.view.visibility = View.VISIBLE }
        awaitFieldsAndSources()
        input("network-ssid", "Visible edit")
        compose.runOnIdle { advance(401) }
        assertEquals("Visible edit", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
    }

    @Test fun focusLossValidatesWithoutPrematureSave() {
        compose.onNodeWithTag("network-ssid").performClick()
        input("network-ssid", "")
        compose.onNodeWithTag("network-password").performClick()
        assertError("network-ssid")
        assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, changes)
    }

    @Test fun pauseFlushAndRecreationPreserveExistingDraftRules() {
        input("network-ssid", "Committed before pause")
        compose.runOnIdle { page.applyPendingEdits(); advance(401) }
        assertEquals("Committed before pause", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
        input("network-ssid", "")
        val state = Bundle().also { page.draft.retain(it) }
        compose.runOnIdle {
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity, state))
            activity.setContentView(page.view)
        }
        awaitFieldsAndSources()
        compose.runOnIdle { advance(401) }
        assertEquals("", inputText("network-ssid"))
        assertEquals("local-secret-91".length, inputText("network-password").length)
        assertEquals("local-secret-91", fieldsState().password())
        assertEquals("Committed before pause", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
    }

    private fun showRootHotspotRead() {
        compose.runOnIdle {
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
            page.dispose()
            page = create(BrowserConnectionDraft.load(activity))
            activity.setContentView(page.view)
        }
        awaitFieldsAndSources()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            nodes("network-hotspot-read").size == 1
        }
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
        assertTrue("Earlier hotspot probe did not finish", LocalHotspotAutofill.awaitProbesForTest())
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals("Unexpected read before explicit click", 1L, reader.entered.count)
        assertEquals("Unexpected read before explicit click", 0, reader.reads.get())
    }

    private fun startRootHotspotRead() {
        val readsBefore = reader.reads.get()
        compose.onNodeWithTag("network-hotspot-read").performClick()
        compose.onNodeWithTag("network-hotspot-read").assertIsNotEnabled()
        val entered = reader.entered.await(5, TimeUnit.SECONDS)
        if (!entered) {
            val field = LocalHotspotAutofill::class.java.getDeclaredField("probes").apply { isAccessible = true }
            val tracker = field.get(null) as LatestSettingsProbe<*>
            fail("Probe worker did not reach blocking reader; idle=${tracker.awaitIdle(100)}")
        }
        assertEquals("The injected reader must be called once", readsBefore + 1, reader.reads.get())
        assertFalse("The injected reader must run off the main thread", reader.calledOnMain)
    }

    @Test fun changingSourceWhileHotspotReadIsPendingDiscardsOldResult() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("stale-import-name", "stale-import-password")
        reader.gate = gate
        try {
            showRootHotspotRead()
            startRootHotspotRead()
            select(BrowserConnectionDraft.Source.LAN)
            assertFalse(reader.finished.get())
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertEquals("Initial local network", page.draft.localSsid)
            assertEquals("local-secret-91", page.draft.localPassword)
            assertEquals("Initial LAN network", inputText("network-ssid"))
            assertEquals("lan-secret-84".length, inputText("network-password").length)
            assertEquals("lan-secret-84", page.draft.externalPassword)
            assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals(1, changes)
        } finally {
            gate.countDown()
            val drained = LocalHotspotAutofill.awaitProbesForTest()
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
            assertTrue(drained)
        }
    }

    @Test fun hotspotReadDoesNotOverwriteConcurrentTyping() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("read-name", "read-password")
        reader.gate = gate
        try {
            showRootHotspotRead()
            startRootHotspotRead()
            input("network-ssid", "Typed while reading")
            assertFalse(reader.finished.get())
            assertEquals(0, changes)
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            val message = activity.getString(R.string.settings_hotspot_read_changed)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
            assertEquals("Typed while reading", inputText("network-ssid"))
            assertEquals("Typed while reading", page.draft.localSsid)
            assertEquals("local-secret-91", fieldsState().password())
            compose.runOnIdle { advance(401) }
            assertEquals("Typed while reading", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(1, changes)
        } finally {
            gate.countDown()
            val drained = LocalHotspotAutofill.awaitProbesForTest()
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
            assertTrue(drained)
        }
    }

    @Test fun hotspotReadDoesNotReplaceNameWhenPasswordChanges() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("read-name", "read-password")
        reader.gate = gate
        try {
            showRootHotspotRead()
            startRootHotspotRead()
            input("network-password", "typed-password")
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            val message = activity.getString(R.string.settings_hotspot_read_changed)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
            assertEquals("Initial local network", page.draft.localSsid)
            assertEquals("typed-password", page.draft.localPassword)
            compose.runOnIdle { advance(401) }
            assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("typed-password", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(1, changes)
        } finally {
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
        }
    }

    @Test fun editingAndRestoringNameStillRejectsTheOldRead() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("read-name", "read-password")
        reader.gate = gate
        try {
            showRootHotspotRead()
            startRootHotspotRead()
            input("network-ssid", "temporary name")
            input("network-ssid", "Initial local network")
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            val message = activity.getString(R.string.settings_hotspot_read_changed)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
            compose.runOnIdle { advance(401) }
            assertEquals("Initial local network", page.draft.localSsid)
            assertEquals("local-secret-91", page.draft.localPassword)
            assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(0, changes)
        } finally {
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
        }
    }

    @Test fun hidingAncestorCancelsPendingHotspotReadAndAllowsFreshRead() {
        val oldGate = CountDownLatch(1)
        val newGate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("old-name", "old-passphrase")
        reader.gate = oldGate
        try {
            showRootHotspotRead()
            startRootHotspotRead()
            compose.runOnIdle {
                assertTrue(page.view.isAttachedToWindow && page.view.isShown)
                page.view.visibility = View.GONE
                assertTrue("The ancestor must remain attached", page.view.isAttachedToWindow)
                page.view.visibility = View.VISIBLE
            }
            awaitFieldsAndSources()
            compose.waitUntil(5_000) { localSurface().canAcceptInput() }
            oldGate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle(); advance(401) }
            assertTrue("The stale worker must have completed", reader.finished.get())
            assertEquals("Initial local network", page.draft.localSsid)
            assertEquals("local-secret-91", page.draft.localPassword)
            assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(0, changes)

            reader.result = LocalHotspotSettings.Credentials("new-name", "new-passphrase")
            reader.gate = newGate
            reader.entered = CountDownLatch(1)
            reader.finished.set(false)
            compose.onNodeWithTag("network-hotspot-read").assertIsEnabled()
            startRootHotspotRead()
            newGate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.waitUntil(5_000) { page.draft.localSsid == "new-name" && page.draft.localPassword == "new-passphrase" }
            compose.runOnIdle { advance(401) }
            assertEquals("new-name", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("new-passphrase", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(2, reader.reads.get())
            assertEquals(1, changes)
        } finally {
            oldGate.countDown()
            newGate.countDown()
            val drained = LocalHotspotAutofill.awaitProbesForTest()
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
            assertTrue(drained)
        }
    }

    @Test fun hidingOuterAncestorRetiresPendingHotspotRead() {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("old-name", "old-passphrase")
        reader.gate = gate
        try {
            showRootHotspotRead()
            val ancestor = FrameLayout(activity)
            compose.runOnIdle {
                activity.setContentView(View(activity))
                ancestor.addView(page.view)
                activity.setContentView(ancestor)
            }
            awaitFieldsAndSources()
            compose.waitUntil(5_000) { localSurface().canAcceptInput() }
            startRootHotspotRead()
            compose.runOnIdle {
                assertTrue(ancestor.isAttachedToWindow && page.view.isAttachedToWindow)
                ancestor.visibility = View.GONE
                ancestor.visibility = View.VISIBLE
            }
            awaitFieldsAndSources()
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle(); advance(401) }
            assertTrue(reader.finished.get())
            assertEquals("Initial local network", page.draft.localSsid)
            assertEquals("local-secret-91", page.draft.localPassword)
            assertEquals("Initial local network", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals("local-secret-91", AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(0, changes)
        } finally {
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
        }
    }

    private fun assertPartialReadPreservesCredentials(security: ManualHotspotSecurity) {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("partial-name", null)
        reader.gate = gate
        try {
            showRootHotspotRead()
            if (security == ManualHotspotSecurity.OPEN) chooseSecurity(0)
            compose.waitUntil(5_000) { localSurface().canAcceptInput() }
            assertEquals(security, page.draft.localSecurity)
            val nameBefore = page.draft.localSsid
            val passwordBefore = page.draft.localPassword
            val savedNameBefore = AirPlayPersistence.loadManualHotspotSsid(activity)
            val savedPasswordBefore = AirPlayPersistence.loadManualHotspotPassphrase(activity)
            val changesBefore = changes
            startRootHotspotRead()
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            val partialMessage = activity.getString(R.string.settings_hotspot_read_incomplete)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(partialMessage)).fetchSemanticsNodes().size == 1 }
            compose.runOnIdle { advance(401) }
            assertEquals(nameBefore, page.draft.localSsid)
            assertEquals(passwordBefore, page.draft.localPassword)
            assertEquals(nameBefore, fieldsState().ssid())
            assertEquals(passwordBefore, fieldsState().password())
            assertEquals(savedNameBefore, AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals(savedPasswordBefore, AirPlayPersistence.loadManualHotspotPassphrase(activity))
            assertEquals(security, AirPlayPersistence.loadManualHotspotSecurity(activity))
            assertEquals(changesBefore, changes)
        } finally {
            gate.countDown()
            val drained = LocalHotspotAutofill.awaitProbesForTest()
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
            assertTrue(drained)
        }
    }

    @Test fun incompleteRootReadLeavesSecuredCredentialsUnchanged() =
        assertPartialReadPreservesCredentials(ManualHotspotSecurity.WPA2)

    @Test fun incompleteRootReadLeavesOpenNetworkDraftAndStorageUnchanged() =
        assertPartialReadPreservesCredentials(ManualHotspotSecurity.OPEN)

    private fun assertOpenReadPolicy(readPassword: String, applied: Boolean) {
        val gate = CountDownLatch(1)
        reader.reset()
        reader.result = LocalHotspotSettings.Credentials("read-open-name", readPassword)
        reader.gate = gate
        try {
            showRootHotspotRead()
            chooseSecurity(0)
            val nameBefore = page.draft.localSsid
            val passwordBefore = page.draft.localPassword
            val savedNameBefore = AirPlayPersistence.loadManualHotspotSsid(activity)
            val savedPasswordBefore = AirPlayPersistence.loadManualHotspotPassphrase(activity)
            val changesBefore = changes
            startRootHotspotRead()
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            val message = activity.getString(if (applied) R.string.settings_hotspot_read_success
                else R.string.settings_hotspot_read_security_mismatch)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
            compose.runOnIdle { advance(401) }
            if (applied) {
                assertEquals("read-open-name", page.draft.localSsid)
                assertEquals("", page.draft.localPassword)
                assertEquals("read-open-name", AirPlayPersistence.loadManualHotspotSsid(activity))
                assertEquals(savedPasswordBefore, AirPlayPersistence.loadManualHotspotPassphrase(activity))
                assertEquals(changesBefore + 1, changes)
            } else {
                assertEquals(nameBefore, page.draft.localSsid)
                assertEquals(passwordBefore, page.draft.localPassword)
                assertEquals(savedNameBefore, AirPlayPersistence.loadManualHotspotSsid(activity))
                assertEquals(savedPasswordBefore, AirPlayPersistence.loadManualHotspotPassphrase(activity))
                assertEquals(changesBefore, changes)
            }
            assertEquals(ManualHotspotSecurity.OPEN, page.draft.localSecurity)
        } finally {
            gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
            reader.reset()
        }
    }

    @Test fun openSecurityRejectsReadWithNonemptyPassword() = assertOpenReadPolicy("read-password", applied = false)

    @Test fun syntheticEmptyPasswordDoesNotTriggerOpenSecurityConflict() = assertOpenReadPolicy("", applied = true)

    @Test fun fieldSurfaceBootstrapContainsNoNetworkValues() {
        page.draft.localSsid = "private-local-network-741"
        page.draft.localPassword = "private-local-password-852"
        page.draft.externalSsid = "private-lan-network-963"
        page.draft.externalPassword = "private-lan-password-174"
        val secrets = listOf(page.draft.localSsid, page.draft.localPassword, page.draft.externalSsid, page.draft.externalPassword)
        val messages = networkFieldsMessages(NetworkFieldsRole.LOCAL_FIELDS)
        assertEquals(2, messages.size)
        val create = messages.filterIsInstance<A2uiCreateSurfaceMessage>().single()
        assertEquals("local-network-fields", create.surfaceId)
        assertFalse(create.shouldSendDataModel)
        val components = messages.filterIsInstance<A2uiUpdateComponentsMessage>().single()
        assertEquals("local-network-fields", components.surfaceId)
        val component = components.components.single()
        assertEquals("LocalNetworkFields", component.type)
        assertEquals(mapOf("role" to "LOCAL_FIELDS"), component.properties)
        assertTrue(messages.filterIsInstance<A2uiUpdateDataModelMessage>().isEmpty())
        val serialized = messages.toString()
        for (secret in secrets) assertFalse(serialized.contains(secret))
    }

    // The separate runtime test observes the actual processor and diagnostics;
    // bootstrap messages alone do not prove all future channels are safe.
}
