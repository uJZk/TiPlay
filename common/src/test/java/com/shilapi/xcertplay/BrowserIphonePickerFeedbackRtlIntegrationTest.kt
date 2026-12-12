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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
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
class BrowserIphonePickerFeedbackRtlIntegrationTest {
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
    private fun assertCompleteText(text: String) {
        val node = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
        val layout = layouts.single()
        assertEquals(text, layout.layoutInput.text.text)
        assertTrue(layout.size.width > 0 && layout.size.height > 0)
        assertFalse("Text must fit its assigned bounds", layout.hasVisualOverflow)
        assertTrue("No line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
    }
    @Suppress("DEPRECATION")
    private fun withLargeRtl(block: () -> Unit) {
        val resources = app.resources
        val previous = Configuration(resources.configuration)
        val metrics = resources.displayMetrics
        val previousScale = metrics.scaledDensity
        try {
            resources.updateConfiguration(Configuration(previous).apply { fontScale = 1.5f }, metrics)
            metrics.scaledDensity = metrics.density * 1.5f
            assertEquals(View.LAYOUT_DIRECTION_RTL, resources.configuration.layoutDirection)
            assertEquals(1.5f, resources.configuration.fontScale, 0.001f)
            block()
        } finally {
            resources.updateConfiguration(previous, metrics)
            metrics.scaledDensity = previousScale
        }
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun deviceFailureInRtlRemainsReadableAndDialogActionsReachable() = withLargeRtl {
        val longLabel = "هاتف أحمد (Desk-01 / 車) · B-2026 " + "اسم".repeat(14)
        val devices = (1..8).map { i ->
            IphonePairedDevice("02:00:00:00:00:%02X".format(i), if (i == 8) longLabel else "جهاز تجريبي $i")
        }
        val current = java.util.concurrent.atomic.AtomicReference<IphoneDeviceRead>(IphoneDeviceRead.Ready(devices))
        open(source = IphonePairedDeviceSource { current.get() }, fontScale = 1.5f)
        val before = credentials()
        picker(expectOption = false)
        await { compose.onAllNodes(optionMatcher()).fetchSemanticsNodes().size == devices.size }
        val rowNode = compose.onAllNodes(optionMatcher()).fetchSemanticsNodes().last()
        val rowTag = rowNode.config[SemanticsProperties.TestTag]
        compose.onNodeWithTag(rowTag).performScrollTo().assertIsDisplayed()
        assertEquals(Role.RadioButton, compose.onNodeWithTag(rowTag).fetchSemanticsNode().config[SemanticsProperties.Role])
        val label = "$longLabel · ${devices.last().address.takeLast(5)}"
        assertCompleteText(label)
        current.set(IphoneDeviceRead.Unavailable)
        compose.onNodeWithTag(rowTag).performClick()
        val id = rowTag.removePrefix("iphone-picker-option:")
        val feedbackTag = "iphone-picker-option-feedback:$id"
        await { count(feedbackTag) == 1 }
        compose.onNodeWithTag(feedbackTag).performScrollTo().assertIsDisplayed()
        val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode().boundsInWindow
        assertTrue(feedback.top >= row.bottom)
        assertCompleteText(activity.getString(R.string.settings_iphone_bluetooth_access_unavailable))
        for (tag in listOf("iphone-picker-settings", "iphone-picker-cancel"))
            compose.onNodeWithTag(tag).assertIsDisplayed()
        assertNoSelectedPhone(); assertEquals(0, changes); assertTrue(before == credentials())
        compose.onNodeWithTag("iphone-picker-cancel").performClick()
        await { count("iphone-picker-dialog") == 0 }
        assertNoSelectedPhone(); assertTrue(settings.isEmpty()); assertEquals(0, changes)
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun systemSettingsFailureInRtlKeepsFeedbackAndActionsReachable() = withLargeRtl {
        val calls = AtomicInteger()
        open(launcher = { intent -> if (calls.incrementAndGet() == 1) throw ActivityNotFoundException() else settings += intent }, fontScale = 1.5f)
        val before = credentials()
        shadowOf(adapter).setBondedDevices(emptySet()); picker(expectOption = false)
        compose.onNodeWithTag("iphone-picker-settings").assertIsDisplayed().performClick()
        await { count("iphone-picker-settings-feedback") == 1 }
        val action = compose.onNodeWithTag("iphone-picker-settings").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("iphone-picker-settings-feedback").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertTrue(feedback.top >= action.bottom)
        assertCompleteText(activity.getString(R.string.settings_system_settings_unavailable))
        compose.onNodeWithTag("iphone-picker-cancel").assertIsDisplayed()
        assertNoSelectedPhone(); assertEquals(0, changes); assertTrue(settings.isEmpty()); assertTrue(before == credentials())
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { calls.get() == 2 && settings.size == 1 && count("iphone-picker-dialog") == 0 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, settings.single().action)
        assertNoSelectedPhone(); assertEquals(0, changes)
    }
}
