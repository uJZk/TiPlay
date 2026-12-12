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
class BrowserIphonePickerFeedbackOwnershipIntegrationTest {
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
    private fun failedSelectionStaysBelowItsOwnRow(failure: IphoneDeviceRead, expectedMessage: Int) {
        val previous = "02:00:00:00:00:72"
        DiPlayPreferences.savePhone(app, previous, "Synthetic previous phone")
        val current = java.util.concurrent.atomic.AtomicReference<IphoneDeviceRead>(
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
        open(source = IphonePairedDeviceSource { current.get() })
        val before = credentials()
        picker()
        val row = compose.onNode(optionMatcher()).fetchSemanticsNode()
        val tag = row.config[SemanticsProperties.TestTag]
        val id = tag.removePrefix("iphone-picker-option:")
        val feedbackTag = "iphone-picker-option-feedback:$id"
        current.set(failure)
        compose.onNode(optionMatcher()).performClick()
        await { count(feedbackTag) == 1 }
        assertEquals(1, count("iphone-picker-dialog"))
        assertEquals(0, count("iphone-action-feedback"))
        val item = compose.onNodeWithTag(tag).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode()
        assertTrue("Failure must be below the row that triggered it", feedback.boundsInWindow.top >= item.boundsInWindow.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(expectedMessage))).fetchSemanticsNodes().size)
        assertTrue(DiPlayPreferences.phoneAddress(activity) == previous && page.draft.phoneAddress == previous)
        assertTrue(before == credentials()); assertEquals(0, changes); assertTrue(settings.isEmpty())
        current.set(IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
        compose.onNodeWithTag(tag).performClick()
        await { count("iphone-picker-dialog") == 0 }
        returnFocus()
        assertTrue(DiPlayPreferences.phoneAddress(activity) == address && page.draft.phoneAddress == address)
        assertTrue(before == credentials()); assertEquals(1, changes)
    }
    @Test fun permissionRevokedAfterOpenShowsOnRowAndCanRetry() =
        failedSelectionStaysBelowItsOwnRow(IphoneDeviceRead.PermissionMissing, R.string.settings_iphone_bluetooth_permission)
    @Test fun adapterOffAfterOpenShowsOnRowAndCanRetry() =
        failedSelectionStaysBelowItsOwnRow(IphoneDeviceRead.BluetoothOff, R.string.settings_iphone_bluetooth_enable)
    @Test fun unavailableAfterOpenShowsOnRowAndCanRetry() =
        failedSelectionStaysBelowItsOwnRow(IphoneDeviceRead.Unavailable, R.string.settings_iphone_bluetooth_access_unavailable)
    @Test fun unpairedAfterOpenShowsOnRowAndCanRetry() =
        failedSelectionStaysBelowItsOwnRow(IphoneDeviceRead.Ready(emptyList()), R.string.settings_iphone_bluetooth_not_paired)

    @Test fun rowFeedbackDismissKeepsDialogAndAllowsRetry() {
        val current = java.util.concurrent.atomic.AtomicReference<IphoneDeviceRead>(
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
        open(source = IphonePairedDeviceSource { current.get() })
        val before = credentials()
        picker()
        current.set(IphoneDeviceRead.Unavailable)
        compose.onNode(optionMatcher()).performClick()
        val rowTag = compose.onNode(optionMatcher()).fetchSemanticsNode().config[SemanticsProperties.TestTag]
        val feedbackTag = "iphone-picker-option-feedback:" + rowTag.removePrefix("iphone-picker-option:")
        await { count(feedbackTag) == 1 }
        compose.onNode(hasText(activity.getString(R.string.close))).performClick()
        await { count(feedbackTag) == 0 }
        assertEquals(1, count("iphone-picker-dialog")); assertNoSelectedPhone(); assertEquals(0, changes)
        compose.onNode(optionMatcher()).performClick()
        await { count(feedbackTag) == 1 }
        compose.onNode(hasText(activity.getString(R.string.close))).performClick()
        await { count(feedbackTag) == 0 }
        current.set(IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
        compose.onNode(optionMatcher()).performClick()
        await { count("iphone-picker-dialog") == 0 }
        returnFocus()
        assertEquals(address, DiPlayPreferences.phoneAddress(activity))
        assertEquals(1, changes); assertEquals(before, credentials())
    }

    private fun failedSettingsLaunchStaysBelowItsOwnButton(failure: RuntimeException) {
        val calls = AtomicInteger()
        open(launcher = { intent -> if (calls.incrementAndGet() == 1) throw failure else settings += intent })
        picker()
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { count("iphone-picker-settings-feedback") == 1 }
        assertEquals(1, count("iphone-picker-dialog")); assertEquals(0, count("iphone-action-feedback"))
        val action = compose.onNodeWithTag("iphone-picker-settings").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("iphone-picker-settings-feedback").fetchSemanticsNode()
        assertTrue("Launch failure must be below its actual button", feedback.boundsInWindow.top >= action.boundsInWindow.bottom)
        assertEquals(1, compose.onAllNodes(hasText(activity.getString(R.string.settings_system_settings_unavailable))).fetchSemanticsNodes().size)
        assertEquals(1, calls.get()); assertTrue(settings.isEmpty()); assertNoSelectedPhone(); assertEquals(0, changes)
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { calls.get() == 2 && settings.size == 1 && count("iphone-picker-dialog") == 0 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, settings.single().action)
        assertNoSelectedPhone(); assertEquals(0, changes)
    }
    @Test fun missingSettingsShowsBelowButtonAndRetries() = failedSettingsLaunchStaysBelowItsOwnButton(ActivityNotFoundException())
    @Test fun deniedSettingsShowsBelowButtonAndRetries() = failedSettingsLaunchStaysBelowItsOwnButton(SecurityException())
    private class HoldSecond {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        private val received = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (received.incrementAndGet() == 2) return withContext(NonCancellable) {
                        entered.complete(Unit); release.await()
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }
    private fun retryEventCannotOutliveDialog(kind: String) {
        val gate = HoldSecond()
        val current = java.util.concurrent.atomic.AtomicReference<IphoneDeviceRead>(
            IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
        open(source = IphonePairedDeviceSource { current.get() }, pickerFactory = gate::create)
        try {
            picker()
            val rowTag = compose.onNode(optionMatcher()).fetchSemanticsNode().config[SemanticsProperties.TestTag]
            val id = rowTag.removePrefix("iphone-picker-option:")
            current.set(IphoneDeviceRead.Unavailable)
            compose.onNodeWithTag(rowTag).performClick()
            await { count("iphone-picker-option-feedback:$id") == 1 && gate.processed.get() == 1 }
            current.set(IphoneDeviceRead.Ready(listOf(IphonePairedDevice(address, "Synthetic phone"))))
            compose.onNodeWithTag(rowTag).performClick()
            await { gate.entered.isCompleted }
            if (kind == "cancel") compose.onNodeWithTag("iphone-picker-cancel").performClick()
            else compose.runOnUiThread { page.view.visibility = View.GONE }
            await { count("iphone-picker-dialog") == 0 }
            gate.release.complete(Unit)
            await { gate.processed.get() == 2 }
            assertNoSelectedPhone(); assertEquals(0, changes); assertTrue(settings.isEmpty())
            if (kind == "hide") compose.runOnUiThread { page.view.visibility = View.VISIBLE }
            returnFocus(); picker(); chooseOnlyOption()
            assertTrue(DiPlayPreferences.phoneAddress(activity) == address); assertEquals(1, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun retryCannotOutliveCancelledDialog() = retryEventCannotOutliveDialog("cancel")
    @Test fun retryCannotOutliveHiddenPage() = retryEventCannotOutliveDialog("hide")
}
