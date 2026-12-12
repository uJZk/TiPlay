package com.shilapi.xcertplay

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.net.wifi.WifiManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import java.time.Duration
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performClick
import org.junit.Rule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWifiManager
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class BrowserMainPageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: org.robolectric.android.controller.ActivityController<androidx.activity.ComponentActivity>
    private lateinit var activity: Activity
    private lateinit var page: BrowserMainSettingsMenu
    private var settingsChanges = 0
    private val scheduler = BrowserEditTestScheduler()
    private val pickerDiagnostic = IphonePickerDiagnostic()
    @Before fun setup() {
        controller = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        activity.getSharedPreferences("diplay", 0).edit().clear().commit()
        activity.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_carplay", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_browser_network", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_hotspot_address", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_browser_audio", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_car_bluetooth", 0).edit().clear().commit()
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Phone hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "password1")
        AirPlayPersistence.saveManualHotspotSecurity(activity, com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2)
        if (activity.resources.configuration.screenHeightDp <= 240) {
            activity.resources.configuration.fontScale = 1.5f
            @Suppress("DEPRECATION")
            activity.resources.displayMetrics.scaledDensity = activity.resources.displayMetrics.density * 1.5f
        }
        AirPlayReceiverService.publish("stopped")
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, { settingsChanges++ },
            editScheduler = scheduler, iphonePickerProcessorFactory = pickerDiagnostic::create)
        activity.setContentView(page.view)
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            page.dispose()
            activity.setContentView(TextView(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
    }

    @Test fun mainPageUsesA2uiTextForBrandHeadingsAndVersion() {
        val brand = "TiPlay"
        val version = "TiPlay " + activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        val network = activity.getString(R.string.settings_browser_network_configuration)
        val more = activity.getString(R.string.settings_browser_more)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            listOf(brand, version, network, more).all { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().size == 1 }
        }
        val networkNode = compose.onNodeWithText(network).fetchSemanticsNode()
        val moreNode = compose.onNodeWithText(more).fetchSemanticsNode()
        assertTrue(compose.onNodeWithText(brand).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        assertTrue(networkNode.config.contains(SemanticsProperties.Heading))
        assertTrue(moreNode.config.contains(SemanticsProperties.Heading))
        assertFalse(compose.onNodeWithText(version).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        assertTrue(networkNode.positionInWindow.y < moreNode.positionInWindow.y)
    }

    @Test fun iphoneBluetoothAudioReplacesAndroidCarConnectionWarning() {
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        page.refresh()
        val message = hint("car-bluetooth")
        assertEquals(activity.getString(R.string.settings_hint_iphone_car_audio), message)
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        assertEquals("Select car Bluetooth for calls and Siri.",
            hint("car-bluetooth"))
    }

    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp")
    fun carBluetoothHintNamesCallsAndSiriInChinese() {
        BrowserCarPlaySettings.setDisabled(activity, false)
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        assertEquals("请选择车机蓝牙，以使用通话和 Siri。",
            hint("car-bluetooth"))
    }

    @Test fun carBluetoothFollowsIphoneAndHidesWhenForwardingDisabled() {
        val phone = page.view.findViewWithTag<View>("iphone_action_host")
        val car = page.view.findViewWithTag<ComposeView>("car_bluetooth_button")
        val parent = phone.parent as ViewGroup
        assertEquals(parent.indexOfChild(phone) + 1, parent.indexOfChild(car))
        assertEquals(View.VISIBLE, car.visibility)
        CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:FF", "Car")
        page.refresh()
        awaitCarButton()
        compose.onNodeWithText(carLabel()).assertExists()
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        page.refresh()
        assertEquals(View.GONE, car.visibility)
        assertEquals("AA:BB:CC:DD:EE:FF", CarBluetoothPreference.address(activity))
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        assertEquals(View.VISIBLE, car.visibility)
    }

    @Test fun carPlayBluetoothControlsAndHintsFollowCarPlayAndAudioSettings() {
        val car = page.view.findViewWithTag<ComposeView>("car_bluetooth_button")
        for (carPlayDisabled in listOf(false, true)) {
            for (audioDisabled in listOf(false, true)) {
                BrowserCarPlaySettings.setDisabled(activity, carPlayDisabled)
                BrowserCarPlayAudioSettings.saveDisabled(activity, audioDisabled)
                page.refresh()
                assertEquals(if (!carPlayDisabled && !audioDisabled) View.VISIBLE else View.GONE, car.visibility)
                val hint = hint("car-bluetooth")
                when {
                    carPlayDisabled -> assertNull(hint)
                    audioDisabled -> assertEquals(activity.getString(R.string.settings_hint_iphone_car_audio), hint)
                    else -> assertEquals(activity.getString(R.string.settings_car_bluetooth_not_selected), hint)
                }
            }
        }
        BrowserCarPlaySettings.setDisabled(activity, false)
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        assertEquals(View.VISIBLE, car.visibility)
        assertNotNull(hint("car-bluetooth"))
    }

    @Test fun carPickerOnlyOffersPairedDevicesAndExcludesTheSelectedIphone() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        fun device(address: String, name: String, state: Int) = adapter.getRemoteDevice(address).also {
            shadowOf(it).setName(name)
            shadowOf(it).setBondState(state)
        }
        val car = device("AA:BB:CC:DD:EE:FF", "Car", BluetoothDevice.BOND_BONDED)
        val iphone = device("02:00:00:00:00:01", "iPhone", BluetoothDevice.BOND_BONDED)
        val removed = device("02:00:00:00:00:02", "Removed", BluetoothDevice.BOND_NONE)
        shadowOf(adapter).setBondedDevices(setOf(car, iphone, removed))
        page.draft.phoneAddress = iphone.address
        page.draft.phoneName = "iPhone"
        // A recreated page projects the latest saved phone selection.  Keep the
        // selected iPhone persisted so this test exercises exclusion in the picker.
        DiPlayPreferences.savePhone(activity, iphone.address, "iPhone")
        var selected: String? = null
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, chooseCarDevice = { selected = it; null })
        activity.setContentView(page.view)

        openCarPicker(expectOption = true)
        assertEquals(1, compose.onAllNodes(carOption()).fetchSemanticsNodes().size)
        assertTrue(hasText("Car", substring = true).matches(compose.onNode(carOption()).fetchSemanticsNode()))
        assertTrue(hasText(activity.getString(R.string.settings_car_bluetooth_open_settings)).matches(
            compose.onNodeWithTag("car-bluetooth-picker-settings").fetchSemanticsNode()))
        assertEquals(0, compose.onAllNodes(hasTestTag("car-bluetooth-picker-clear")).fetchSemanticsNodes().size)
        compose.onNode(carOption()).performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); selected != null }
        assertEquals(car.address, selected)
        assertFalse(adapter.isDiscovering)
    }

    @Test fun carSelectionSucceedsWhenPendingIphoneIsSavedBeforePickerOpens() {
        carSelectionWithPendingIphoneSave(saveAfterOpen = false)
    }

    @Test fun carSelectionSucceedsWhenPendingIphoneIsSavedAfterPickerOpens() {
        carSelectionWithPendingIphoneSave(saveAfterOpen = true)
    }

    private fun carSelectionWithPendingIphoneSave(saveAfterOpen: Boolean) {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val car = adapter.getRemoteDevice(listOf("02", "00", "00", "00", "00", "75").joinToString(":"))
        val iphone = adapter.getRemoteDevice(listOf("02", "00", "00", "00", "00", "76").joinToString(":"))
        shadowOf(car).setName("Synthetic car")
        shadowOf(iphone).setName("Synthetic iPhone")
        shadowOf(car).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(iphone).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(car, iphone))
        val previousDraft = page.draft
        page.dispose()
        // Model an in-memory pending edit, not a recovered page draft: recovered
        // selections deliberately project the newest saved choice instead.
        val draft = previousDraft.copy(phoneAddress = iphone.address)
        val controlled = BrowserEditTestScheduler()
        var calls = 0
        var selectedMatchesCar = false
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, chooseCarDevice = {
            calls++
            selectedMatchesCar = it.equals(car.address, true) && !it.equals(iphone.address, true)
            null
        }, editScheduler = controlled)
        activity.setContentView(page.view)
        assertNull("The pending iPhone draft starts without a persisted iPhone", DiPlayPreferences.phoneAddress(activity))
        assertTrue("Pending draft save must actually be scheduled", controlled.pendingCount > 0)
        fun commitDraft() {
            compose.runOnUiThread { controlled.advance(401) }
            assertTrue("The scheduled save must write the current draft iPhone", DiPlayPreferences.phoneAddress(activity) == draft.phoneAddress)
        }
        if (!saveAfterOpen) commitDraft()
        openCarPicker(expectOption = true)
        assertEquals("Only the paired car is offered", 1, compose.onAllNodes(carOption()).fetchSemanticsNodes().size)
        if (saveAfterOpen) {
            assertNull("The picker must open before the scheduled save", DiPlayPreferences.phoneAddress(activity))
            commitDraft()
        }
        compose.onNode(carOption()).performClick()
        val uncertain = activity.getString(R.string.settings_car_bluetooth_selection_uncertain)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            calls > 0 || compose.onAllNodes(hasText(uncertain)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("A valid car choice must reach the selection callback once", 1, calls)
        assertTrue("The selected device must be the car and not the current iPhone", selectedMatchesCar)
        assertFalse("An ordinary draft save must not make the selection uncertain",
            compose.onAllNodes(hasText(uncertain)).fetchSemanticsNodes().isNotEmpty())
        assertFalse("Selecting must not start a scan", adapter.isDiscovering)
    }

    @Test fun recreatedPageUsesNewerSavedIphoneAndReportsTheRestoredChoice() {
        val recovered = page.draft
        recovered.phoneAddress = "02:00:00:00:00:76"
        recovered.phoneName = "Older pending iPhone"
        page.dispose()
        val newerAddress = "02:00:00:00:00:78"
        DiPlayPreferences.savePhone(activity, newerAddress, "Newer saved iPhone")
        val controlled = BrowserEditTestScheduler()
        page = BrowserMainSettingsMenu(activity, recovered, {}, {}, {}, editScheduler = controlled)
        activity.setContentView(page.view)

        assertEquals(newerAddress, page.draft.phoneAddress)
        assertEquals("Newer saved iPhone", page.draft.phoneName)
        assertEquals(newerAddress, DiPlayPreferences.phoneAddress(activity))
        assertEquals("The stale choice must not be queued for saving", 0, controlled.pendingCount)
        assertEquals(activity.getString(R.string.settings_network_restored_selection), hint("restored-selection"))
    }

    @Test fun carChoiceIsRejectedIfItBecomesTheDraftIphoneAfterPickerOpens() {
        carChoiceBecomingIphoneIsRejected(persisted = false)
    }

    @Test fun carChoiceIsRejectedIfItBecomesThePersistedIphoneAfterPickerOpens() {
        carChoiceBecomingIphoneIsRejected(persisted = true)
    }

    private fun carChoiceBecomingIphoneIsRejected(persisted: Boolean) {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val car = adapter.getRemoteDevice(listOf("02", "00", "00", "00", "00", "77").joinToString(":"))
        shadowOf(car).setName("Synthetic car")
        shadowOf(car).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(car))
        val draft = page.draft
        page.dispose()
        var calls = 0
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, chooseCarDevice = { calls++; null },
            editScheduler = BrowserEditTestScheduler())
        activity.setContentView(page.view)
        openCarPicker(expectOption = true)
        assertEquals("The car is selectable before the iPhone changes", 1, compose.onAllNodes(carOption()).fetchSemanticsNodes().size)
        compose.runOnUiThread {
            if (persisted) DiPlayPreferences.savePhone(activity, car.address, "Synthetic iPhone")
            else draft.phoneAddress = car.address
        }
        assertTrue("The current iPhone must be the previously offered car", if (persisted)
            DiPlayPreferences.phoneAddress(activity).equals(car.address, true) else draft.phoneAddress.equals(car.address, true))
        compose.onNode(carOption()).performClick()
        val message = activity.getString(R.string.settings_car_bluetooth_not_iphone)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            calls > 0 || compose.onAllNodes(hasText(message)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("An iPhone must not reach the car selection callback", 0, calls)
        val button = compose.onNode(carOption()).fetchSemanticsNode().boundsInWindow
        val result = compose.onNodeWithText(message).fetchSemanticsNode().boundsInWindow
        assertTrue("The rejection belongs below the selected car", result.top >= button.bottom)
        assertFalse("Rejecting must not start a scan", adapter.isDiscovering)
    }

    @Test fun unreadablePairedCarDetailsShowAccessFailureAtTheTrigger() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val device = org.mockito.Mockito.mock(BluetoothDevice::class.java)
        org.mockito.Mockito.`when`(device.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        org.mockito.Mockito.`when`(device.address).thenReturn("02:00:00:00:00:71")
        org.mockito.Mockito.`when`(device.name).thenThrow(SecurityException())
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(device))
        clickCarPicker()
        awaitCarFeedback()
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_access_unavailable)).assertExists()
        val action = compose.onNodeWithText(carLabel()).fetchSemanticsNode()
        val result = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= action.boundsInWindow.bottom)
    }

    @Test fun carPickerDoesNotRereadDeviceAfterSnapshot() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val device = org.mockito.Mockito.mock(BluetoothDevice::class.java)
        val address = "02:00:00:00:00:72"
        org.mockito.Mockito.`when`(device.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        org.mockito.Mockito.`when`(device.address).thenReturn(address).thenThrow(SecurityException())
        org.mockito.Mockito.`when`(device.name).thenReturn("Example car").thenThrow(SecurityException())
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(device))
        var selected: String? = null
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, chooseCarDevice = { selected = it; null })
        activity.setContentView(page.view)
        openCarPicker(expectOption = true)
        assertTrue(hasText("Example car", substring = true).matches(compose.onNode(carOption()).fetchSemanticsNode()))
        compose.onNode(carOption()).performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); selected != null }
        assertEquals(address, selected)
        org.mockito.Mockito.verify(device, org.mockito.Mockito.times(1)).address
        org.mockito.Mockito.verify(device, org.mockito.Mockito.times(1)).name
    }

    @Test fun iphonePickerUsesTheSameDeviceListAndSettingsEntry() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val iphone = adapter.getRemoteDevice("02:00:00:00:00:01").also {
            shadowOf(it).setName("iPhone")
            shadowOf(it).setBondState(BluetoothDevice.BOND_BONDED)
        }
        shadowOf(adapter).setBondedDevices(setOf(iphone))
        openIphonePicker(expectOption = true)
        assertTrue(hasText(activity.getString(R.string.settings_car_bluetooth_open_settings)).matches(
            compose.onNodeWithTag("iphone-picker-settings").fetchSemanticsNode()))
        compose.onNode(iphoneOption()).performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            page.draft.phoneAddress == iphone.address
        }
        assertEquals(iphone.address, page.draft.phoneAddress)
        assertFalse(adapter.isDiscovering)
    }

    @Test fun anEmptyIphoneListExplainsPairingAndOpensSystemSettings() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        openIphonePicker(expectOption = false)
        compose.onNodeWithText(activity.getString(R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c)).assertExists()
        compose.onNodeWithTag("iphone-picker-settings").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(activity).peekNextStartedActivity() != null
        }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(activity).nextStartedActivity.action)
    }

    @Test fun anEmptyCarListExplainsCarInitiatedPairingAndOpensSystemSettings() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        openCarPicker(expectOption = false)
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_pair_first)).assertExists()
        assertEquals(0, compose.onAllNodes(hasTestTag("car-bluetooth-picker-clear")).fetchSemanticsNodes().size)
        compose.onNodeWithTag("car-bluetooth-picker-settings").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); shadowOf(activity).peekNextStartedActivity() != null }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertFalse(adapter.isDiscovering)
    }

    @Test fun anUnavailableSelectedCarCanStillBeClearedFromTheEmptyList() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:FF", "Old car")
        // Production refreshes the row after selection changes; model that external update here.
        page.refresh()
        openCarPicker(expectOption = false)
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_pair_first)).assertExists()
        assertTrue(hasText(activity.getString(R.string.settings_car_bluetooth_clear)).matches(
            compose.onNodeWithTag("car-bluetooth-picker-clear").fetchSemanticsNode()))
        compose.onNodeWithTag("car-bluetooth-picker-clear").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); CarBluetoothPreference.address(activity) == null }
        assertNull(CarBluetoothPreference.address(activity))
    }

    @Test fun missingSystemBluetoothSettingsShowsFailureUnderDialogSettingsButtonAndRetries() {
        verifyCarSystemSettingsFailure { android.content.ActivityNotFoundException() }
    }

    @Test fun forbiddenSystemBluetoothSettingsShowsFailureUnderDialogSettingsButtonAndRetries() {
        verifyCarSystemSettingsFailure { SecurityException() }
    }

    private fun verifyCarSystemSettingsFailure(failure: () -> RuntimeException) {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        var launches = 0
        var action: String? = null
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, carBluetoothOpenSettings = { intent ->
            launches++
            if (launches == 1) throw failure()
            action = intent.action
        })
        activity.setContentView(page.view)
        openCarPicker(expectOption = false)
        compose.onNodeWithTag("car-bluetooth-picker-settings").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            launches == 1 && compose.onAllNodes(hasTestTag("car-bluetooth-picker-settings-feedback")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(activity.getString(R.string.settings_system_settings_unavailable)).assertExists()
        val trigger = compose.onNodeWithTag("car-bluetooth-picker-settings").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("car-bluetooth-picker-settings-feedback").fetchSemanticsNode().boundsInWindow
        assertTrue("The failure belongs below the actual Dialog settings button", feedback.top >= trigger.bottom)
        assertEquals(1, compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size)
        compose.onNodeWithTag("car-bluetooth-picker-settings").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); launches == 2 }
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, action)
    }

    @Test fun changedSelectedCarCannotBeClearedByOldDialogAndFeedbackStaysAtClear() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        val initial = listOf("02", "00", "00", "00", "00", "74").joinToString(":")
        val replacement = listOf("02", "00", "00", "00", "00", "75").joinToString(":")
        CarBluetoothPreference.save(activity, initial, "Synthetic first car")
        page.refresh()
        openCarPicker(expectOption = false)
        compose.runOnUiThread { CarBluetoothPreference.save(activity, replacement, "Synthetic replacement car") }
        compose.onNodeWithTag("car-bluetooth-picker-clear").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("car-bluetooth-picker-clear-feedback")).fetchSemanticsNodes().size == 1
        }
        assertEquals(replacement, CarBluetoothPreference.address(activity))
        val trigger = compose.onNodeWithTag("car-bluetooth-picker-clear").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("car-bluetooth-picker-clear-feedback").fetchSemanticsNode().boundsInWindow
        assertTrue("The failure belongs below the actual Dialog clear button", feedback.top >= trigger.bottom)
        assertEquals(1, compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size)
    }

    @Test fun uncertainSelectionReportsAtActualRowAndRequiresCloseBeforeRetry() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val before = listOf("02", "00", "00", "00", "00", "76").joinToString(":")
        val changed = listOf("02", "00", "00", "00", "00", "77").joinToString(":")
        val car = adapter.getRemoteDevice(changed)
        shadowOf(car).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(car).setName("Synthetic changed car")
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(car))
        CarBluetoothPreference.save(activity, before, "Synthetic old car")
        var attempted = 0
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, chooseCarDevice = { address ->
            attempted++
            CarBluetoothPreference.save(activity, address, "Synthetic changed car", retrySelected = true,
                notify = { _, _ -> throw IllegalStateException("synthetic notification failure") })
            null
        })
        activity.setContentView(page.view)
        openCarPicker(expectOption = true)
        compose.onNode(carOption()).performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            attempted == 1 && compose.onAllNodes(hasText(activity.getString(R.string.settings_car_bluetooth_selection_uncertain))).fetchSemanticsNodes().size == 1
        }
        // The actual preference save ran before the injected notification exception.
        // The synchronous in-memory value changed; this does not prove disk persistence.
        assertEquals(changed, CarBluetoothPreference.address(activity))
        val row = compose.onNode(carOption()).fetchSemanticsNode()
        val feedback = compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_selection_uncertain)).fetchSemanticsNode()
        assertTrue("The uncertain result must be below the triggering device", feedback.boundsInWindow.top >= row.boundsInWindow.bottom)
        assertTrue("Selection must be locked until the user closes the Dialog", row.config.contains(SemanticsProperties.Disabled))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-clear").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-settings").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertFalse(compose.onNodeWithTag("car-bluetooth-picker-cancel").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertEquals(1, attempted)
        compose.onNodeWithTag("car-bluetooth-picker-cancel").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().isEmpty() }
        assertEquals(changed, CarBluetoothPreference.address(activity))
        assertEquals(1, attempted)
    }

    @Test fun clearNotificationFailureReportsAtClearAndLocksAfterPreferenceChanged() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        val oldValue = listOf("02", "00", "00", "00", "00", "79").joinToString(":")
        CarBluetoothPreference.save(activity, oldValue, "Synthetic old car")
        var notifications = 0
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, carPreferenceNotify = { _, _ ->
            notifications++
            throw IllegalStateException("synthetic notification failure")
        })
        activity.setContentView(page.view)
        openCarPicker(expectOption = false)
        compose.onNodeWithTag("car-bluetooth-picker-clear").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            notifications == 1 && compose.onAllNodes(hasTestTag("car-bluetooth-picker-clear-feedback")).fetchSemanticsNodes().size == 1
        }
        assertNull("Actual in-memory preference was cleared before notifier threw", CarBluetoothPreference.address(activity))
        assertNull(CarBluetoothPreference.name(activity))
        val trigger = compose.onNodeWithTag("car-bluetooth-picker-clear").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("car-bluetooth-picker-clear-feedback").fetchSemanticsNode()
        assertTrue("The uncertain result belongs below the clear action", feedback.boundsInWindow.top >= trigger.boundsInWindow.bottom)
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_selection_uncertain)).assertExists()
        assertTrue(trigger.config.contains(SemanticsProperties.Disabled))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-settings").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertFalse(compose.onNodeWithTag("car-bluetooth-picker-cancel").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertEquals(1, notifications)
        compose.onNodeWithTag("car-bluetooth-picker-cancel").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, notifications)
        assertNull(CarBluetoothPreference.address(activity))
    }

    @Test fun castingPrioritizesAirPlayAndDefersOnlyTheBackgroundCarPlayFailure() {
        TeslaBrowserLink.resetForTest()
        try {
            page.update("CarPlay failed", false, problem = BrowserConnectionProblem.FAILED)
            assertEquals("CarPlay failed | AirPlay stopped", page.status.text.toString())
            assertNotNull(hint("session"))

            TeslaBrowserLink.pauseCarPlayDisplay()
            assertTrue(TeslaBrowserLink.awaitIdle())
            for ((state, expected) in listOf(
                "loading" to "AirPlay loading", "mirror" to "AirPlay mirroring",
                "playing" to "AirPlay playing", "paused" to "AirPlay paused",
                "playback-failed" to "AirPlay failed",
            )) {
                AirPlayReceiverService.publish(state)
                page.refresh()
                assertEquals("$expected | CarPlay waiting for AirPlay to finish", page.status.text.toString())
                assertNull(hint("session"))
            }
            page.update("CarPlay failed", false, problem = BrowserConnectionProblem.USB_VPN)
            assertNotNull("Independent requirements stay actionable", hint("session"))

            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue(TeslaBrowserLink.awaitIdle())
            page.update("CarPlay failed", false, problem = BrowserConnectionProblem.FAILED)
            assertEquals("CarPlay failed | AirPlay failed", page.status.text.toString())
            assertNotNull(hint("session"))
        } finally { TeslaBrowserLink.resetForTest() }
    }

    @Test fun missingPermissionsPointToChecklistAndRespectAudioOptOut() {
        shadowOf(activity).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        page.refresh()
        val message = hint("permissions")
        assertTrue(requireNotNull(message).contains(activity.getString(R.string.onboarding_help)))
        assertTrue(requireNotNull(message).contains(activity.getString(R.string.settings_permission_microphone)))
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        page.refresh()
        assertFalse(requireNotNull(hint("permissions")).contains(
            activity.getString(R.string.settings_permission_microphone)))
    }

    @Test fun bluetoothChangesRefreshWithoutSessionRecoveryOrReopeningSettings() {
        showSettingsWindow()
        page.draft.phoneAddress = "02:00:00:00:00:01"
        val adapter = shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter)
        adapter.setEnabled(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_001))
        assertEquals(activity.getString(R.string.settings_hint_bluetooth),
            hint("phone"))
        adapter.setEnabled(true)
        activity.sendBroadcast(Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(hint("phone"))
    }

    @Test @Config(sdk = [31])
    fun wirelessWithoutASelectedIphoneFirstExplainsWhenBluetoothIsOff() {
        page.draft.wireless = true
        page.draft.allTransports = false
        page.draft.phoneAddress = null
        val permission = android.Manifest.permission.BLUETOOTH_CONNECT
        val wasGranted = activity.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        shadowOf(activity).grantPermissions(permission)
        val platformAdapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val wasEnabled = platformAdapter.isEnabled
        val adapter = shadowOf(platformAdapter)
        try {
            adapter.setEnabled(false)
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_bluetooth), hint("phone"))

            adapter.setEnabled(true)
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))

            // Android does not let us establish adapter state without the grant.
            adapter.setEnabled(false)
            shadowOf(activity).denyPermissions(permission)
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))

            // Preserve the existing All-mode hint; the host determines its active transport.
            shadowOf(activity).grantPermissions(permission)
            page.draft.allTransports = true
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
        } finally {
            shadowOf(activity).grantPermissions(permission)
            adapter.setEnabled(wasEnabled)
            if (!wasGranted) shadowOf(activity).denyPermissions(permission)
        }
    }

    @Test fun allModeHidesWirelessHintOnlyForCurrentWiredTransportAndAttachedUsb() {
        var transport: com.shilapi.xcertplay.orchestration.CarPlayTransport? = null
        var canReadUsb = true
        page.dispose()
        val draft = BrowserConnectionDraft.load(activity).apply {
            wireless = true; allTransports = true; phoneAddress = null
        }
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, browserTransportSource = { transport },
            usbPresence = { context -> if (canReadUsb) BrowserCarPlaySettings.usbAttachedOrUnknown(context) else null })
        activity.setContentView(page.view)
        showSettingsWindow()
        val usb = activity.getSystemService(android.hardware.usb.UsbManager::class.java)
        fun device(name: String, vendor: Int) = org.mockito.Mockito.mock(android.hardware.usb.UsbDevice::class.java).also {
            org.mockito.Mockito.`when`(it.deviceName).thenReturn(name)
            org.mockito.Mockito.`when`(it.vendorId).thenReturn(vendor)
        }
        val apple = device("test-apple", 0x05ac)
        val other = device("test-other", 0x1234)
        try {
            // Unknown transport and non-Apple devices preserve the wireless hint.
            shadowOf(usb).addOrUpdateUsbDevice(apple, false)
            assertFalse("USB need not be authorized to select the host's wired path", usb.hasPermission(apple))
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
            transport = com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRELESS
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
            transport = com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRED
            page.refresh()
            assertNull(hint("phone"))
            canReadUsb = false
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
            canReadUsb = true
            page.refresh()
            assertNull(hint("phone"))

            shadowOf(usb).removeUsbDevice(apple)
            shadowOf(usb).addOrUpdateUsbDevice(other, false)
            // The visible page refreshes platform state without reopening.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_001))
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
            transport = com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRELESS
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_phone_wireless), hint("phone"))
        } finally {
            shadowOf(usb).removeUsbDevice(apple)
            shadowOf(usb).removeUsbDevice(other)
        }
    }

    @Test fun debugPerformanceHintFollowsTheProcessSwitchWithoutHidingOtherHints() {
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            page.update("Preparing", false, browserReady = false)
            page.refresh()
            assertEquals(activity.getString(R.string.settings_hint_debug_enabled),
                hint("debug"))
            assertNotNull(hint("browser-open"))
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            page.refresh()
            assertNull(hint("debug"))
        } finally { DiagnosticLogs.resetForTest() }
    }

    @Test fun mainPageHasNoManualConnectionActionOrLegacyNavigationOrVideoControls() {
        val labels = views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertEquals(0, labels.count { it == activity.getString(R.string.settings_carplay_reconnect) })
        awaitBootControl()
        compose.onAllNodes(hasText(activity.getString(R.string.settings_browser_boot_connect))).assertCountEquals(1)
        for (id in listOf(R.string.settings, R.string.settings_main, R.string.exit_application,
            R.string.back, R.string.settings_gesture_fingers_label, R.string.settings_hevc_experimental,
            R.string.resolution, R.string.connect_with_usb)) assertFalse(labels.contains(activity.getString(id)))
        assertFalse(labels.contains(activity.getString(R.string.settings_advanced)))
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("browser_advanced_action") and
                hasText(activity.getString(R.string.settings_advanced))).fetchSemanticsNodes().size == 1
        }
        assertEquals(Role.Button, compose.onNodeWithTag("browser_advanced_action").fetchSemanticsNode().config[SemanticsProperties.Role])
        assertNull(page.view.findViewWithTag<View>("collapsed"))
    }
    @Test fun browserWaitReplacesReceiverTitleUntilTheCurrentPageIsReady() {
        page.update("CarPlay preparing", false, browserReady = false)
        assertEquals("Waiting for browser connection | CarPlay preparing | AirPlay stopped", page.status.text.toString())
        AirPlayReceiverService.publish("listening")
        page.refresh()
        assertEquals("Waiting for browser connection | CarPlay preparing | AirPlay ready", page.status.text.toString())
        page.update("CarPlay preparing", false, browserReady = true)
        assertEquals("CarPlay preparing | AirPlay ready", page.status.text.toString())
    }

    @Test fun browserConnectionAndReceiverStatusRemainDistinctInEveryMode() {
        val prefs = activity.getSharedPreferences("tiplay_airplay_receiver", 0)
        for (carPlayDisabled in listOf(false, true)) for (airPlayDisabled in listOf(false, true)) {
            BrowserCarPlaySettings.setDisabled(activity, carPlayDisabled)
            prefs.edit().putBoolean("disabled", airPlayDisabled).commit()
            val carPlay = if (carPlayDisabled) "CarPlay disabled" else "CarPlay preparing"
            val airPlay = if (airPlayDisabled) "AirPlay disabled" else "AirPlay stopped"
            for (state in BrowserCarPlayReadiness.State.entries) {
                page.update("CarPlay preparing", false, browserReady = state == BrowserCarPlayReadiness.State.READY,
                    browserState = state)
                val prefix = when (state) {
                    BrowserCarPlayReadiness.State.DISCONNECTED -> "Waiting for browser connection | "
                    BrowserCarPlayReadiness.State.PROBING -> "Browser connected, checking video | "
                    BrowserCarPlayReadiness.State.UNSUPPORTED -> if (carPlayDisabled) "Browser connected | "
                        else "Browser connected, CarPlay video unavailable | "
                    BrowserCarPlayReadiness.State.READY -> ""
                }
                assertEquals(prefix + carPlay + " | " + airPlay, page.status.text.toString())
                assertEquals(state == BrowserCarPlayReadiness.State.DISCONNECTED,
                    hint("browser-open") != null)
            }
        }
        BrowserCarPlaySettings.setDisabled(activity, false)
        prefs.edit().putBoolean("disabled", false).commit()
    }

    @Test @Config(qualifiers = "en-w390dp-h844dp")
    fun airPlayOnlyDiscoveryRecoveryOnEnglishPage() = assertAirPlayOnlyDiscoveryRecovery(
        "CarPlay disabled", "AirPlay failed", "AirPlay network discovery unavailable", "AirPlay ready")

    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp")
    fun airPlayOnlyDiscoveryRecoveryOnChinesePage() = assertAirPlayOnlyDiscoveryRecovery(
        "CarPlay 已禁用", "AirPlay 失败", "AirPlay 网络发现暂不可用", "AirPlay 就绪")

    private fun assertAirPlayOnlyDiscoveryRecovery(carPlay: String, failed: String, noNetwork: String, ready: String) {
        BrowserCarPlaySettings.setDisabled(activity, true)
        val prefs = activity.getSharedPreferences("tiplay_airplay_receiver", 0)
        prefs.edit().putBoolean("disabled", false).commit()
        try {
            page.update("ignored", false, browserReady = true)
            for ((state, expected) in listOf("discovery-failed" to failed, "no-network" to noNetwork, "listening" to ready)) {
                AirPlayReceiverService.publish(state)
                page.refresh()
                assertEquals("$carPlay | $expected", page.status.text.toString())
            }
        } finally {
            BrowserCarPlaySettings.setDisabled(activity, false)
            AirPlayReceiverService.publish("stopped")
        }
    }

    @Test fun airPlayMirrorWarningTracksActualBrowserCodecsInEveryReceiverMode() {
        val readiness = BrowserCarPlayReadiness { 0L }
        val viewport = com.shilapi.xcertplay.web.BrowserViewport(1920, 1080, 960.0, 540.0, 2.0,
            com.shilapi.xcertplay.web.BrowserVideoCapabilities(false, false, 0, 0))
        page.dispose()
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            browserSnapshotSource = readiness::snapshot)
        activity.setContentView(page.view)
        val prefs = activity.getSharedPreferences("tiplay_airplay_receiver", 0)
        fun warning() = hint("airplay-mirror")
        try {
            for (carPlayDisabled in listOf(false, true)) for (airPlayDisabled in listOf(false, true)) {
                BrowserCarPlaySettings.setDisabled(activity, carPlayDisabled)
                prefs.edit().putBoolean("disabled", airPlayDisabled).commit()
                readiness.clear(); readiness.seen("page")
                page.refresh()
                assertNull(warning()) // Connecting or probing is not an unsupported report.
                readiness.report(viewport)
                page.refresh()
                if (airPlayDisabled) assertNull(warning()) else assertEquals(
                    activity.getString(R.string.settings_airplay_mirror_codec_unavailable), warning())
                readiness.report(viewport.copy(videoCapabilities =
                    com.shilapi.xcertplay.web.BrowserVideoCapabilities(true, false, 0, 0)))
                page.refresh()
                assertNull(warning()) // Unsupported dimensions do not prove missing codecs.
                readiness.report(viewport.copy(videoCapabilities =
                    com.shilapi.xcertplay.web.BrowserVideoCapabilities(true, false, 1920, 1080)))
                page.refresh()
                assertNull(warning())
                readiness.report(viewport)
                readiness.gone("page")
                page.refresh()
                assertNull(warning())
            }
        } finally {
            BrowserCarPlaySettings.setDisabled(activity, false)
            prefs.edit().putBoolean("disabled", false).commit()
        }
    }

    @Test fun addressProbeRefreshesWhenBrowserConnectionChangesEvenWithoutVideoReadiness() {
        var refreshes = 0
        org.robolectric.util.ReflectionHelpers.setField(page, "refreshAddress", { refreshes++ } as () -> Unit)
        fun set(state: BrowserCarPlayReadiness.State) = page.update("CarPlay preparing", false,
            browserReady = state == BrowserCarPlayReadiness.State.READY, browserState = state)
        set(BrowserCarPlayReadiness.State.DISCONNECTED)
        assertEquals(1, refreshes)
        set(BrowserCarPlayReadiness.State.PROBING)
        assertEquals(2, refreshes)
        set(BrowserCarPlayReadiness.State.UNSUPPORTED)
        set(BrowserCarPlayReadiness.State.READY)
        assertEquals(2, refreshes)
        set(BrowserCarPlayReadiness.State.DISCONNECTED)
        assertEquals(3, refreshes)
    }

    @Test fun periodicStateRefreshRechecksAddressOnConnectionLossAndRecovery() {
        var state = BrowserCarPlayReadiness.State.READY
        page.dispose()
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            browserStateSource = { state })
        activity.setContentView(page.view)
        var refreshes = 0
        org.robolectric.util.ReflectionHelpers.setField(page, "refreshAddress", { refreshes++ } as () -> Unit)
        state = BrowserCarPlayReadiness.State.DISCONNECTED
        page.refreshNetwork()
        assertEquals(1, refreshes)
        state = BrowserCarPlayReadiness.State.PROBING
        page.refreshNetwork()
        assertEquals(2, refreshes)
        state = BrowserCarPlayReadiness.State.UNSUPPORTED
        page.refreshNetwork()
        assertEquals(2, refreshes)
        assertNull(hint("browser-open"))
    }

    @Test fun explicitRefreshProbesAddressOnceUsingTheLatestBrowserState() {
        var state = BrowserCarPlayReadiness.State.READY
        page.dispose()
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            browserStateSource = { state })
        activity.setContentView(page.view)
        val observed = mutableListOf<BrowserCarPlayReadiness.State>()
        org.robolectric.util.ReflectionHelpers.setField(page, "refreshAddress", {
            observed += org.robolectric.util.ReflectionHelpers.getField<BrowserCarPlayReadiness.State>(page, "browserState")
        } as () -> Unit)
        state = BrowserCarPlayReadiness.State.DISCONNECTED
        page.refresh()
        assertEquals(listOf(BrowserCarPlayReadiness.State.DISCONNECTED), observed)
        state = BrowserCarPlayReadiness.State.PROBING
        page.refresh()
        assertEquals(listOf(BrowserCarPlayReadiness.State.DISCONNECTED, BrowserCarPlayReadiness.State.PROBING), observed)
        page.refresh()
        assertEquals(3, observed.size)
    }

    @Test fun hotspotReachabilityWarningDependsOnConnectionNotDecoderReadiness() {
        var state = BrowserCarPlayReadiness.State.DISCONNECTED
        val hints = mutableMapOf<String, String?>()
        val card = HotspotExtraAddressCard(activity, indexing = false,
            colors = HotspotExtraAddressCard.Colors(0, 0, 0),
            note = { TextView(activity).apply { text = it } },
            settingRow = { _, _, _ -> }, actionButton = { _, _, _ -> Button(activity) }, rerender = {},
            hintReporter = { cause, value -> hints[cause] = value },
            browserConnected = { state != BrowserCarPlayReadiness.State.DISCONNECTED })
        val hotspot = com.shilapi.xcertplay.network.HotspotAddresses.Current("wlan2",
            listOf(java.net.InetAddress.getByName("10.176.81.135") as java.net.Inet4Address))
        val current = TextView(activity)
        val blocked = TextView(activity)
        fun probe() = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(card, "showHotspot",
            org.robolectric.util.ReflectionHelpers.ClassParameter(TextView::class.java, current),
            org.robolectric.util.ReflectionHelpers.ClassParameter(TextView::class.java, blocked),
            org.robolectric.util.ReflectionHelpers.ClassParameter(com.shilapi.xcertplay.network.HotspotAddresses.Current::class.java, hotspot),
            org.robolectric.util.ReflectionHelpers.ClassParameter(HotspotAddressMethod::class.java, HotspotAddressMethod.NORMAL))
        probe()
        assertEquals(activity.getString(R.string.settings_hint_address_blocked), hints["reachability"])
        for (connected in listOf(BrowserCarPlayReadiness.State.PROBING,
            BrowserCarPlayReadiness.State.UNSUPPORTED, BrowserCarPlayReadiness.State.READY)) {
            state = connected
            probe()
            assertNull(hints["reachability"])
        }
        state = BrowserCarPlayReadiness.State.DISCONNECTED
        probe()
        assertEquals(activity.getString(R.string.settings_hint_address_blocked), hints["reachability"])
    }

    @Test fun actualConnectionStatusStaysVisibleWithoutASeparateStatusTitle() {
        page.update("Connected to car browser", true)
        val labels = views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertFalse(labels.contains(activity.getString(R.string.settings_browser_connection_status)))
        assertEquals("Connected to car browser | AirPlay stopped", page.status.text.toString())
        assertTrue(page.status.view.isShown)
    }
    @Test fun aPlaceholderPhoneNameDoesNotPretendThatAnIphoneWasSelected() {
        page.draft.phoneAddress = null
        page.draft.phoneName = "iPhone"
        page.refresh()
        assertIphoneState(activity.getString(R.string.setup_iphone_none))
        page.draft.phoneAddress = ""
        page.draft.phoneName = "Stale name"
        page.refresh()
        assertIphoneState(activity.getString(R.string.setup_iphone_none))
    }
    @Test fun connectionExplanationIsBelowTheShortStatusTitle() {
        page.update("CarPlay preparing", false, problem = BrowserConnectionProblem.USB_VPN)
        assertEquals("CarPlay preparing | AirPlay stopped", page.status.text.toString())
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_usb_vpn)))
        assertFalse(page.status.text.contains("permission"))
        page.update("CarPlay preparing", false, problem = BrowserConnectionProblem.USB_VPN)
        assertEquals(1, renderedHints().count { it == activity.getString(R.string.settings_hint_usb_vpn) })
    }
    @Test fun aRealSavedIphoneChoiceKeepsItsNameAcrossRefreshAndRecreation() {
        val address = "02:00:00:00:00:01"
        DiPlayPreferences.savePhone(activity, address, "Driver iPhone")
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
        activity.setContentView(page.view)
        fun assertChoice() {
            assertIphoneState("Driver iPhone")
            assertEquals(address, page.draft.phoneAddress)
            assertEquals(address, DiPlayPreferences.phoneAddress(activity))
        }
        page.refresh()
        assertChoice()
        val state = Bundle()
        page.draft.retain(state)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity, state), {}, {}, {})
        activity.setContentView(page.view)
        assertChoice()
    }
    @Test fun connectionChoicesHaveEqualFullWidthSpacing() {
        awaitModeButton()
        val width = activity.resources.displayMetrics.widthPixels
        val height = activity.resources.displayMetrics.heightPixels
        page.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        page.view.layout(0, 0, width, height)
        val mode = modeView()
        val phone = requireNotNull(page.view.findViewWithTag<View>("iphone_action_host"))
        val gap = (8 * activity.resources.displayMetrics.density).toInt()
        val minimumTouchHeight = (48 * activity.resources.displayMetrics.density).toInt()
        fun rect(view: View) = android.graphics.Rect().also {
            view.getDrawingRect(it)
            (page.view as ViewGroup).offsetDescendantRectToMyCoords(view, it)
        }
        val first = rect(mode)
        val second = rect(phone)
        assertEquals(gap, second.top - first.bottom)
        assertEquals(first.left, second.left)
        assertEquals(first.right, second.right)
        val node = compose.onNodeWithTag("carplay-mode-button").fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= minimumTouchHeight)
        assertTrue(phone.height >= minimumTouchHeight)
    }
    @Test fun receiverStatusKeepsActionableRequirementsInSeparateText() = withBluetoothEnabled {
        assertEquals("CarPlay preparing | AirPlay stopped", page.status.text.toString())
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_phone_wireless)))
        page.draft.phoneAddress = "02:00:00:00:00:01"
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        page.refresh()
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_bluetooth)))
        page.transportSelected(false)
        assertFalse(page.view.findViewWithTag<View>("iphone_action_host").isShown)
        assertEquals("CarPlay preparing | AirPlay stopped", page.status.text.toString())
    }
    @Config(shadows = [DisabledHotspot::class])
    @Test fun idleReadinessReportsKnownHotspotOffAndUnknownWifi() {
        page.draft.phoneAddress = "02:00:00:00:00:01"
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        page.refresh()
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_hotspot_off)))
        choose(BrowserConnectionDraft.Source.LAN)
        setLanText("network-ssid", "Car AP")
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_wifi_unknown)))
    }
    @Config(shadows = [ChangingHotspot::class])
    @Test fun hotspotHintTracksBroadcastsAndLaterPlatformStateWithoutReopening() {
        showSettingsWindow()
        ChangingHotspot.state = 11
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_001))
        assertEquals(activity.getString(R.string.settings_hint_hotspot_off),
            hint("network"))
        ChangingHotspot.state = 13
        activity.sendBroadcast(Intent("android.net.wifi.WIFI_AP_STATE_CHANGED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(hint("network"))
        ChangingHotspot.state = 11 // Firmware can update its query result after its broadcast.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_001))
        assertNotNull(hint("network"))
        page.dispose()
        ChangingHotspot.state = 13
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(View.GONE, page.view.findViewWithTag<ComposeView>("connection_hints").visibility)
    }
    @Implements(WifiManager::class)
    class ChangingHotspot : ShadowWifiManager() {
        companion object { var state = 11 }
        @Implementation fun getWifiApState(): Int = state
    }
    @Implements(WifiManager::class)
    class DisabledHotspot : ShadowWifiManager() {
        @Implementation fun getWifiApState(): Int = 11
    }
    @Test fun editingInvalidDraftDoesNotReplaceActiveSessionStatus() {
        page.update("Connected", true)
        setLanText("network-ssid", "")
        assertEquals("Connected | AirPlay stopped", page.status.text.toString())
        settleEdits()
        setLanText("network-ssid", "Another network")
        assertEquals("Connected | AirPlay stopped", page.status.text.toString())
    }
    @Test fun editingNetworkSavesAndAppliesAutomaticallyOnceTypingSettles() {
        page.update("Connected", true)
        setLanText("network-ssid", "New")
        setLanText("network-ssid", "New hotspot")
        assertEquals("Phone hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        settleEdits()
        assertEquals(1, settingsChanges)
        assertEquals("New hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertFalse(views().filterIsInstance<Button>().any { it.text == activity.getString(R.string.save_and_reconnect) })
        assertNoManualConnection()
    }
    @Test fun existingWifiUsesTheExistingNetworkTransportAndActualCredentials() {
        choose(BrowserConnectionDraft.Source.LAN)
        compose.onNodeWithTag("network-hotspot-read").assertDoesNotExist()
        selectSecurity(1)
        setLanText("network-ssid", "Car AP")
        setLanText("network-password", "external123")
        settleEdits()
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, AirPlayPersistence.loadWirelessHotspotMode(activity))
        assertEquals("Car AP", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.load(activity).source)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes().size == 1
        }
        val wifi = requireNotNull(page.view.findViewWithTag<View>("browser_wifi_settings_action"))
        assertTrue(wifi.isAttachedToWindow && wifi.isShown)
        val node = compose.onNodeWithTag("browser_wifi_settings_action").fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
    }
    @Test fun switchingNetworksKeepsEachDraftAndOnlyImportsTheLocalHotspot() {
        setLanText("network-ssid", "Draft phone")
        choose(BrowserConnectionDraft.Source.LAN)
        setLanText("network-ssid", "Draft LAN")
        choose(BrowserConnectionDraft.Source.LOCAL)
        assertEquals("Draft phone", lanText("network-ssid"))
        choose(BrowserConnectionDraft.Source.LAN)
        assertEquals("Draft LAN", lanText("network-ssid"))
        choose(BrowserConnectionDraft.Source.LOCAL)
        assertTrue(hasText(activity.getString(R.string.open_car_hotspot_settings)).matches(compose.onNodeWithTag("network-hotspot-read").fetchSemanticsNode()))
    }
    @Test fun invalidCredentialsShowAnErrorWithoutStartingOrSaving() {
        setLanText("network-ssid", "")
        settleEdits()
        assertEquals("Phone hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        compose.onNodeWithText(activity.getString(R.string.settings_network_android_hotspot_name_required)).assertExists()
    }
    @Test fun securedExistingWifiRequiresAPasswordAndOpenIgnoresTheRetainedPassword() {
        choose(BrowserConnectionDraft.Source.LAN)
        page.draft.externalSsid = "Car AP"; page.draft.externalPassword = ""; page.draft.externalSecured = true
        assertEquals(R.string.settings_network_wifi_password_length, page.draft.validationError())
        page.draft.externalSecured = false
        assertNull(page.draft.validationError())
        page.draft.externalPassword = "password1"
        assertNull(page.draft.validationError())
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Saved AP", "retained-password")
        page.draft.save(activity)
        assertEquals("retained-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals("password1", page.draft.externalPassword)
    }
    @Test fun allExistingWifiSecurityChoicesSurviveSaveAndDraftRecreation() {
        choose(BrowserConnectionDraft.Source.LAN)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Car AP", "retained-password")
        for (security in ManualHotspotSecurity.entries) {
            selectSecurity(security.ordinal)
            page.draft.externalSsid = "Car AP"
            page.draft.externalPassword = "secretpass1"
            assertEquals(security, page.draft.externalSecurity)
            assertNull(page.draft.validationError())
            val state = Bundle(); page.draft.retain(state)
            assertEquals(security, BrowserConnectionDraft.load(activity, state).externalSecurity)
            val previousPassword = AirPlayPersistence.loadExistingWifiPassphrase(activity)
            page.draft.save(activity)
            assertEquals(security, BrowserExistingWifiSettings.loadSecurity(activity))
            assertEquals(security, BrowserConnectionDraft.load(activity).externalSecurity)
            assertEquals(if (security == ManualHotspotSecurity.OPEN) previousPassword else "secretpass1",
                AirPlayPersistence.loadExistingWifiPassphrase(activity))
        }
    }
    @Test fun bootConnectionSwitchDoesNotEnableConnectionOnEveryOpen() {
        awaitBootControl()
        compose.onNodeWithText(activity.getString(R.string.settings_browser_boot_connect)).assertIsOff().performClick()
        assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertFalse(DiPlayPreferences.autoConnect(activity))
    }
    @Test fun usbKeepsNetworkConfigurationAndHotspotMethodActionsAvailable() {
        awaitSourceButtons()
        page.transportSelected(false)
        assertSourceSelection(page.draft.source)
        awaitLanFields()
        assertTrue(hasText(activity.getString(R.string.open_car_hotspot_settings)).matches(compose.onNodeWithTag("network-hotspot-read").fetchSemanticsNode()))
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
        choose(BrowserConnectionDraft.Source.LAN); choose(BrowserConnectionDraft.Source.LOCAL)
        assertTrue(hasText(activity.getString(R.string.open_car_hotspot_settings)).matches(compose.onNodeWithTag("network-hotspot-read").fetchSemanticsNode()))
        awaitLanFields()
        assertTrue(hasText(activity.getString(R.string.open_car_hotspot_settings)).matches(compose.onNodeWithTag("network-hotspot-read").fetchSemanticsNode()))
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        choose(BrowserConnectionDraft.Source.LAN); choose(BrowserConnectionDraft.Source.LOCAL)
        assertTrue(hasText(activity.getString(R.string.settings_hotspot_read)).matches(compose.onNodeWithTag("network-hotspot-read").fetchSemanticsNode()))
    }
    @Test fun mainPageOffersOnlyPhoneHotspotAndExistingWifi() {
        awaitSourceButtons()
        val sourceOption = SemanticsMatcher("network source option") { node ->
            node.config.contains(SemanticsProperties.TestTag) &&
                node.config[SemanticsProperties.TestTag].startsWith("network-source-")
        }
        val choices = compose.onAllNodes(sourceOption).fetchSemanticsNodes()
        assertEquals(listOf("network-source-LOCAL", "network-source-LAN"),
            choices.map { it.config[SemanticsProperties.TestTag] })
        assertTrue(hasText(activity.getString(R.string.settings_network_android_hotspot)).matches(choices[0]))
        assertTrue(hasText(activity.getString(R.string.existing_wifi_title)).matches(choices[1]))
        assertSourceSelection(BrowserConnectionDraft.Source.LOCAL)
    }
    @Test fun tiPlayModePrecedesCarPlayModeAndPhoneChoiceFollowsIt() {
        awaitModeButton()
        fun assertMethodEntry() {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("hotspot-method-entry")).fetchSemanticsNodes().size == 1
            }
            val entries = compose.onAllNodes(hasTestTag("hotspot-method-entry")).fetchSemanticsNodes()
            assertEquals(1, entries.size)
            assertTrue(hasText(activity.getString(R.string.settings_browser_hotspot_address_repair) + " · ",
                substring = true).matches(entries.single()))
        }
        assertMethodEntry()
        val controls = views().toList()
        val mode = modeView()
        val methodHost = requireNotNull(ReflectionHelpers.getField<A2uiHotspotMethodView?>(page, "hotspotMethodControl")).view
        assertTrue(controls.contains(mode))
        assertTrue(controls.contains(methodHost))
        assertNoManualConnection()
        assertTrue(controls.indexOf(methodHost) < controls.indexOf(mode))
        assertTrue(controls.indexOf(mode) < controls.indexOf(page.view.findViewWithTag<View>("iphone_action_host")))
        choose(BrowserConnectionDraft.Source.LAN)
        assertMethodEntry()
        choose(BrowserConnectionDraft.Source.LOCAL)
        assertMethodEntry()
        page.transportSelected(false)
        assertMethodEntry()
    }
    @Test fun securityPrecedesPasswordAndTogglingRetainsTheTypedDraftForBothNetworks() {
        for (source in BrowserConnectionDraft.Source.entries) {
            choose(source)
            setLanText("network-ssid", "Network name")
            selectSecurity(1)
            setLanText("network-password", "typedsecret1")
            val security = compose.onNodeWithTag("network-security").fetchSemanticsNode()
            val password = compose.onNodeWithTag("network-password").fetchSemanticsNode()
            assertTrue(security.boundsInRoot.bottom <= password.boundsInRoot.top)
            selectSecurity(0)
            compose.onNodeWithTag("network-password").assertDoesNotExist()
            assertNull(page.draft.validationError())
            assertEquals("typedsecret1", if (source == BrowserConnectionDraft.Source.LOCAL) page.draft.localPassword else page.draft.externalPassword)
            selectSecurity(1)
            compose.onNodeWithTag("network-password").assertExists()
            assertEquals("typedsecret1".length, lanText("network-password").length)
            assertEquals("typedsecret1", if (source == BrowserConnectionDraft.Source.LOCAL) page.draft.localPassword else page.draft.externalPassword)
        }
    }
    @Test fun openLocalHotspotRetainsTheHiddenStoredPassword() {
        selectSecurity(0)
        compose.onNodeWithTag("network-password").assertDoesNotExist()
        assertEquals("password1", page.draft.localPassword)
        assertNull(page.draft.validationError())
        settleEdits()
        assertEquals(ManualHotspotSecurity.OPEN, AirPlayPersistence.loadManualHotspotSecurity(activity))
        assertEquals("password1", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals("password1", page.draft.localPassword)
    }
    @Test fun usbDoesNotRequireWirelessCredentialsButKeepsBrowserNetworkFields() {
        page.draft.localSsid = ""; page.draft.localPassword = ""; page.draft.wireless = false
        assertNull(page.draft.validationError())
        page.draft.save(activity)
        assertFalse(AirPlayPersistence.loadWirelessEnabled(activity))
        assertFalse(DiPlayPreferences.autoConnectWireless(activity))
    }
    @Test fun selectingWirelessRejectsAnUnchangedInvalidSavedNetwork() =
        rejectWirelessWithInvalidSavedNetwork(BrowserCarPlaySettings.Mode.USB)

    @Test fun reselectingWirelessRejectsAnUnchangedInvalidSavedNetwork() =
        rejectWirelessWithInvalidSavedNetwork(BrowserCarPlaySettings.Mode.WIRELESS)

    private fun rejectWirelessWithInvalidSavedNetwork(initialMode: BrowserCarPlaySettings.Mode) {
        page.dispose()
        BrowserCarPlaySettings.saveMode(activity, initialMode)
        AirPlayPersistence.saveManualHotspotSsid(activity, "")
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, { settingsChanges++ },
            editScheduler = scheduler, iphonePickerProcessorFactory = pickerDiagnostic::create)
        activity.setContentView(page.view)

        awaitModeButton()
        compose.onNodeWithTag("carplay-mode-button").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("carplay-mode-option-WIRELESS")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("carplay-mode-option-WIRELESS").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("carplay-mode-error")).fetchSemanticsNodes().size == 1
        }
        assertEquals(initialMode, BrowserCarPlaySettings.mode(activity))
        assertEquals(initialMode == BrowserCarPlaySettings.Mode.WIRELESS, page.draft.wireless)
        assertEquals("", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, settingsChanges)
        assertTrue(hasText(activity.getString(R.string.settings_network_pending_invalid)).matches(
            compose.onNodeWithTag("carplay-mode-error").fetchSemanticsNode()))
    }
    @Test fun draftSurvivesRecreationWithoutSavingOrOverwritingAdvancedSettings() {
        page.draft.source = BrowserConnectionDraft.Source.LAN
        page.draft.externalSsid = "Unsaved AP"; page.draft.externalPassword = "newsecret1"
        val state = Bundle(); page.draft.retain(state)
        AirPlayPersistence.saveFps(activity, 35)
        assertEquals(page.draft, BrowserConnectionDraft.load(activity, state))
        page.draft.save(activity)
        assertEquals(35, AirPlayPersistence.loadFps(activity))
    }
    @Test fun legacyExistingWifiMigratesToLanWithoutChangingItsTransport() {
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.EXISTING_WIFI)
        assertEquals(BrowserConnectionDraft.Source.LAN, BrowserConnectionDraft.load(activity).source)
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, BrowserConnectionDraft.load(activity).mode)
    }
    @Test fun legacyExternalApPreferenceMigratesToExistingWifiAndPreservesCredentials() {
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveExistingWifiCredentials(activity, "Saved car AP", "savedsecret1")
        activity.getSharedPreferences("tiplay_carplay", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().clear().commit()
        activity.getSharedPreferences("tiplay_browser_network", 0).edit().putString("source", "EXTERNAL_AP").commit()
        val migrated = BrowserConnectionDraft.load(activity)
        assertEquals(BrowserConnectionDraft.Source.LAN, migrated.source)
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, migrated.mode)
        assertEquals("Saved car AP", migrated.externalSsid)
        assertEquals("savedsecret1", migrated.externalPassword)
        assertTrue(migrated.externalSecured)
        migrated.save(activity)
        assertEquals("LAN", activity.getSharedPreferences("tiplay_browser_network", 0).getString("source", null))
        assertEquals("savedsecret1", AirPlayPersistence.loadExistingWifiPassphrase(activity))
    }
    @Test fun legacyExternalApRetainedDraftMigratesWithoutLosingUnsavedCredentials() {
        page.draft.source = BrowserConnectionDraft.Source.LAN
        page.draft.externalSsid = "Unsaved car AP"
        page.draft.externalPassword = "draftsecret1"
        page.draft.externalSecured = true
        val state = Bundle(); page.draft.retain(state)
        state.getBundle("browser_main_draft")!!.putString("source", "EXTERNAL_AP")
        assertEquals(page.draft, BrowserConnectionDraft.load(activity, state))
        assertEquals("Phone hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.loadWirelessHotspotMode(activity))
    }
    @Test fun settingsApplyAutomaticallyWithoutConnectionOrExitActions() {
        page.update("Connected", true)
        settleEdits()
        assertNoManualConnection()
        assertFalse(views().filterIsInstance<Button>().any { it.text == activity.getString(R.string.connect_phone) })
    }
    @Test fun launcherGoesDirectlyToTheUnifiedHostPage() {
        val screen = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)).create().get()
        assertTrue(screen.isFinishing)
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(screen).nextStartedActivity.component!!.className)
    }
    @Config(qualifiers = "en-w640dp-h240dp")
    @Test fun shortWindowAndLargeTextKeepAllInputsAvailableByScrolling() {
        val width = activity.resources.displayMetrics.widthPixels
        val height = activity.resources.displayMetrics.heightPixels
        page.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        page.view.layout(0, 0, width, height)
        awaitLanFields()
        assertTrue(compose.onNodeWithTag("network-ssid").fetchSemanticsNode().size.height > 0)
        assertTrue(compose.onNodeWithTag("network-password").fetchSemanticsNode().size.height > 0)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("browser_advanced_action")).fetchSemanticsNodes().size == 1
        }
        assertTrue(compose.onNodeWithTag("browser_advanced_action").fetchSemanticsNode().size.height >=
            (48 * activity.resources.displayMetrics.density).toInt())
        assertNoManualConnection()
    }
    @Test fun usbAttachmentUpdatesTheChoiceWithoutDiscardingOtherDraftFields() {
        page.update("Connected", true)
        page.draft.localSsid = "Incomplete hotspot"
        page.transportSelected(false)
        assertFalse(page.draft.wireless)
        assertEquals("Incomplete hotspot", page.draft.localSsid)
        awaitLanFields()
        compose.onNodeWithTag("network-ssid").assertExists()
        assertNoManualConnection()
    }
    @Test fun validIdleEditsNotifyTheHostWithoutCallingManualConnect() {
        setLanText("network-ssid", "Another hotspot")
        settleEdits()
        assertEquals("Another hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, settingsChanges)
        assertNoManualConnection()
    }
    @Test fun connectionFailureHasOneActionableHintWithoutAManualApplyAction() {
        page.update("Retrying", true)
        page.update("Retrying", false, problem = BrowserConnectionProblem.FAILED)
        assertNoManualConnection()
        assertTrue(renderedHints().contains(activity.getString(R.string.settings_hint_failed)))
        page.update("Preparing", false)
        assertNoManualConnection()
    }
    @Config(qualifiers = "en-w1000dp-h700dp")
    @Test fun wideWindowShowsConnectionActionsAndKeepsNetworkInputsReachableByScrolling() {
        awaitModeButton()
        awaitBootControl()
        val network = org.robolectric.util.ReflectionHelpers.getField<android.widget.LinearLayout>(page, "network")
        val columns = network.parent as android.widget.LinearLayout
        assertEquals(android.widget.LinearLayout.HORIZONTAL, columns.orientation)
        assertFalse("Weighted Compose columns must not use baseline alignment", columns.isBaselineAligned)
        val width = activity.resources.displayMetrics.widthPixels
        val height = activity.resources.displayMetrics.heightPixels
        page.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        page.view.layout(0, 0, width, height)
        val boot = org.robolectric.util.ReflectionHelpers.getField<A2uiBooleanSettingView>(page, "bootControl").view
        val mode = modeView()
        val phone = requireNotNull(page.view.findViewWithTag<View>("iphone_action_host"))
        val essentials = views().filter { it === boot || it === mode || it === phone }.toList()
        assertEquals(3, essentials.size)
        for (control in essentials) {
            var y = 0
            var current: View = control
            while (current !== page.view) {
                y += current.top
                current = current.parent as View
            }
            assertTrue("Core control below the fold: $control at $y", y + control.height <= height)
        }
        val scroll = page.view as android.widget.ScrollView
        awaitLanFields()
        for (tag in listOf("network-ssid", "network-password")) {
            val location = IntArray(2)
            scroll.getLocationInWindow(location)
            val before = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            assertTrue(before.height > 0)
            val delta = kotlin.math.ceil(before.bottom - (location[1] + scroll.height)).toInt().coerceAtLeast(0)
            compose.runOnIdle { scroll.scrollBy(0, delta) }
            val after = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            assertTrue("Network input cannot be reached by scrolling", after.bottom <= location[1] + scroll.height)
            assertTrue("Network input clipped above viewport", after.top >= location[1])
        }
    }
    @Test fun restoredIncompleteDraftStaysEditableWithoutAnApplyButton() {
        page.draft.localSsid = ""
        val state = Bundle(); page.draft.retain(state)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity, state), {}, {}, {})
        activity.setContentView(page.view)
        page.update("Connected", true)
        settleEdits()
        assertEquals("Phone hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertNoManualConnection()
        assertEquals("", lanText("network-ssid"))
    }
    @Test fun ordinaryAirPlayHasNoMainPageNavigationEntry() {
        assertFalse(views().filterIsInstance<Button>().any { it.text == activity.getString(R.string.settings_airplay_title) })
    }

    @Test fun automaticMessagesAreGroupedAtTheTopOfThePage() = withBluetoothEnabled {
        page.update("Preparing", false, problem = BrowserConnectionProblem.USB_VPN, browserReady = false)
        val area = page.view.findViewWithTag<ComposeView>("connection_hints")
        val parent = area.parent as android.widget.LinearLayout
        assertSame("Page-wide messages are the first content", area, parent.getChildAt(0))
        val hints = renderedHints()
        assertTrue(hints.contains(activity.getString(R.string.settings_hint_usb_vpn)))
        assertTrue(hints.contains(activity.getString(R.string.settings_hint_phone_wireless)))
        assertNotNull(hint("browser-open"))
        assertEquals(hints.distinct().size, hints.size)
        val ordered = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints").messages
        val topPositions = ordered.map { (cause, _) ->
            compose.onNodeWithTag("connection_hint:$cause", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        }
        assertEquals("Higher-priority hints appear first", topPositions.sorted(), topPositions)
    }

    @Test fun automaticPermissionLaunchErrorsUseIndependentPageTopHints() {
        page.showNetworkConfigurationError(R.string.settings_network_pending_invalid)
        page.showStartupPermissionLaunchErrors(wired = true, location = true)
        assertEquals(activity.getString(R.string.settings_wired_permission_launch_failed), hint("startup-wired-permission"))
        assertEquals(activity.getString(R.string.settings_location_permission_launch_failed), hint("startup-location-permission"))
        assertEquals(activity.getString(R.string.settings_network_pending_invalid), hint("network-config"))
        val area = page.view.findViewWithTag<ComposeView>("connection_hints")
        assertSame(area, (area.parent as android.widget.LinearLayout).getChildAt(0))
        page.showStartupPermissionLaunchErrors(wired = false, location = true)
        assertNull(hint("startup-wired-permission"))
        assertEquals(activity.getString(R.string.settings_location_permission_launch_failed), hint("startup-location-permission"))
        assertNotNull(hint("network-config"))
        page.showStartupPermissionLaunchErrors(wired = false, location = false)
        assertNull(hint("startup-location-permission"))
        assertNotNull(hint("network-config"))
    }

    @Test fun automaticPermissionLaunchErrorsRemainVisibleDuringSetupOnly() {
        val draft = page.draft
        page.dispose()
        page = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, setupOnly = true)
        activity.setContentView(page.view)
        page.showStartupPermissionLaunchErrors(wired = true, location = true)
        assertEquals(activity.getString(R.string.settings_wired_permission_launch_failed), hint("startup-wired-permission"))
        assertEquals(activity.getString(R.string.settings_location_permission_launch_failed), hint("startup-location-permission"))
        val area = page.view.findViewWithTag<ComposeView>("connection_hints")
        assertSame(area, (area.parent as android.widget.LinearLayout).getChildAt(0))
    }

    private inline fun withBluetoothEnabled(block: () -> Unit) {
        val platformAdapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val wasEnabled = platformAdapter.isEnabled
        val adapter = shadowOf(platformAdapter)
        try {
            adapter.setEnabled(true)
            page.refresh()
            block()
        } finally {
            adapter.setEnabled(wasEnabled)
        }
    }

    @Test fun pageHintsHideWhenEmptyDeduplicateAndReturnInPriorityOrder() {
        // Drive the actual page aggregator while keeping the rest of the page mounted.
        val hintField = org.robolectric.util.ReflectionHelpers.getField<MutableMap<String, String>>(page, "hintMessages")
        val putHint = BrowserMainSettingsMenu::class.java.getDeclaredMethod("putHint", String::class.java, String::class.java)
            .apply { isAccessible = true }
        fun put(cause: String, message: String?) { putHint.invoke(page, cause, message) }
        for (cause in hintField.keys.toList()) put(cause, null)
        val area = page.view.findViewWithTag<ComposeView>("connection_hints")
        assertEquals(View.GONE, area.visibility)

        put("browser-open", "Same message")
        put("network", "Network message")
        put("session", "Same message")
        assertEquals(View.VISIBLE, area.visibility)
        assertEquals("Same message", hint("session"))
        assertEquals("Network message", hint("network"))
        assertNull("Lower-priority duplicate is suppressed", hint("browser-open"))
        assertEquals(listOf("Same message", "Network message"), renderedHints())
        val sessionTop = compose.onNodeWithTag("connection_hint:session", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.top
        val networkTop = compose.onNodeWithTag("connection_hint:network", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(sessionTop < networkTop)

        put("session", null)
        assertEquals("Same message", hint("browser-open"))
        put("network", null)
        put("browser-open", null)
        assertEquals(View.GONE, area.visibility)
        put("network", "Network restored")
        assertEquals(View.VISIBLE, area.visibility)
        assertEquals("Network restored", hint("network"))
    }

    @Config(shadows = [DisabledHotspot::class])
    @Test fun setupOnlyKeepsNetworkHintAtTopWithoutOtherPageHints() {
        val setupPage = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, setupOnly = true)
        try {
            activity.setContentView(setupPage.view)
            setupPage.refreshNetwork()
            val area = setupPage.view.findViewWithTag<ComposeView>("connection_hints")
            val content = setupPage.view as android.widget.LinearLayout
            assertSame("Setup page-wide messages are first", area, content.getChildAt(0))
            assertEquals(activity.getString(R.string.settings_hint_hotspot_off), hint("network", setupPage))
            assertEquals("Setup should not gain unrelated page hints", 1, renderedHints(setupPage).size)
            setupPage.showNetworkConfigurationError(R.string.settings_network_pending_invalid)
            assertEquals(activity.getString(R.string.settings_network_pending_invalid), hint("network-config", setupPage))
            assertSame("Configuration errors stay at the page top", area, content.getChildAt(0))
            setupPage.showNetworkConfigurationError(null)
            assertNull(hint("network-config", setupPage))
        } finally {
            setupPage.dispose()
        }
    }

    @Test fun staleFailureDoesNotSurviveBrowserLossOrSuccessfulConnection() {
        page.update("Failed", false, problem = BrowserConnectionProblem.FAILED)
        fun visibleFailure() = renderedHints().contains(activity.getString(R.string.settings_hint_failed))
        assertTrue(visibleFailure())
        page.update("Failed", false, browserReady = false, problem = BrowserConnectionProblem.FAILED)
        assertFalse(visibleFailure())
        page.update("Connected", true, problem = BrowserConnectionProblem.FAILED)
        assertFalse(visibleFailure())
        assertFalse(renderedHints().any {
            it == activity.getString(R.string.settings_hint_hotspot_unknown) ||
                it == activity.getString(R.string.settings_hint_wifi_unknown)
        })
        page.update("Waiting", false, browserReady = false, problem = BrowserConnectionProblem.USB_DEVICE)
        assertTrue(renderedHints().contains(activity.getString(R.string.requesting_iphone_usb_permission)))
    }

    @Test fun invalidDraftErrorStaysAtTheEditedFieldWithoutReplacingSessionState() {
        page.update("Connected", true)
        val error = activity.getString(R.string.settings_network_android_hotspot_name_required)
        setLanText("network-ssid", "")
        compose.onNodeWithText(error).assertDoesNotExist()
        settleEdits()
        compose.onNodeWithText(error).assertExists()
        assertEquals("Connected | AirPlay stopped", page.status.text.toString())
        assertFalse(renderedHints().contains(error))
        setLanText("network-ssid", "Repaired name")
        compose.onNodeWithText(error).assertDoesNotExist()
    }

    /** Wait for the rendered node to catch up with the host's latest hint state. */
    private fun hint(cause: String, currentPage: BrowserMainSettingsMenu = page): String? {
        val host = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(currentPage, "hints")
        val expected = host.messages.firstOrNull { it.first == cause }?.second
        val tag = "connection_hint:$cause"
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = runCatching { compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes() }.getOrNull()
            if (expected == null) nodes != null && nodes.isEmpty()
            else nodes?.singleOrNull()?.let { node ->
                node.config.contains(SemanticsProperties.Text) &&
                    node.config[SemanticsProperties.Text].joinToString("") { it.text } == expected
            } == true
        }
        if (expected != null) {
            val node = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
        }
        return expected
    }

    private fun renderedHints(currentPage: BrowserMainSettingsMenu = page): List<String> {
        val host = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(currentPage, "hints")
        return host.messages.map { (cause, _) -> requireNotNull(hint(cause, currentPage)) }
    }

    private fun showSettingsWindow() {
        controller.visible()
        // Robolectric attaches this Activity but leaves its window marked GONE.
        val attachInfo = org.robolectric.util.ReflectionHelpers.getField<Any>(page.view, "mAttachInfo")
        org.robolectric.util.ReflectionHelpers.setField(attachInfo, "mWindowVisibility", View.VISIBLE)
        assertTrue(page.view.isAttachedToWindow && page.view.isShown)
    }

    private fun assertNoManualConnection() {
        assertFalse(views().filterIsInstance<Button>().any { it.text == activity.getString(R.string.settings_carplay_reconnect) })
    }

    private fun settleEdits() { compose.runOnIdle { scheduler.advance(401) }; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(401)) }
    private fun selectSecurity(index: Int) {
        awaitLanFields()
        compose.onNodeWithTag("network-security").performClick()
        val option = "network-security-${ManualHotspotSecurity.entries[index].name}"
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(option)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag(option).performClick()
        awaitLanFields()
    }
    private fun choose(source: BrowserConnectionDraft.Source) {
        awaitSourceButtons()
        compose.onNodeWithTag(sourceTag(source)).performClick()
        awaitLanFields()
        assertSourceSelection(source)
    }
    private fun awaitLanFields() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1
    }
    private fun setLanText(tag: String, value: String) {
        awaitLanFields()
        compose.onNodeWithTag(tag).performTextReplacement(value)
    }
    private fun lanText(tag: String): String =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun sourceTag(source: BrowserConnectionDraft.Source) = "network-source-${source.name}"
    private fun awaitSourceButtons() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        BrowserConnectionDraft.Source.entries.all { source ->
            compose.onAllNodes(hasTestTag(sourceTag(source))).fetchSemanticsNodes().size == 1
        }
    }
    private fun assertSourceSelection(selected: BrowserConnectionDraft.Source) {
        for (source in BrowserConnectionDraft.Source.entries) {
            val node = compose.onNodeWithTag(sourceTag(source)).fetchSemanticsNode()
            assertEquals(Role.RadioButton, node.config[SemanticsProperties.Role])
            assertEquals(source == selected, node.config[SemanticsProperties.Selected])
        }
    }
    private fun carLabel(): String = activity.getString(R.string.settings_car_bluetooth_choose) + " · " +
        (CarBluetoothPreference.name(activity) ?: activity.getString(R.string.settings_car_bluetooth_none))

    private fun assertIphoneState(expected: String) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val nodes = compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes()
        nodes.size == 1 && nodes.single().config.contains(SemanticsProperties.Text) &&
            nodes.single().config[SemanticsProperties.Text].joinToString("") { it.text } ==
                activity.getString(R.string.choose_iphone) + " · " + expected
    }

    private fun carOption() = SemanticsMatcher("one local synthetic car option") { node ->
        node.config.contains(SemanticsProperties.TestTag) &&
            node.config[SemanticsProperties.TestTag].startsWith("car-bluetooth-picker-option:")
    }

    private fun openCarPicker(expectOption: Boolean) {
        val prior = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.hasWindowFocus() &&
                compose.onAllNodes(hasText(carLabel())).fetchSemanticsNodes().size == 1
        }
        clickCarPicker()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size == 1 &&
                ShadowDialog.getShownDialogs().count { it.isShowing && it !in prior } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in prior }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val count = compose.onAllNodes(carOption()).fetchSemanticsNodes().size
            decor.hasWindowFocus() && (if (expectOption) count == 1 else count == 0) &&
                compose.onAllNodes(hasTestTag("car-bluetooth-picker-settings")).fetchSemanticsNodes().size == 1
        }
    }

    private fun iphoneOption() = SemanticsMatcher("one local iPhone option") { node ->
        node.config.contains(SemanticsProperties.TestTag) &&
            node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
    }

    private fun openIphonePicker(expectOption: Boolean) {
        val priorDialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.hasWindowFocus() &&
                compose.onAllNodes(hasTestTag("iphone_choose_action")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("iphone_choose_action").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size == 1
        }
        val activeDialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }
        check(activeDialogs.size == 1) {
            "Dialog precondition: active=${activeDialogs.size}, prior=${priorDialogs.size}, new=${activeDialogs.count { it !in priorDialogs }}"
        }
        val decor = requireNotNull(activeDialogs.single().window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        var focused = false
        var options = -1
        var settings = -1
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                focused = decor.hasWindowFocus()
                options = compose.onAllNodes(iphoneOption()).fetchSemanticsNodes().size
                settings = compose.onAllNodes(hasTestTag("iphone-picker-settings")).fetchSemanticsNodes().size
                focused && if (expectOption) options == 1 else settings == 1
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val ownerPresent = runCatching { ReflectionHelpers.getField<Any?>(page, "iphoneOwner") != null }.getOrNull()
            val devices = runCatching { activity.getSystemService(BluetoothManager::class.java).adapter.bondedDevices }.getOrNull()
            val bondedCount = runCatching { devices?.count { it.bondState == BluetoothDevice.BOND_BONDED } }.getOrNull() ?: -1
            val progressCount = runCatching { compose.onAllNodes(SemanticsMatcher("progress") { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
                .fetchSemanticsNodes().size }.getOrDefault(-1)
            val dialogs = runCatching { compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size }.getOrDefault(-1)
            val processor = runCatching { pickerDiagnostic.snapshot() }.getOrDefault("unavailable")
            val session = pickerDiagnostic.sessionSnapshot(page)
            throw AssertionError("Picker timeout: focused=$focused, options=$options, settings=$settings, dialogs=$dialogs, " +
                "progress=$progressCount, bondedCount=$bondedCount, pageShown=${page.view.isShown}, ownerPresent=$ownerPresent, " +
                "processor=$processor, session=$session", failure)
        }
    }

    private fun awaitCarButton() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasText(carLabel())).fetchSemanticsNodes().size == 1
    }

    private fun awaitCarFeedback() = compose.waitUntil(5_000) {
        // A2UI dispatches actions outside Compose's idle tracking.
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasTestTag("local-action-feedback")).fetchSemanticsNodes().size == 1
    }

    private fun clickCarPicker() {
        awaitCarButton()
        compose.onNodeWithText(carLabel()).performClick()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun carBluetoothDisabledFeedbackIsBelowItsButtonAndRetiresWhenEnabledOrHidden() {
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(false)
        clickCarPicker()
        awaitCarFeedback()
        compose.onNodeWithTag("local-action-feedback").assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_enable)).assertExists()
        val action = compose.onNodeWithText(carLabel()).fetchSemanticsNode()
        val result = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue("Feedback follows the action", result.boundsInWindow.top >= action.boundsInWindow.bottom)
        shadowOf(adapter).setEnabled(true)
        page.refresh()
        compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()
        shadowOf(adapter).setEnabled(false)
        clickCarPicker()
        awaitCarFeedback()
        compose.onNodeWithTag("local-action-feedback").assertExists()
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        page.refresh()
        compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        awaitCarButton()
        compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()
    }

    @Test @Config(sdk = [33])
    fun carBluetoothRequestsPermissionInsteadOfReportingDisabled() {
        val permission = android.Manifest.permission.BLUETOOTH_CONNECT
        val wasGranted = activity.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        var requested: List<String>? = null
        try {
            shadowOf(activity).denyPermissions(permission)
            page.dispose()
            page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity),
                { requested = it.toList() }, {}, {})
            activity.setContentView(page.view)
            clickCarPicker()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                requested != null
            }
            assertEquals(listOf(permission), requested)
            compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()
        } finally {
            if (wasGranted) shadowOf(activity).grantPermissions(permission) else shadowOf(activity).denyPermissions(permission)
        }
    }

    @Test fun unknownBluetoothAdapterDoesNotClaimItIsDisabled() {
        page.dispose()
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            carBluetoothAdapter = { null })
        activity.setContentView(page.view)
        clickCarPicker()
        awaitCarFeedback()
        compose.onNodeWithTag("local-action-feedback").assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_access_unavailable)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_car_bluetooth_enable)).assertDoesNotExist()
    }

    @Test fun carLabelTracksRapidChangesAndChangesWhileHidden() {
        compose.runOnUiThread {
            CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:01", "First")
            page.refresh()
            CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:02", "Second")
            page.refresh()
        }
        awaitCarButton()
        compose.onNodeWithText(carLabel()).assertExists()
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        page.refresh()
        compose.runOnUiThread {
            CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:03", "Third")
            page.refresh()
            CarBluetoothPreference.save(activity, "AA:BB:CC:DD:EE:04", "Fourth")
            page.refresh()
        }
        BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        page.refresh()
        awaitCarButton()
        compose.onNodeWithText(carLabel()).assertExists()
    }

    private fun button(id: Int) = views().filterIsInstance<Button>().single { it.text == activity.getString(id) }
    private fun awaitBootControl() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasText(activity.getString(R.string.settings_browser_boot_connect))).fetchSemanticsNodes().size == 1
    }
    private fun modeView() = org.robolectric.util.ReflectionHelpers
        .getField<A2uiCarPlayModeView>(page, "connectionMode").view
    private fun awaitModeButton() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1
    }
    private fun views(): Sequence<View> {
        if (page.view.isAttachedToWindow) {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1
            }
        }
        return descendants(page.view)
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
