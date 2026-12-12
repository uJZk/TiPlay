package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsFocused
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CopyOnWriteArrayList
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
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadows.ShadowWindowManagerGlobal
import org.robolectric.util.ReflectionHelpers

/** Actual A2UI button and app picker; all Bluetooth devices are Robolectric fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserIphonePickerIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private val activity: Activity get() = requireNotNull(controller).get()
    private lateinit var page: BrowserMainSettingsMenu
    private val requests = CopyOnWriteArrayList<List<String>>()
    private val settings = CopyOnWriteArrayList<Intent>()
    private val dispatches = AtomicInteger()
    private val address = "02:00:00:00:00:71"
    private var oldEnabled = false
    private var oldDevices: Set<BluetoothDevice> = emptySet()
    private val adapter get() = activity.getSystemService(BluetoothManager::class.java).adapter
    private lateinit var phone: BluetoothDevice
    private var changes = 0

    @Before fun setup() {
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth", "tiplay_permission_requests"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(app, "Synthetic hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "synthetic-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(app, "Synthetic LAN", "synthetic-lan-password")
        BrowserExistingWifiSettings.saveSecurity(app, ManualHotspotSecurity.WPA2)
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            if (::page.isInitialized) page.dispose()
            controller?.let { c ->
                if (!c.get().isDestroyed) {
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
                }
                shadowOf(c.get()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
                shadowOf(c.get().getSystemService(BluetoothManager::class.java).adapter).setBondedDevices(oldDevices)
                shadowOf(c.get().getSystemService(BluetoothManager::class.java).adapter).setEnabled(oldEnabled)
            }
        }
    }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun optionMatcher() = SemanticsMatcher("one ephemeral phone option") { node ->
        node.config.contains(SemanticsProperties.TestTag) && node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
    }
    private fun open(granted: Boolean = true,
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        pickerFactory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        source: IphonePairedDeviceSource? = null,
        launcher: ((Intent) -> Unit)? = null,
        fontScale: Float? = null) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        if (fontScale != null) {
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(Configuration(activity.resources.configuration).apply { this.fontScale = fontScale },
                activity.resources.displayMetrics)
        }
        requireNotNull(controller).setup().visible()
        shadowOf(activity).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        oldEnabled = adapter.isEnabled
        oldDevices = adapter.bondedDevices.toSet()
        phone = adapter.getRemoteDevice(address)
        shadowOf(phone).setName("Synthetic phone")
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(phone))
        if (!granted) shadowOf(activity).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val selectedFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        val selectedPickerFactory = pickerFactory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), { requests += it.toList() }, {}, {},
            settingsChanged = { changes++ }, iphoneActionProcessorFactory = selectedFactory,
            iphoneDispatchObserved = { dispatches.incrementAndGet() }, iphoneOpenSettings = launcher ?: { settings += it },
            iphoneDeviceSource = source ?: AndroidIphonePairedDeviceSource(activity),
            iphonePickerProcessorFactory = selectedPickerFactory)
        compose.runOnUiThread { activity.setContentView(page.view); requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
    }
    private fun clickButton() = compose.onNodeWithTag("iphone_choose_action").performClick()
    private fun picker(expectOption: Boolean = true, trigger: Boolean = true) {
        if (trigger) clickButton()
        await { count("iphone-picker-dialog") == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && (if (expectOption)
            compose.onAllNodes(optionMatcher()).fetchSemanticsNodes().size == 1
            else count("iphone-picker-settings") == 1) }
    }
    private fun returnFocus() {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
    }
    private fun chooseOnlyOption() {
        compose.onNode(optionMatcher()).performClick()
        await { count("iphone-picker-dialog") == 0 }
        returnFocus()
    }
    private data class Credentials(val localName: String, val localPassword: String, val localSecurity: ManualHotspotSecurity,
        val lanName: String, val lanPassword: String, val lanSecurity: ManualHotspotSecurity)
    private fun credentials() = Credentials(AirPlayPersistence.loadManualHotspotSsid(app),
        AirPlayPersistence.loadManualHotspotPassphrase(app), AirPlayPersistence.loadManualHotspotSecurity(app),
        AirPlayPersistence.loadExistingWifiSsid(app), AirPlayPersistence.loadExistingWifiPassphrase(app),
        BrowserExistingWifiSettings.loadSecurity(app))
    private fun assertNoSelectedPhone() {
        assertTrue("No synthetic device may be persisted", DiPlayPreferences.phoneAddress(activity).isNullOrBlank())
    }
    private class HoldFirst {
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
    @Test fun pairedDeviceSelectionPersistsWithoutScanningOrChangingTrust() {
        open(); val before = credentials(); picker(); chooseOnlyOption()
        assertTrue("The synthetic selection must persist", DiPlayPreferences.phoneAddress(activity) == address)
        assertTrue("Selecting a phone must not change either network credential set", before == credentials())
        assertTrue("The name is represented on the originating page", page.draft.phoneName == "Synthetic phone")
        assertFalse(adapter.isDiscovering)
        assertEquals(1, changes)
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    @Test fun selectingPhoneUpdatesStateAndPreservesFocusedAction() {
        open()
        val previousTouchMode = activity.window.decorView.isInTouchMode
        try {
            val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("iphone_action_host"))
            compose.runOnUiThread {
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                val composeHost = descendants(host).filterIsInstance<ComposeView>().first()
                assertTrue("Android Compose host must accept focus", composeHost.requestFocusFromTouch())
                assertTrue(composeHost.hasFocus())
            }
            compose.onNodeWithTag("iphone_choose_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            val original = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            picker(); chooseOnlyOption()
            await { compose.onAllNodes(hasTestTag("iphone_selected_status"), useUnmergedTree = true).fetchSemanticsNodes()
                .singleOrNull()?.config?.get(SemanticsProperties.Text)?.any { it.text.contains("Synthetic phone") } == true }
            assertEquals("Updating the selected status must preserve the button node", original,
                compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id)
            val semantics = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().config
            assertEquals(Role.Button, semantics[SemanticsProperties.Role])
            assertTrue("One accessible button must expose both its action and the selected device",
                semantics.contains(SemanticsProperties.Text))
            val accessibleText = semantics[SemanticsProperties.Text].joinToString("") { it.text }
            assertTrue(accessibleText.contains(activity.getString(R.string.choose_iphone)))
            assertEquals("The selected device must be announced once", 1,
                Regex(Regex.escape("Synthetic phone")).findAll(accessibleText).count())
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            assertTrue("The synthetic selection must persist", DiPlayPreferences.phoneAddress(activity) == address)
        } finally {
            compose.runOnUiThread {
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, previousTouchMode))
            }
        }
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun rtlMixedLongNameRemainsInTheSameAccessibleAction() {
        val mixedName = "هاتف أحمد (Desk-01 / 車) · B-2026 " + "اسم".repeat(14)
        val source = IphonePairedDeviceSource {
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, mixedName)))
        }
        val originalConfig = Configuration(app.resources.configuration)
        try {
            open(source = source, fontScale = 1.5f)
            assertEquals(1.5f, activity.resources.configuration.fontScale, 0.01f)
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            val previousTouchMode = activity.window.decorView.isInTouchMode
            try {
            val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("iphone_action_host"))
            compose.runOnUiThread {
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                assertTrue(descendants(host).filterIsInstance<ComposeView>().first().requestFocusFromTouch())
            }
            compose.onNodeWithTag("iphone_choose_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            val originalNode = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            picker(); chooseOnlyOption()
            await { page.draft.phoneName == mixedName }
            val button = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
            assertEquals("Updating the value must retain the focused button", originalNode, button.id)
            assertEquals(Role.Button, button.config[SemanticsProperties.Role])
            assertTrue("The action must remain available to accessibility", button.config.contains(SemanticsActions.OnClick))
            assertNotNull(button.config[SemanticsActions.OnClick].action)
            assertTrue(button.config.contains(SemanticsProperties.Text))
            // Directional isolates are nonprinting; retain all displayed text for assertions.
            val text = button.config[SemanticsProperties.Text].joinToString("") { it.text }
                .replace(Regex("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]"), "")
            assertEquals(1, Regex(Regex.escape(activity.getString(R.string.choose_iphone))).findAll(text).count())
            assertEquals(1, Regex(Regex.escape(mixedName)).findAll(text).count())
            assertTrue("The action must retain a nonempty touch target", button.boundsInWindow.width > 0 &&
                button.boundsInWindow.height >= 48 * activity.resources.displayMetrics.density)
            val status = compose.onAllNodes(hasTestTag("iphone_selected_status"), useUnmergedTree = true)
                .fetchSemanticsNodes().single()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(status.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue("Fixture must exercise wrapped text", layout.lineCount > 1)
            assertFalse("The complete selected value must fit", layout.hasVisualOverflow)
            assertTrue("No value line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
            assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
            assertTrue("Visible value must remain inside the actionable button", status.boundsInWindow.left >= button.boundsInWindow.left &&
                status.boundsInWindow.right <= button.boundsInWindow.right && status.boundsInWindow.top >= button.boundsInWindow.top &&
                status.boundsInWindow.bottom <= button.boundsInWindow.bottom)
            compose.onNodeWithTag("iphone_choose_action").assertIsFocused()
            } finally {
                compose.runOnUiThread {
                    ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                        ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, previousTouchMode))
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(originalConfig, app.resources.displayMetrics)
        }
    }
    @Test fun selectingTheSamePairedPhoneAgainDoesNotDuplicateSave() {
        open(); picker(); chooseOnlyOption()
        assertTrue("The synthetic selection must persist", DiPlayPreferences.phoneAddress(activity) == address)
        assertEquals(1, changes)
        picker(); chooseOnlyOption()
        assertTrue("Repeated choice must retain the selection", DiPlayPreferences.phoneAddress(activity) == address)
        assertEquals("The unchanged selection must not be saved twice", 1, changes)
    }
    @Test fun selectingExistingCarAsIphoneKeepsPriorPolicy() {
        open()
        CarBluetoothPreference.save(activity, address, "Synthetic car")
        picker(); chooseOnlyOption()
        assertTrue("The existing policy must allow the same device", DiPlayPreferences.phoneAddress(activity) == address)
        assertTrue("Phone selection must preserve the existing car selection", CarBluetoothPreference.address(activity) == address)
    }
    @Test fun pickerCancelDoesNotSelectOrLaunchSettings() {
        open(); picker()
        compose.onNodeWithTag("iphone-picker-cancel").performClick()
        await { count("iphone-picker-dialog") == 0 }
        returnFocus()
        assertNoSelectedPhone(); assertTrue(settings.isEmpty()); assertEquals(0, changes)
    }
    @Test fun emptyDeviceListOffersSystemBluetoothSettings() {
        open(); shadowOf(adapter).setBondedDevices(emptySet()); picker(expectOption = false)
        assertEquals(0, compose.onAllNodes(optionMatcher()).fetchSemanticsNodes().size)
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { settings.size == 1 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, settings.single().action)
        assertNoSelectedPhone(); assertEquals(0, changes)
    }
    @Test fun missingSystemSettingsReportsBelowItsButtonAndRetries() =
        assertFailedSystemSettingsLaunch(ActivityNotFoundException())
    @Test fun deniedSystemSettingsReportsBelowItsButtonAndRetries() =
        assertFailedSystemSettingsLaunch(SecurityException())
    private fun assertFailedSystemSettingsLaunch(failure: RuntimeException) {
        val calls = AtomicInteger()
        open(launcher = { intent -> if (calls.incrementAndGet() == 1) throw failure else settings += intent })
        shadowOf(adapter).setBondedDevices(emptySet()); picker(expectOption = false)
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { count("iphone-picker-settings-feedback") == 1 }
        assertEquals(1, count("iphone-picker-dialog")); assertFalse(activity.window.decorView.hasWindowFocus())
        assertEquals(0, count("iphone-action-feedback"))
        val button = compose.onNodeWithTag("iphone-picker-settings").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("iphone-picker-settings-feedback").fetchSemanticsNode().boundsInWindow
        assertTrue("Failure must be below its initiating action", feedback.top >= button.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(R.string.settings_system_settings_unavailable))).fetchSemanticsNodes().size)
        assertNoSelectedPhone(); assertEquals(0, changes); assertEquals(1, calls.get()); assertTrue(settings.isEmpty())
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { calls.get() == 2 && settings.size == 1 && count("iphone-picker-dialog") == 0 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, settings.single().action)
        assertNoSelectedPhone(); assertEquals(0, changes)
    }
    private fun awaitSelectionFailure(message: Int): String {
        val rowTag = compose.onNode(optionMatcher()).fetchSemanticsNode().config[SemanticsProperties.TestTag]
        val id = rowTag.removePrefix("iphone-picker-option:")
        compose.onNodeWithTag(rowTag).performClick()
        val feedbackTag = "iphone-picker-option-feedback:$id"
        await { count(feedbackTag) == 1 }
        assertEquals(1, count("iphone-picker-dialog")); assertFalse(activity.window.decorView.hasWindowFocus())
        assertEquals(0, count("iphone-action-feedback"))
        val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode().boundsInWindow
        assertTrue("Failure must be below its initiating device", feedback.top >= row.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(message))).fetchSemanticsNodes().size)
        return rowTag
    }
    private fun retrySelection(rowTag: String) {
        compose.onNodeWithTag(rowTag).performClick()
        await { count("iphone-picker-dialog") == 0 }
        returnFocus()
    }
    @Test fun unreadableSnapshotReportsAccessFailureInsteadOfEmptyList() {
        open()
        val unreadable = Mockito.mock(BluetoothDevice::class.java)
        Mockito.`when`(unreadable.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        Mockito.`when`(unreadable.address).thenThrow(SecurityException())
        Mockito.`when`(unreadable.name).thenReturn("Synthetic phone")
        shadowOf(adapter).setBondedDevices(setOf(unreadable))
        clickButton()
        await { count("iphone-action-feedback") == 1 }
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_iphone_bluetooth_access_unavailable))).fetchSemanticsNodes().size == 1 }
        assertEquals(0, count("iphone-picker-dialog")); assertNoSelectedPhone()
        assertFalse(adapter.isDiscovering); assertEquals(0, changes)
    }
    @Test fun revocationAfterSnapshotReportsAtOriginatingRowAndRetries() {
        open(); picker()
        shadowOf(activity).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val row = awaitSelectionFailure(R.string.settings_iphone_bluetooth_permission)
        assertNoSelectedPhone(); assertEquals(0, changes)
        shadowOf(activity).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        retrySelection(row)
        assertTrue(DiPlayPreferences.phoneAddress(activity) == address); assertEquals(1, changes)
    }
    @Test fun getterFailureDuringSelectionIsNotMisreportedAsUnpaired() {
        open()
        val changing = Mockito.mock(BluetoothDevice::class.java)
        Mockito.`when`(changing.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        Mockito.`when`(changing.address).thenReturn(address).thenThrow(SecurityException()).thenReturn(address)
        Mockito.`when`(changing.name).thenReturn("Synthetic phone")
        shadowOf(adapter).setBondedDevices(setOf(changing))
        picker(); val row = awaitSelectionFailure(R.string.settings_iphone_bluetooth_access_unavailable)
        assertNoSelectedPhone(); assertEquals(0, changes)
        retrySelection(row)
        assertTrue(DiPlayPreferences.phoneAddress(activity) == address); assertEquals(1, changes)
    }
    @Test fun nameReadFailurePreservesPriorIdentityAndTrustThenRetryCanSelect() {
        val previousAddress = "02:00:00:00:00:72"
        val fingerprint = "a".repeat(64)
        DiPlayPreferences.savePhone(app, previousAddress, "Synthetic previous phone")
        val trust = AirPlayDeviceTrustStore(app)
        trust.remember(fingerprint)
        try {
            open()
            val beforeCredentials = credentials()
            val changing = Mockito.mock(BluetoothDevice::class.java)
            Mockito.`when`(changing.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
            Mockito.`when`(changing.address).thenReturn(address)
            Mockito.`when`(changing.name).thenReturn("Synthetic phone").thenThrow(SecurityException())
                .thenReturn("Synthetic phone")
            shadowOf(adapter).setBondedDevices(setOf(changing))
            picker(); val row = awaitSelectionFailure(R.string.settings_iphone_bluetooth_access_unavailable)
            assertTrue("A failed name read must preserve the previously selected address",
                DiPlayPreferences.phoneAddress(activity) == previousAddress && page.draft.phoneAddress == previousAddress)
            assertTrue("A failed name read must preserve the previously selected name",
                DiPlayPreferences.phoneName(activity) == "Synthetic previous phone" && page.draft.phoneName == "Synthetic previous phone")
            assertTrue("A failed name read must preserve the pre-existing trust", trust.contains(fingerprint))
            assertTrue("A failed name read must preserve both credential sets", credentials() == beforeCredentials)
            assertEquals(0, changes)
            retrySelection(row)
            assertTrue("Retry after the getter recovers must select the new paired phone",
                DiPlayPreferences.phoneAddress(activity) == address && page.draft.phoneAddress == address)
            assertTrue("Retry must not alter existing trust", trust.contains(fingerprint))
            assertTrue("Retry must not alter either credential set", credentials() == beforeCredentials)
            assertEquals(1, changes)
        } finally { trust.forgetAll() }
    }
    @Test fun unpairedDeviceAfterSnapshotCannotBeSelected() {
        open(); picker()
        shadowOf(phone).setBondState(BluetoothDevice.BOND_NONE)
        shadowOf(adapter).setBondedDevices(emptySet())
        val row = awaitSelectionFailure(R.string.settings_iphone_bluetooth_not_paired)
        assertNoSelectedPhone(); assertEquals(0, changes)
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(phone))
        retrySelection(row)
        assertTrue(DiPlayPreferences.phoneAddress(activity) == address); assertEquals(1, changes)
    }
    @Test fun bluetoothDisabledAfterSnapshotCannotBeSelected() {
        open(); picker()
        shadowOf(adapter).setEnabled(false)
        val row = awaitSelectionFailure(R.string.settings_iphone_bluetooth_enable)
        assertNoSelectedPhone(); assertEquals(0, changes)
        shadowOf(adapter).setEnabled(true)
        retrySelection(row)
        assertTrue(DiPlayPreferences.phoneAddress(activity) == address); assertEquals(1, changes)
    }
    @Test fun firstPermissionDenialRequestsOnlyBluetoothConnect() {
        open(granted = false); clickButton()
        await { requests.size == 1 }
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), requests.single())
        assertFalse("The callback-free fallback cannot record a completed request",
            activity.getSharedPreferences("tiplay_permission_requests", 0)
                .getBoolean(Manifest.permission.BLUETOOTH_CONNECT, false))
        compose.onNodeWithTag("iphone-picker-dialog").assertDoesNotExist()
        assertTrue(settings.isEmpty()); assertNoSelectedPhone()
    }
    @Test fun permanentPermissionDenialOpensApplicationSettings() {
        open(granted = false)
        activity.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.BLUETOOTH_CONNECT, true).commit()
        shadowOf(activity.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT, false)
        clickButton(); await { settings.size == 1 }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.single().action)
        assertTrue(requests.isEmpty()); assertNoSelectedPhone()
    }
    @Test fun duplicateButtonClickWhileFirstIsPendingCreatesOnePicker() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            clickButton(); await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            clickButton(); assertEquals(1, dispatches.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            picker(trigger = false); chooseOnlyOption()
            assertTrue("The single picker may select the synthetic device", DiPlayPreferences.phoneAddress(activity) == address)
            assertEquals(1, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun oldWindowGateCannotAffectSelectionMadeFromAnotherResumedWindow() {
        val gate = HoldFirst(); open(factory = gate::create)
        var second: ActivityController<ComponentActivity>? = null
        var secondPage: BrowserMainSettingsMenu? = null
        try {
            val firstNode = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            clickButton(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            // Losing focus retires the in-flight binding and replaces the first
            // window's semantics node. Capture its new identity before adding
            // the second root; the pre-focus-loss id is no longer an owner key.
            await { !activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 &&
                compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id != firstNode }
            val retiredWindowNode = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode().id
            val next = Robolectric.buildActivity(ComponentActivity::class.java)
            second = next
            val secondHost = next.get()
            secondHost.setTheme(R.style.Theme_TiPlayNative)
            next.setup().visible()
            shadowOf(secondHost).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            val created = BrowserMainSettingsMenu(secondHost, BrowserConnectionDraft.load(secondHost), {}, {}, {})
            secondPage = created
            compose.runOnUiThread { secondHost.setContentView(created.view); next.windowFocusChanged(true) }
            await { secondHost.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 2 }
            val otherNode = compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes()
                .single { it.id != retiredWindowNode }.id
            val secondAction = SemanticsMatcher("second window action") { it.id == otherNode }
            compose.onNode(secondAction).performClick()
            await { count("iphone-picker-dialog") == 1 }
            val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
            compose.runOnUiThread {
                next.windowFocusChanged(false)
                val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
            await { decor.hasWindowFocus() && compose.onAllNodes(optionMatcher()).fetchSemanticsNodes().size == 1 }
            compose.onNode(optionMatcher()).performClick()
            await { count("iphone-picker-dialog") == 0 && DiPlayPreferences.phoneAddress(app) == address }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals("The first window's stale event must not open a picker", 0, count("iphone-picker-dialog"))
            assertTrue("The other window's selection must remain intact", DiPlayPreferences.phoneAddress(app) == address)
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread {
                secondPage?.dispose()
                second?.let { if (!it.get().isDestroyed) it.pause().stop().destroy() }
            }
        }
    }
    private fun reentrantSelectionDoesNotCommit(kind: String) {
        val reads = AtomicInteger()
        var replacement: BrowserMainSettingsMenu? = null
        val source = IphonePairedDeviceSource {
            if (reads.incrementAndGet() == 2) {
                when (kind) {
                    "hide" -> page.view.visibility = View.GONE
                    "dispose" -> page.dispose()
                    "replace" -> {
                        val old = page
                        old.dispose()
                        val newPage = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
                        replacement = newPage
                        activity.setContentView(newPage.view)
                    }
                }
            }
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone")))
        }
        open(source = source)
        val originalPage = page
        val before = originalPage.draft.copy()
        val beforeCredentials = credentials()
        try {
            picker()
            compose.onNode(optionMatcher()).performClick()
            await { reads.get() >= 2 }
            // Completion of the actual synchronous callback is a positive barrier;
            // no captured/cancelled Compose node is invoked after disposal.
            await { ShadowDialog.getShownDialogs().none { it.isShowing } }
            assertTrue("Reentrant owner loss must not mutate the original draft", originalPage.draft == before)
            assertNoSelectedPhone()
            assertTrue("Reentrant owner loss must not mutate either credential set", credentials() == beforeCredentials)
            assertEquals(0, changes)
            if (kind == "replace") {
                val next = requireNotNull(replacement)
                assertTrue("A stale result must not mutate the new page", next.draft == before)
            }
        } finally { replacement?.dispose() }
    }
    @Test fun reentrantHideDuringSelectionCannotCommit() = reentrantSelectionDoesNotCommit("hide")
    @Test fun reentrantDisposeDuringSelectionCannotCommit() = reentrantSelectionDoesNotCommit("dispose")
    @Test fun reentrantPageReplacementDuringSelectionCannotCommit() = reentrantSelectionDoesNotCommit("replace")
    private fun reentrantOpenDoesNotCommit(kind: String) {
        val reads = AtomicInteger()
        var replacement: BrowserMainSettingsMenu? = null
        val source = IphonePairedDeviceSource {
            if (reads.incrementAndGet() == 1) {
                when (kind) {
                    "hide" -> page.view.visibility = View.GONE
                    "dispose" -> page.dispose()
                    "replace" -> {
                        page.dispose()
                        val newPage = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
                        replacement = newPage
                        activity.setContentView(newPage.view)
                    }
                }
            }
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone")))
        }
        open(source = source)
        val originalPage = page
        val before = originalPage.draft.copy()
        val beforeCredentials = credentials()
        try {
            clickButton()
            await { reads.get() == 1 }
            compose.waitForIdle()
            assertEquals("Snapshot return must not open a picker on a retired page", 0, count("iphone-picker-dialog"))
            assertTrue("Snapshot return must not mutate the original draft", originalPage.draft == before)
            assertNoSelectedPhone()
            assertTrue("Snapshot return must not alter the credential sets", credentials() == beforeCredentials)
            assertEquals(0, changes)
            replacement?.let { assertTrue("The replacement draft must stay unchanged", it.draft == before) }
        } finally { replacement?.dispose() }
    }
    @Test fun reentrantHideDuringSnapshotCannotOpenPicker() = reentrantOpenDoesNotCommit("hide")
    @Test fun reentrantDisposeDuringSnapshotCannotOpenPicker() = reentrantOpenDoesNotCommit("dispose")
    @Test fun reentrantPageReplacementDuringSnapshotCannotOpenPicker() = reentrantOpenDoesNotCommit("replace")
    @Test fun reentrantSelectionChangeDuringValidationCannotOverwriteTheNewChoice() {
        val reads = AtomicInteger()
        val replacementAddress = "02:00:00:00:00:72"
        val source = IphonePairedDeviceSource {
            if (reads.incrementAndGet() == 2) {
                page.draft.phoneAddress = replacementAddress
                page.draft.phoneName = "Synthetic replacement"
                page.refresh()
            }
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone")))
        }
        open(source = source)
        val beforeCredentials = credentials()
        picker()
        compose.onNode(optionMatcher()).performClick()
        await { reads.get() >= 2 && ShadowDialog.getShownDialogs().none { it.isShowing } }
        compose.waitForIdle()
        assertTrue("The stale selection must not overwrite the newer draft",
            page.draft.phoneAddress == replacementAddress && page.draft.phoneName == "Synthetic replacement")
        assertNoSelectedPhone()
        assertTrue("The stale selection must not change either credential set", credentials() == beforeCredentials)
        assertEquals(0, changes)
    }
    @Test fun observedSelectionAbaDuringValidationRetiresTheOldChoice() {
        val originalAddress = "02:00:00:00:00:72"
        val transientAddress = "02:00:00:00:00:73"
        DiPlayPreferences.savePhone(app, originalAddress, "Synthetic previous phone")
        val reads = AtomicInteger()
        val source = IphonePairedDeviceSource {
            if (reads.incrementAndGet() == 2) {
                page.draft.phoneAddress = transientAddress
                page.draft.phoneName = "Synthetic transient phone"
                page.refresh()
                page.draft.phoneAddress = originalAddress
                page.draft.phoneName = "Synthetic previous phone"
                page.refresh()
            }
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone")))
        }
        open(source = source)
        val beforeCredentials = credentials()
        picker()
        compose.onNode(optionMatcher()).performClick()
        await { reads.get() >= 2 && ShadowDialog.getShownDialogs().none { it.isShowing } }
        compose.waitForIdle()
        assertTrue("A visibly observed A-to-B-to-A change must retire the old choice",
            page.draft.phoneAddress == originalAddress && DiPlayPreferences.phoneAddress(activity) == originalAddress)
        assertTrue("The retired choice must not change either credential set", credentials() == beforeCredentials)
        assertEquals(0, changes)
    }
    @Test fun failureReturningAfterPageHideDoesNotLeakFeedbackIntoNextVisit() {
        val reads = AtomicInteger()
        val source = IphonePairedDeviceSource {
            if (reads.incrementAndGet() == 1) {
                page.view.visibility = View.GONE
                IphoneDeviceRead.PermissionMissing
            } else IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone")))
        }
        open(source = source)
        clickButton()
        await { reads.get() == 1 }
        compose.waitForIdle()
        assertEquals(0, count("iphone-picker-dialog"))
        compose.runOnUiThread { page.view.visibility = View.VISIBLE; requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
        assertEquals("An old failure must not appear during the new visit", 0, count("iphone-action-feedback"))
        picker(); chooseOnlyOption()
        assertTrue("A new visit must still be able to choose", DiPlayPreferences.phoneAddress(activity) == address)
    }
    @Test fun hidingPageClosesPickerAndNewPageActionWorks() {
        open(); picker()
        compose.runOnUiThread { page.view.visibility = View.GONE }
        await { ShadowDialog.getShownDialogs().none { it.isShowing } }
        assertNoSelectedPhone()
        compose.runOnUiThread { page.view.visibility = View.VISIBLE; requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
        picker(); chooseOnlyOption()
        assertTrue("New picker may select the synthetic device", DiPlayPreferences.phoneAddress(activity) == address)
    }
    private fun hiddenOriginRetiresPendingChoice(kind: String) {
        val gate = HoldFirst()
        open(pickerFactory = gate::create)
        val saved = DiPlayPreferences.phoneAddress(activity)
        val network = credentials()
        try {
            picker()
            compose.onNode(optionMatcher()).performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread {
                if (kind == "usb") page.transportSelected(false)
                else { BrowserCarPlaySettings.setDisabled(activity, true); page.refresh() }
            }
            await { count("iphone-picker-dialog") == 0 }
            assertEquals("Hiding the origin must preserve the saved choice", saved, DiPlayPreferences.phoneAddress(activity))
            assertEquals("Hiding the origin must not save the pending selection", 0, changes)
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertEquals(saved, DiPlayPreferences.phoneAddress(activity))
            assertTrue("An old selection must not alter network credentials", network == credentials())
            assertEquals(0, changes)

            compose.runOnUiThread {
                if (kind == "usb") page.transportSelected(true)
                else { BrowserCarPlaySettings.setDisabled(activity, false); page.refresh() }
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
            picker(); chooseOnlyOption()
            assertTrue("A new visible picker must be able to save a choice", DiPlayPreferences.phoneAddress(activity) == address)
            assertEquals(1, changes)
        } finally {
            gate.release.complete(Unit)
            BrowserCarPlaySettings.setDisabled(activity, false)
        }
    }
    @Test fun switchingToUsbRetiresTheOpenIphonePicker() = hiddenOriginRetiresPendingChoice("usb")
    @Test fun disablingCarPlayRetiresTheOpenIphonePicker() = hiddenOriginRetiresPendingChoice("disabled")
    @Test fun destroyedHostRejectsQueuedOldButton() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            clickButton(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().stop().destroy() }
            assertTrue(activity.isDestroyed)
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertTrue("Destroyed host must not open an app picker", ShadowDialog.getShownDialogs().none { it.isShowing })
            assertNoSelectedPhone(); assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun queuedOldButtonCannotOpenPickerAfterPauseAndResume() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            clickButton(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().resume(); requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertEquals(0, count("iphone-picker-dialog")); assertNoSelectedPhone()
            picker(); chooseOnlyOption()
            assertTrue("A new action may select the synthetic device", DiPlayPreferences.phoneAddress(activity) == address)
        } finally { gate.release.complete(Unit) }
    }
}
