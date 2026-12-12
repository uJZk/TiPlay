package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** All device and configuration values are synthetic; no real Bluetooth is accessed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserIphoneBluetoothSettingsActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private val activity: Activity get() = requireNotNull(controller).get()
    private lateinit var page: BrowserMainSettingsMenu
    private val adapter get() = activity.getSystemService(BluetoothManager::class.java).adapter
    private val launches = CopyOnWriteArrayList<Intent>()
    private val dispatches = AtomicInteger()
    private var changes = 0
    private var oldEnabled = false
    private var oldDevices: Set<BluetoothDevice> = emptySet()
    private val address = "02:00:00:00:00:71"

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
                val bluetooth = c.get().getSystemService(BluetoothManager::class.java).adapter
                shadowOf(bluetooth).setBondedDevices(oldDevices)
                shadowOf(bluetooth).setEnabled(oldEnabled)
            }
        }
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); condition()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun textCount(resource: Int) = compose.onAllNodes(hasText(activity.getString(resource))).fetchSemanticsNodes().size
    private fun open(bluetoothOn: Boolean = false,
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        launcher: ((Intent) -> Unit)? = null) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        shadowOf(activity).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        oldEnabled = adapter.isEnabled
        oldDevices = adapter.bondedDevices.toSet()
        val device = adapter.getRemoteDevice(address)
        shadowOf(device).setName("Synthetic phone")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(device))
        shadowOf(adapter).setEnabled(bluetoothOn)
        val actualFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            settingsChanged = { changes++ }, iphoneOpenSettings = launcher ?: { launches += it },
            iphoneBluetoothSettingsProcessorFactory = actualFactory,
            iphoneBluetoothSettingsDispatchObserved = { dispatches.incrementAndGet() })
        compose.runOnUiThread { activity.setContentView(page.view); requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
    }
    private fun showOffFeedback() {
        compose.onNodeWithTag("iphone_choose_action").performClick()
        await { count("iphone-action-feedback") == 1 && textCount(R.string.settings_iphone_bluetooth_enable) == 1 &&
            count("iphone-bluetooth-settings-action") == 1 }
    }
    private val option = SemanticsMatcher("one synthetic device option") { node ->
        node.config.contains(SemanticsProperties.TestTag) && node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
    }
    private fun openPicker() {
        val existing = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.onNodeWithTag("iphone_choose_action").performClick()
        await { count("iphone-picker-dialog") == 1 &&
            ShadowDialog.getShownDialogs().count { it.isShowing && it !in existing } == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in existing }.window).decorView
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && compose.onAllNodes(option).fetchSemanticsNodes().size == 1 }
    }
    private fun assertOffFeedbackGeometry() {
        val origin = compose.onNodeWithTag("iphone_choose_action").fetchSemanticsNode()
        val status = compose.onNodeWithTag("iphone-action-feedback").fetchSemanticsNode()
        val settings = compose.onNodeWithTag("iphone-bluetooth-settings-action").fetchSemanticsNode()
        assertTrue("Bluetooth-off feedback must be below the original action", status.boundsInWindow.top >= origin.boundsInWindow.bottom)
        assertTrue("The corrective action must be below its related feedback", settings.boundsInWindow.top >= status.boundsInWindow.bottom)
        assertEquals(Role.Button, settings.config[SemanticsProperties.Role])
        assertNotNull(settings.config[SemanticsActions.OnClick].action)
        assertTrue("The corrective action must retain the minimum touch target", settings.size.height >=
            (48 * activity.resources.displayMetrics.density).toInt())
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
    @Test fun bluetoothOffProvidesLocalStatusAndOneTapSystemSettings() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
        await { launches.size == 1 }
        assertEquals("The visible corrective action must dispatch once", 1, dispatches.get())
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
        assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank())
        assertEquals(0, changes)
    }
    @Test fun actualBluetoothBroadcastClearsStaleOffFeedbackWithoutManualRefresh() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.runOnUiThread {
            shadowOf(adapter).setEnabled(true)
            // Extras are deliberately omitted: the watcher must re-read actual adapter state.
            activity.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
        }
        await { count("iphone-action-feedback") == 0 && count("iphone-bluetooth-settings-action") == 0 }
        assertTrue("A status broadcast must not launch system settings", launches.isEmpty())
        assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank()); assertEquals(0, changes)
    }
    @Test fun dismissingOffFeedbackAlsoRemovesItsCorrectiveAction() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.onNodeWithTag("iphone-action-feedback-dismiss").performClick()
        await { count("iphone-action-feedback") == 0 && count("iphone-bluetooth-settings-action") == 0 }
        assertTrue(launches.isEmpty()); assertEquals(0, changes)
    }
    @Test fun hidingAndRestoringPageCannotLeaveAnOrphanedCorrectiveAction() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.runOnUiThread { page.view.visibility = View.GONE }
        await { !page.view.isShown }
        compose.runOnUiThread { page.view.visibility = View.VISIBLE; requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
        compose.waitForIdle()
        assertEquals("The off explanation and its corrective action must retire or return together",
            count("iphone-action-feedback") == 1, count("iphone-bluetooth-settings-action") == 1)
        assertTrue(launches.isEmpty()); assertEquals(0, changes)
    }
    @Test fun turningBluetoothOnWhilePageHiddenCannotResurrectAnOffAction() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.runOnUiThread {
            page.view.visibility = View.GONE
            shadowOf(adapter).setEnabled(true)
            activity.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
            page.view.visibility = View.VISIBLE
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 &&
            count("iphone-action-feedback") == 0 && count("iphone-bluetooth-settings-action") == 0 }
        assertTrue(launches.isEmpty()); assertEquals(0, changes)
    }
    @Test fun pauseResumeWithBluetoothStillOffKeepsExplanationAndActionConsistent() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            requireNotNull(controller).pause()
            requireNotNull(controller).resume()
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
        compose.waitForIdle()
        assertEquals("Resume must not leave the corrective action without its explanation",
            count("iphone-action-feedback") == 1, count("iphone-bluetooth-settings-action") == 1)
        if (count("iphone-bluetooth-settings-action") == 0) showOffFeedback()
        assertOffFeedbackGeometry()
        compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
        await { launches.size == 1 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
    }
    @Test fun usbRoundTripDoesNotLeaveAnUnexplainedCorrectiveAction() {
        open(); showOffFeedback(); assertOffFeedbackGeometry()
        compose.runOnUiThread { page.transportSelected(false) }
        await { !requireNotNull(page.view.findViewWithTag<View>("iphone_action_host")).isShown }
        compose.runOnUiThread { page.transportSelected(true); requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
        compose.waitForIdle()
        assertEquals("Returning to wireless must not expose an action without its explanation",
            count("iphone-action-feedback") == 1, count("iphone-bluetooth-settings-action") == 1)
        assertTrue(launches.isEmpty()); assertEquals(0, changes)
    }
    @Test fun bluetoothTurnsOffInPickerReportsBelowSelectedRowAndOffersDialogSettings() {
        open(bluetoothOn = true); openPicker()
        val rowTag = compose.onNode(option).fetchSemanticsNode().config[SemanticsProperties.TestTag]
        val id = rowTag.removePrefix("iphone-picker-option:")
        shadowOf(adapter).setEnabled(false)
        compose.onNodeWithTag(rowTag).performClick()
        await { count("iphone-picker-option-feedback:$id") == 1 }
        assertEquals(1, count("iphone-picker-dialog"))
        assertFalse(activity.window.decorView.hasWindowFocus())
        assertEquals(0, count("iphone-action-feedback"))
        val phone = ReflectionHelpers.getField<A2uiIphoneActionView>(page, "phone")
        val settingsHost = ReflectionHelpers.getField<A2uiLocalActionButtonView>(phone, "settingsAction").view
        assertFalse(phone.bluetoothSettingsOffered)
        assertEquals(View.GONE, settingsHost.visibility)
        assertFalse(settingsHost.isShown)
        val hiddenNodes = compose.onAllNodes(hasTestTag("iphone-bluetooth-settings-action")).fetchSemanticsNodes()
        assertTrue(hiddenNodes.size <= 1)
        if (hiddenNodes.isNotEmpty()) {
            val hidden = hiddenNodes.single()
            assertTrue(hidden.boundsInWindow.width == 0f || hidden.boundsInWindow.height == 0f)
            compose.onNodeWithTag("iphone-bluetooth-settings-action").assertIsNotDisplayed()
            val forcedClick = requireNotNull(hidden.config[SemanticsActions.OnClick].action)
            compose.runOnUiThread { forcedClick() }
            compose.waitForIdle()
            assertEquals(0, dispatches.get())
            assertTrue(launches.isEmpty())
            assertEquals(0, changes)
        }
        val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("iphone-picker-option-feedback:$id").fetchSemanticsNode().boundsInWindow
        assertTrue("Bluetooth-off failure belongs below its row", feedback.top >= row.bottom)
        assertEquals(1, textCount(R.string.settings_iphone_bluetooth_enable))
        assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank()); assertEquals(0, changes)
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        await { launches.size == 1 && count("iphone-picker-dialog") == 0 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
        assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank()); assertEquals(0, changes)
    }
    private fun assertLaunchFailureThenRetry(failure: RuntimeException) {
        val calls = AtomicInteger()
        open(launcher = { intent -> if (calls.incrementAndGet() == 1) throw failure else launches += intent })
        showOffFeedback(); assertOffFeedbackGeometry()
        compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
        await { count("iphone-bluetooth-settings-feedback") == 1 && textCount(R.string.settings_system_settings_unavailable) == 1 }
        val action = compose.onNodeWithTag("iphone-bluetooth-settings-action").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("iphone-bluetooth-settings-feedback").fetchSemanticsNode().boundsInWindow
        assertTrue("Launch failure belongs below the actual settings action", feedback.top >= action.bottom)
        assertEquals(1, calls.get()); assertTrue(launches.isEmpty())
        compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
        await { calls.get() == 2 && launches.size == 1 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
        assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank())
        assertEquals(0, changes)
    }
    @Test fun missingSystemSettingsReportsBelowCorrectiveActionAndCanRetry() =
        assertLaunchFailureThenRetry(ActivityNotFoundException())
    @Test fun deniedSystemSettingsReportsBelowCorrectiveActionAndCanRetry() =
        assertLaunchFailureThenRetry(SecurityException())

    private fun oldSettingsActionCannotOutlivePage(kind: String) {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            showOffFeedback()
            compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread {
                when (kind) {
                    "hide" -> page.view.visibility = View.GONE
                    "usb" -> page.transportSelected(false)
                    "dispose" -> page.dispose()
                }
            }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertTrue("The retired settings action cannot launch a system page", launches.isEmpty())
            assertEquals(0, changes)
            assertTrue(DiPlayPreferences.phoneAddress(activity).isNullOrBlank())
            compose.runOnUiThread {
                when (kind) {
                    "hide" -> page.view.visibility = View.VISIBLE
                    "usb" -> page.transportSelected(true)
                    "dispose" -> {
                        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
                            settingsChanged = { changes++ }, iphoneOpenSettings = { launches += it },
                            iphoneBluetoothSettingsProcessorFactory = gate::create,
                            iphoneBluetoothSettingsDispatchObserved = { dispatches.incrementAndGet() })
                        activity.setContentView(page.view)
                    }
                }
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() && count("iphone_choose_action") == 1 }
            showOffFeedback()
            compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
            await { gate.processed.get() == 2 && launches.size == 1 }
            assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun hiddenPageRejectsOldSettingsEventAndNewVisitWorks() = oldSettingsActionCannotOutlivePage("hide")
    @Test fun usbModeRejectsOldSettingsEventAndWirelessRetryWorks() = oldSettingsActionCannotOutlivePage("usb")
    @Test fun disposedPageRejectsOldSettingsEventAndReplacementWorks() = oldSettingsActionCannotOutlivePage("dispose")
    @Test fun focusLossAndReturnWithoutPauseRetiresQueuedSettingsEvent() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            showOffFeedback()
            compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
            await { gate.entered.isCompleted }
            compose.runOnUiThread {
                requireNotNull(controller).windowFocusChanged(false)
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertTrue("An event accepted before focus loss must not launch after focus returns", launches.isEmpty())
            assertEquals("Focus return must not leave an unexplained corrective action",
                count("iphone-action-feedback") == 1, count("iphone-bluetooth-settings-action") == 1)
            if (count("iphone-bluetooth-settings-action") == 0) showOffFeedback()
            compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
            await { gate.processed.get() == 2 && launches.size == 1 }
            assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, launches.single().action)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun systemSettingsReturnWithBluetoothEnabledClearsOffFeedbackAndAllowsSelection() {
        open(); showOffFeedback()
        compose.onNodeWithTag("iphone-bluetooth-settings-action").performClick()
        await { launches.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            requireNotNull(controller).pause()
            shadowOf(adapter).setEnabled(true)
            requireNotNull(controller).resume()
            requireNotNull(controller).windowFocusChanged(true)
            page.refresh()
        }
        await { activity.window.decorView.hasWindowFocus() && count("iphone-bluetooth-settings-action") == 0 &&
            count("iphone-action-feedback") == 0 && count("iphone_choose_action") == 1 }
        openPicker()
        compose.onNode(option).performClick()
        await { DiPlayPreferences.phoneAddress(activity) == address }
        assertEquals(1, changes)
    }
}
