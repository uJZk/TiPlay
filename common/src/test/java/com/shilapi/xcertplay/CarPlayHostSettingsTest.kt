package com.shilapi.xcertplay

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.RadioButton
import android.widget.TextView
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.*
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedConstruction
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.android.util.concurrent.PausedExecutorService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayHostSettingsTest {
    private lateinit var activity: CarPlayHostActivity
    private lateinit var controllers: MockedConstruction<CarPlayController>

    @Before fun setUp() {
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        controllers = mockConstruction(CarPlayController::class.java)
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        setField("teardownExecutor", PausedExecutorService())
        setField("airPlayIdentity", AirPlayIdentity.generate())
        val sizeClass = Class.forName("com.shilapi.xcertplay.CarPlayHostActivity\$DisplaySize")
        val size = sizeClass.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(1920, 990)
        setField("activeDisplaySize", size)
        CarPlayBackgroundSession::class.java.getDeclaredField("owner").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, activity)
        AirPlayPersistence.saveMfiTarget(activity, MfiTarget.USB_CH341)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.WIFI_P2P)
        invoke("loadPersistedSettings")
        invoke("buildContentView")
    }

    @After fun tearDown() {
        // Tests that invoke onResume directly must also release its diagnostic host.
        DiagnosticLogActions.hostPaused(activity)
        (field("shuttingDown") as AtomicBoolean).set(true)
        (field("mainHandler") as Handler).removeCallbacksAndMessages(null)
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
        CarPlayBackgroundSession.clear()
        controllers.close()
    }

    @Test fun configuredFingerCountsOpenTheMountedMenuWithoutLeavingCarPlay() {
        assertEquals(3, AirPlayPersistence.loadSettingsGestureFingers(activity))
        for (fingers in 2..4) {
            AirPlayPersistence.saveSettingsGestureFingers(activity, fingers)
            invoke("loadPersistedSettings")
            gesture(fingers)
            assertTrue(field("menuOpen") as Boolean)
            assertEquals(View.VISIBLE, menu().visibility)
            assertNotNull(menu().parent)
            assertEquals(View.GONE, (field("gestureOverlay") as View).visibility)
            assertNull(shadowOf(activity).nextStartedActivity)
            invoke("cancelSettingsEdits")
        }
    }

    @Test fun wrongFingerCountsAndNonDownwardSwipesDoNotOpenTheMenu() {
        for (configured in 2..4) {
            AirPlayPersistence.saveSettingsGestureFingers(activity, configured)
            invoke("loadPersistedSettings")
            for (actual in 2..4) {
                if (actual == configured) continue
                gesture(actual)
                assertFalse(field("menuOpen") as Boolean)
            }
            gesture(configured, x = 1000f, y = 130f)
            assertFalse(field("menuOpen") as Boolean)
            gesture(configured, y = -500f)
            assertFalse(field("menuOpen") as Boolean)
        }
    }

    @Test fun optedInUpwardGestureRevealsBarsWithoutOpeningSettingsAndDownwardGestureKeepsWorking() {
        setField("temporarySystemBarsEnabled", true)
        invoke("applyFullscreenMode")
        gesture(3, y = -500f)
        assertFalse(field("menuOpen") as Boolean)
        assertTrue(field("temporarySystemBarsVisible") as Boolean)
        assertTrue(AirPlayPersistence.loadHideTopBar(activity))
        assertTrue(AirPlayPersistence.loadHideBottomBar(activity))
        gesture(3)
        assertTrue(field("menuOpen") as Boolean)
        assertFalse(field("temporarySystemBarsVisible") as Boolean)
    }

    @Test fun releasingFingersAfterBarPeekCannotGenerateStrayCarPlayTouches() {
        val controller = mock(CarPlayController::class.java)
        setField("controller", controller)
        setField("temporarySystemBarsEnabled", true)
        touch(MotionEvent.ACTION_DOWN, 1, 100f)
        touch(MotionEvent.ACTION_POINTER_DOWN, 2, 100f)
        touch(MotionEvent.ACTION_POINTER_DOWN, 3, 100f)
        touch(MotionEvent.ACTION_MOVE, 3, -300f)
        assertTrue(field("temporarySystemBarsVisible") as Boolean)
        touch(MotionEvent.ACTION_POINTER_UP, 3, -300f)
        touch(MotionEvent.ACTION_UP, 1, -300f)
        assertEquals(false, field("gestureSequenceActive"))
        // Exactly one empty-release when gesture tracking started; no mismatched CarPlay UP.
        org.mockito.Mockito.verify(controller, org.mockito.Mockito.times(1)).sendTouch(emptyList())
    }

    @Test fun temporaryBarsSettingIsStagedInFullscreenSettingsAndDiscardable() {
        AirPlayPersistence.saveTemporarySystemBars(activity, false)
        invoke("loadPersistedSettings")
        assertEquals(false, field("temporarySystemBarsEnabled"))
        invoke("openSettingsMenu")
        val controls = invoke("buildFullscreenSection") as ViewGroup
        views(controls).filterIsInstance<Switch>()
            .single { it.contentDescription == activity.getString(R.string.temporary_system_bars_description) }
            .performClick()
        assertEquals(true, field("temporarySystemBarsEnabled"))
        assertFalse(AirPlayPersistence.loadTemporarySystemBars(activity))
        invoke("cancelSettingsEdits")
        assertEquals(false, field("temporarySystemBarsEnabled"))
        invoke("openSettingsMenu")
        setField("temporarySystemBarsEnabled", true)
        invoke("persistMenuSettings")
        invoke("loadPersistedSettings")
        assertTrue(AirPlayPersistence.loadTemporarySystemBars(activity))
        assertEquals(true, field("temporarySystemBarsEnabled"))
    }

    @Test fun liftingAFingerCancelsTrackingUntilTheNextGesture() {
        touch(MotionEvent.ACTION_DOWN, 1, 100f)
        touch(MotionEvent.ACTION_POINTER_DOWN, 2, 100f)
        touch(MotionEvent.ACTION_POINTER_DOWN, 3, 100f)
        touch(MotionEvent.ACTION_POINTER_UP, 3, 100f)
        touch(MotionEvent.ACTION_POINTER_DOWN, 3, 100f)
        touch(MotionEvent.ACTION_MOVE, 3, 700f)
        assertFalse(field("menuOpen") as Boolean)
        touch(MotionEvent.ACTION_UP, 1, 700f)
        gesture(3)
        assertTrue(field("menuOpen") as Boolean)
    }

    @Test fun additionalSettingsRetainPreviewWithoutRestartingTheSession() {
        val controller = attachController()
        invoke("openSettingsMenu")
        val original = AirPlayPersistence.loadDisplayScalePercent(activity)
        setField("displayScalePercent", 30)
        setField("displayScaleTenths", 3)
        additionalSettingsButton().performClick()
        assertTrue(field("menuOpen") as Boolean)
        assertNotNull(field("settingsBaseline"))
        assertEquals(30, field("displayScalePercent"))
        assertEquals(original, AirPlayPersistence.loadDisplayScalePercent(activity))
        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(DiPlayActivity::class.java.name, intent.component!!.className)
        assertEquals("settings", intent.getStringExtra("page"))
        assertEquals(SettingsCategory.ADVANCED, CarPlaySettingsNavigation.category(intent))
    }

    @Test fun cancellingSettingsOpenedFromHomeDoesNotStartAConnection() {
        setField("settingsOnlyLaunch", true)
        invoke("openSettingsMenu")
        invoke("cancelSettingsEdits")
        assertTrue(activity.isFinishing)
        assertTrue(controllers.constructed().isEmpty())
    }

    @Test fun returningFromAdditionalSettingsKeepsUnsavedHostPreferences() {
        attachController()
        invoke("openSettingsMenu")
        setField("displayScalePercent", 30)
        setField("displayScaleTenths", 3)
        setField("advancedAudioChannelMappingSupported", true)
        setField("advancedAudioChannelMapping", true)
        additionalSettingsButton().performClick()
        invoke("onResume")
        assertEquals(30, field("displayScalePercent"))
        assertTrue(field("advancedAudioChannelMapping") as Boolean)
        assertTrue(field("menuOpen") as Boolean)
        invoke("cancelSettingsEdits")
        assertEquals(AirPlayPersistence.loadDisplayScalePercent(activity), field("displayScalePercent"))
    }

    @Test fun savedAdvancedValuesSurviveReturningSavingAndCancellingTheMainMenu() {
        val controller = attachController()
        `when`(controller.phoneBrowserMode()).thenReturn(true)
        invoke("openSettingsMenu")
        setField("manualHotspotSsid", "Unsaved hotspot")
        AirPlayPersistence.saveFps(activity, 35)
        AirPlayPersistence.saveHevcEnabled(activity, false)
        AirPlayPersistence.saveRightHandDrive(activity, true)
        AirPlayPersistence.saveSettingsGestureFingers(activity, 4)
        invoke("onResume")
        assertEquals("Unsaved hotspot", field("manualHotspotSsid"))
        assertEquals(35, field("fps"))
        assertFalse(field("hevcEnabled") as Boolean)
        assertTrue(field("rightHandDrive") as Boolean)
        assertEquals(4, field("gestureFingerCount"))
        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
        invoke("persistMenuSettings")
        assertEquals(35, AirPlayPersistence.loadFps(activity))
        assertFalse(AirPlayPersistence.loadHevcEnabled(activity))
        AirPlayPersistence.saveFps(activity, 60)
        invoke("cancelSettingsEdits")
        assertEquals(60, field("fps"))
        assertEquals(60, AirPlayPersistence.loadFps(activity))
        assertTrue(AirPlayPersistence.loadRightHandDrive(activity))
        assertEquals(4, AirPlayPersistence.loadSettingsGestureFingers(activity))
    }

    @Test fun openingAndCancellingKeepsTheCurrentControllerAndRestoresControls() {
        val controller = attachController()
        invoke("openSettingsMenu")
        val original = AirPlayPersistence.loadDisplayScaleTenths(activity)
        setField("displayScalePercent", 30)
        setField("displayScaleTenths", 3)
        gestureButton().performClick()
        assertEquals(3, AirPlayPersistence.loadSettingsGestureFingers(activity))
        invoke("cancelSettingsEdits")
        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
        assertEquals(original, field("displayScaleTenths"))
        assertEquals(3, field("gestureFingerCount"))
        invoke("openSettingsMenu")
        assertEquals(original * 10, field("displayScalePercent"))
        assertEquals(activity.getString(R.string.settings_gesture_fingers, 3), gestureButton().text)
    }

    @Test fun customResolutionSurvivesCancelAndUnrelatedSettingsSave() {
        for (percent in listOf(73, 157, 160)) {
            AirPlayPersistence.saveDisplayScalePercent(activity, percent)
            invoke("openSettingsMenu")
            assertEquals(percent, field("displayScalePercent"))
            assertFalse(views(menu()).filterIsInstance<SeekBar>().any { it.max == CarPlayDisplayScale.MAX_PERCENT - CarPlayDisplayScale.MIN_PERCENT })
            invoke("cancelSettingsEdits")
            assertEquals(percent, field("displayScalePercent"))
            assertEquals(percent, AirPlayPersistence.loadDisplayScalePercent(activity))
            invoke("openSettingsMenu")
            invoke("persistMenuSettings")
            assertEquals(percent, AirPlayPersistence.loadDisplayScalePercent(activity))
            invoke("cancelSettingsEdits")
        }
    }

    @Test fun resolutionSliderAndItsEndpointLabelsAreHidden() {
        invoke("openSettingsMenu")
        val labels = views(menu()).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertFalse(labels.contains(activity.getString(R.string.custom_resolution_summary, 30)))
        assertFalse(labels.contains(activity.getString(R.string.custom_resolution_summary, 160)))
        assertFalse(labels.contains("2.0x"))
    }

    @Test fun browserMenuKeepsEditableHotspotFieldsAndHidesInapplicableControls() {
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Manual hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "manual123")
        invoke("openSettingsMenu")
        val fields = views(menu()).filterIsInstance<android.widget.EditText>().toList()
        assertTrue(fields.any { it.text.toString() == "Manual hotspot" })
        assertTrue(fields.any { it.text.toString() == "manual123" })
        val labels = views(menu()).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        for (id in listOf(R.string.wi_fi_p2p_5_ghz, R.string.resolution, R.string.advanced_audio_channel_mapping,
            R.string.report_location_to_iphone, R.string.hide_top_bar, R.string.hide_bottom_bar)) {
            assertFalse("Hidden setting: ${activity.getString(id)}", labels.contains(activity.getString(id)))
        }
        for (id in listOf(R.string.band, R.string.channel_0_auto, R.string.airplay_icon, R.string.wireless_carplay, R.string.auto_start_on_boot)) {
            assertFalse(labels.contains(activity.getString(id)))
        }
        assertEquals(1, labels.count { it == activity.getString(R.string.connect_when_diplay_opens) })
        assertEquals(1, labels.count { it == activity.getString(R.string.settings_browser_link_copy) })
        assertTrue(labels.indexOfFirst { it.startsWith(activity.getString(R.string.settings_hotspot_address_method)) } <
            labels.indexOfFirst { it.startsWith(activity.getString(R.string.settings_iphone_connection_mode)) })
        assertTrue(labels.indexOf(activity.getString(R.string.settings_hotspot_read)) < labels.indexOf(activity.getString(R.string.hotspot_ssid)))
        for (id in listOf(R.string.mfi_certificate_signing_target, R.string.manufacturer, R.string.model,
            R.string.oem_label, R.string.settings_hevc_experimental, R.string.debug_logs)) {
            assertFalse("Hidden from main settings: ${activity.getString(id)}", labels.contains(activity.getString(id)))
        }
        assertFalse(labels.any { it.startsWith(activity.getString(R.string.frame_rate) + " · ") })
        assertFalse(labels.any { it.startsWith(activity.getString(R.string.settings_gesture_fingers_label)) })
        assertFalse(labels.any { it.startsWith("More ") })
        assertTrue(labels.contains(activity.getString(R.string.settings_hotspot_read)))
        assertTrue(labels.contains(activity.getString(R.string.settings_advanced)))
        assertFalse(labels.contains(activity.getString(R.string.hevc_software_decoder)))
        assertFalse(labels.contains(activity.getString(R.string.debug_logs)))
        val summary = field("resolutionPreviewView") as TextView
        assertTrue(summary.text.contains(activity.getString(R.string.settings_browser_canvas)))
        assertFalse(summary.text.contains(activity.getString(R.string.preview_fullscreen)))
        assertFalse(summary.text.contains(activity.getString(R.string.preview_location_reporting)))
        val headings = listOf(R.string.settings_main, R.string.connection, R.string.settings_startup_and_connection, R.string.settings_advanced)
            .map { labels.indexOf(activity.getString(it)) }
        assertTrue(headings.all { it >= 0 })
        assertEquals(headings.sorted(), headings)
    }


    @Test fun hotspotImportAppearsOnlyForTheLocalHotspotBackend() {
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        invoke("openSettingsMenu")
        val read = views(menu()).filterIsInstance<Button>().single {
            it.text == activity.getString(R.string.settings_hotspot_read)
        }
        val controls = read.parent as View
        assertEquals(View.VISIBLE, controls.visibility)
        views(menu()).filterIsInstance<RadioButton>().single { it.tag == WirelessHotspotMode.EXISTING_WIFI }.performClick()
        assertEquals(View.GONE, controls.visibility)
        views(menu()).filterIsInstance<RadioButton>().single { it.tag == WirelessHotspotMode.MANUAL }.performClick()
        assertEquals(View.VISIBLE, controls.visibility)
    }

    @Test fun iphoneConnectionChoiceUsesTheDraftAndCancelKeepsTheSavedMode() {
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("openSettingsMenu")
        val choice = views(menu()).filterIsInstance<Button>().single {
            it.text.toString().startsWith(activity.getString(R.string.settings_iphone_connection_mode) + " · ")
        }
        choice.performClick()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        val list = dialog.listView
        list.performItemClick(list.adapter.getView(1, null, list), 1, 1L)
        assertFalse(field("wirelessEnabled") as Boolean)
        assertTrue(AirPlayPersistence.loadWirelessEnabled(activity))
        assertTrue(choice.text.toString().endsWith(activity.getString(R.string.default_connection_usb)))
        invoke("cancelSettingsEdits")
        assertTrue(field("wirelessEnabled") as Boolean)
        assertTrue(AirPlayPersistence.loadWirelessEnabled(activity))
    }


    @Test fun usbModeSavesWithoutRequiringHiddenWifiCredentials() {
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "")
        invoke("openSettingsMenu")
        setField("wirelessEnabled", false)
        invoke("saveSettingsAndReconnect")
        assertFalse(AirPlayPersistence.loadWirelessEnabled(activity))
        assertFalse(DiPlayPreferences.autoConnectWireless(activity))
        assertFalse(field("menuOpen") as Boolean)
    }

    @Test fun headUnitFrameRateUsesADraftUntilSaveAndReconnectAndCancelRestoresIt() {
        useHeadUnitMode(activity)
        AirPlayPersistence.saveFps(activity, 60)
        invoke("loadPersistedSettings")
        invoke("openSettingsMenu")
        fun chooseThirty() {
            views(menu()).filterIsInstance<Button>()
                .first { it.text.toString().startsWith(activity.getString(R.string.frame_rate) + " · ") }
                .performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            dialog.listView.performItemClick(View(activity), 0, 0)
        }
        chooseThirty()
        assertEquals(30, field("fps"))
        assertEquals(60, AirPlayPersistence.loadFps(activity))
        invoke("cancelSettingsEdits")
        assertEquals(60, field("fps"))
        invoke("openSettingsMenu")
        chooseThirty()
        invoke("saveSettingsAndReconnect")
        assertEquals(30, AirPlayPersistence.loadFps(activity))
    }

    @Test fun resumingWithTheMenuOpenPreservesUnsavedConnectionEdits() {
        invoke("openSettingsMenu")
        setField("wirelessHotspotMode", WirelessHotspotMode.MANUAL)
        setField("manualHotspotSsid", "Draft hotspot")
        setField("mfiTarget", MfiTarget.LOCAL)
        invoke("onResume")
        assertEquals(WirelessHotspotMode.MANUAL, field("wirelessHotspotMode"))
        assertEquals("Draft hotspot", field("manualHotspotSsid"))
        assertEquals(MfiTarget.LOCAL, field("mfiTarget"))
        invoke("cancelSettingsEdits")
        assertEquals(WirelessHotspotMode.WIFI_P2P, field("wirelessHotspotMode"))
        assertEquals(MfiTarget.USB_CH341, field("mfiTarget"))
    }

    @Test fun savingPersistsSettingsAndRestartsOnce() {
        attachController()
        invoke("openSettingsMenu")
        setField("displayScalePercent", 30)
        setField("displayScaleTenths", 3)
        gestureButton().performClick()
        invoke("saveSettingsAndReconnect")
        assertFalse(field("menuOpen") as Boolean)
        assertEquals(CarPlayDisplayScale.MIN_TENTHS, AirPlayPersistence.loadDisplayScaleTenths(activity))
        assertEquals(4, AirPlayPersistence.loadSettingsGestureFingers(activity))
        assertEquals(1, field("restartGeneration"))
        assertTrue(field("handshakeResetInProgress") as Boolean)
    }

    @Test fun failedStartupWhileMenuIsOpenRecoversOnCancel() {
        attachController()
        invoke("openSettingsMenu")
        report(CarPlayStatus.Failed("Authentication failed"))
        assertEquals(0, field("restartGeneration"))
        invoke("cancelSettingsEdits")
        assertEquals(1, field("restartGeneration"))
    }

    @Test fun transportLossWhileMenuIsOpenRecoversOnCancel() {
        attachController()
        invoke("openSettingsMenu")
        val listener = activity.javaClass.getDeclaredMethod("createSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, 0) as AirPlaySessionListener
        listener.onTransportError("transport lost")
        invoke("cancelSettingsEdits")
        assertEquals(1, field("restartGeneration"))
    }

    @Test fun wifiResetFailureRequiresManualRecoveryAfterCancel() {
        attachController()
        invoke("openSettingsMenu")
        report(CarPlayStatus.Failed("Wi-Fi needs a reset", wifiResetRequired = true))
        invoke("cancelSettingsEdits")
        assertEquals(View.VISIBLE, (field("wifiRecoveryButton") as View).visibility)
        assertEquals(0, field("restartGeneration"))
        assertFalse(field("reconnectScheduled") as Boolean)
    }

    @Test fun savingWirelessAfterWifiResetFailureStillRequiresManualRecovery() {
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("openSettingsMenu")
        report(CarPlayStatus.Failed("Wi-Fi needs a reset", wifiResetRequired = true))
        invoke("saveSettingsAndReconnect")
        assertEquals(View.VISIBLE, (field("wifiRecoveryButton") as View).visibility)
        assertEquals(0, field("restartGeneration"))
    }

    @Test fun savingWiredModeAfterWifiResetFailureRestartsWithTheNewSettings() {
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("openSettingsMenu")
        report(CarPlayStatus.Failed("Wi-Fi needs a reset", wifiResetRequired = true))
        setField("wirelessEnabled", false)
        invoke("saveSettingsAndReconnect")
        assertFalse(AirPlayPersistence.loadWirelessEnabled(activity))
        assertEquals(1, field("restartGeneration"))
    }

    @Test fun staleFailureDoesNotRestartWhenTheMenuCloses() {
        val controller = attachController()
        invoke("openSettingsMenu")
        report(CarPlayStatus.Failed("old failure"), generation = -1)
        invoke("cancelSettingsEdits")
        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
    }

    @Test fun authenticationChoicesOnlyExposeLocalAndCh341() {
        useHeadUnitMode(activity)
        invoke("openSettingsMenu")
        val options = views(menu()).filterIsInstance<RadioButton>().filter { it.tag is MfiTarget }.toList()
        assertEquals(listOf(MfiTarget.LOCAL, MfiTarget.USB_CH341), options.map { it.tag })
        options.first().performClick()
        invoke("cancelSettingsEdits")
        assertEquals(MfiTarget.USB_CH341, AirPlayPersistence.loadMfiTarget(activity))
        assertEquals(MfiTarget.USB_CH341, field("mfiTarget"))
    }

    @Test fun selectingLocalWithoutIdentityKeepsTheMenuAndSavedUsbChoice() {
        attachController()
        invoke("openSettingsMenu")
        views(menu()).filterIsInstance<RadioButton>().first { it.tag == MfiTarget.LOCAL }.performClick()
        invoke("saveSettingsAndReconnect")
        assertTrue(field("menuOpen") as Boolean)
        assertEquals(MfiTarget.USB_CH341, AirPlayPersistence.loadMfiTarget(activity))
        assertEquals(View.VISIBLE, (field("mfiErrorView") as View).visibility)
        assertEquals(0, field("restartGeneration"))
    }

    @Test fun switchingToUsbPersistsAndPassesUsbToTheRuntime() {
        AirPlayPersistence.saveMfiTarget(activity, MfiTarget.LOCAL)
        attachController()
        invoke("openSettingsMenu")
        views(menu()).filterIsInstance<RadioButton>().first { it.tag == MfiTarget.USB_CH341 }.performClick()
        invoke("saveSettingsAndReconnect")
        assertFalse(field("menuOpen") as Boolean)
        assertEquals(MfiTarget.USB_CH341, AirPlayPersistence.loadMfiTarget(activity))
        val config = invoke("createRuntimeConfig") as CarPlayRuntimeConfig
        assertEquals(MfiTarget.USB_CH341, config.mfiTarget)
        assertEquals(listOf(com.shilapi.xcertplay.transport.UsbDeviceId(0x1a86, 0x5512)), config.ch341Devices)
        assertEquals(1, field("restartGeneration"))
    }

    @Test fun phoneBrowserModeKeepsBydVehicleDataAndOutputsOutOfTheRuntime() {
        useHeadUnitMode(activity)
        com.shilapi.xcertplay.hud.BydOutputSettings.setBatteryToIphone(activity, true)
        com.shilapi.xcertplay.hud.BydOutputSettings.setWheelSpeedToIphone(activity, true)
        setField("locationReportingEnabled", true)
        val headUnit = invoke("createRuntimeConfig") as CarPlayRuntimeConfig
        assertTrue(headUnit.headUnitIntegrations)
        assertTrue(headUnit.identification.vehicleStatusEnabled)
        assertTrue(headUnit.identification.vehicleSpeedEnabled)

        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        val phone = invoke("createRuntimeConfig") as CarPlayRuntimeConfig
        assertFalse(phone.headUnitIntegrations)
        assertFalse(phone.identification.vehicleStatusEnabled)
        assertFalse(phone.identification.vehicleSpeedEnabled)
        assertTrue(phone.locationReportingEnabled)
    }

    @Test fun aRunningSessionKeepsTheRunModeItConnectedWithUntilTheNextConnection() {
        AirPlayPersistence.saveClusterMapEnabled(activity, true)
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        val sink = mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java)
        val main = mock(android.view.Surface::class.java)
        setField("sink", sink)
        try {
            assertFalse(invoke("clusterMapEnabled") as Boolean)
            // A head-unit session keeps its dashboard stream: it must not move onto the main surface.
            setField("controller", mock(CarPlayController::class.java))
            assertTrue(invoke("headUnitIntegrations") as Boolean)
            assertTrue(invoke("clusterMapEnabled") as Boolean)
            activity.javaClass.getDeclaredMethod("attachSurface", android.view.Surface::class.java)
                .apply { isAccessible = true }.invoke(activity, main)
            org.mockito.Mockito.verify(sink, org.mockito.Mockito.never()).setSurface(111, main) // stream 111

            // A phone + browser session stays without them after head unit is saved again.
            AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.HEAD_UNIT)
            val phone = mock(CarPlayController::class.java)
            `when`(phone.phoneBrowserMode()).thenReturn(true)
            setField("controller", phone)
            assertFalse(invoke("headUnitIntegrations") as Boolean)
            assertFalse(invoke("clusterMapEnabled") as Boolean)
        } finally {
            setField("controller", null)
            setField("sink", null)
        }
        // Without a session the saved mode applies, as it does to the next session's runtime config.
        assertTrue(invoke("clusterMapEnabled") as Boolean)
        assertTrue((invoke("createRuntimeConfig") as CarPlayRuntimeConfig).headUnitIntegrations)
    }

    @Test fun localRuntimeDoesNotRequestCh341Devices() {
        AirPlayPersistence.saveMfiTarget(activity, MfiTarget.LOCAL)
        invoke("loadPersistedSettings")
        val config = invoke("createRuntimeConfig") as CarPlayRuntimeConfig
        assertEquals(MfiTarget.LOCAL, config.mfiTarget)
        assertTrue(config.ch341Devices.isEmpty())
    }

    @Test fun ch341AttachmentKeepsTheWirelessSession() {
        val controller = attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("loadPersistedSettings")
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x1a86)
        `when`(device.productId).thenReturn(0x5512)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java)
            .apply { isAccessible = true }.invoke(activity, intent)
        assertTrue(AirPlayPersistence.loadWirelessEnabled(activity))
        assertTrue(field("wirelessEnabled") as Boolean)
        assertSame(controller, field("controller"))
        assertFalse((field("shuttingDown") as AtomicBoolean).get())
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun iphoneAttachmentSwitchesToWiredTransportWithoutFinishing() {
        org.robolectric.shadows.ShadowVpnService.setPrepareResult(null)
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("loadPersistedSettings")
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java)
            .apply { isAccessible = true }.invoke(activity, intent)
        assertFalse(AirPlayPersistence.loadWirelessEnabled(activity))
        assertFalse(field("wirelessEnabled") as Boolean)
        assertTrue(field("vpnReady") as Boolean)
        assertFalse((field("shuttingDown") as AtomicBoolean).get())
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun switchingToUsbRequestsVpnConsentAndDoesNotRepeatPendingConsent() {
        org.robolectric.shadows.ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("loadPersistedSettings")
        setField("vpnReady", true) // Previously granted permission may have been revoked.
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        val method = activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
        method.invoke(activity, intent)
        assertTrue(field("awaitingVpnConsent") as Boolean)
        assertFalse(field("vpnReady") as Boolean)
        assertNull(field("controller"))
        assertEquals("test.VPN_CONSENT", shadowOf(activity).nextStartedActivityForResult.intent.action)
        method.invoke(activity, intent)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        assertFalse(activity.isFinishing)
    }

    @Test fun usbAttachmentClosesSettingsAndRestartsInPlace() {
        org.robolectric.shadows.ShadowVpnService.setPrepareResult(null)
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("loadPersistedSettings")
        invoke("openSettingsMenu")
        assertTrue(field("menuOpen") as Boolean)
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
            .invoke(activity, intent)
        assertFalse(field("menuOpen") as Boolean)
        assertFalse(field("wirelessEnabled") as Boolean)
        assertTrue(field("vpnReady") as Boolean)
        assertNull(field("controller"))
        assertEquals(1, field("restartGeneration"))
        assertFalse(activity.isFinishing)
    }

    @Test fun onlyIphoneAttachmentSelectsWiredTransport() {
        val method = activity.javaClass.getDeclaredMethod("isIphoneUsbAttachment", Intent::class.java)
            .apply { isAccessible = true }
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        val attached = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        assertEquals(true, method.invoke(activity, attached))
        assertEquals(false, method.invoke(activity, Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)))
        assertEquals(false, method.invoke(activity, Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device)))
    }

    @Test fun cancelRestoresSafeAreaResetAfterTheWindowChangesSize() {
        val original = SafeAreaRect(20, 20, 1800, 900)
        AirPlayPersistence.saveSafeAreaRect(activity, 1920, 942, original)
        invoke("openSettingsMenu")
        resizeWindow(1920, 942)
        invoke("resetSafeAreaForCurrentSize")
        assertNull(AirPlayPersistence.loadSafeAreaRect(activity, 1920, 942))

        invoke("cancelSettingsEdits")

        assertEquals(original, AirPlayPersistence.loadSafeAreaRect(activity, 1920, 942))
    }

    @Test fun cancelRemovesNewSafeAreaSavedAtAnotherWindowSize() {
        invoke("openSettingsMenu")
        resizeWindow(1920, 942)
        invoke("openSafeAreaEditor")
        val editor = field("safeAreaEditorView") as SafeAreaEditorView
        editor.setRect(SafeAreaRect(20, 20, 1800, 900), 1920, 942)
        invoke("saveSafeAreaEditor")
        assertNotNull(AirPlayPersistence.loadSafeAreaRect(activity, 1920, 942))

        invoke("cancelSettingsEdits")

        assertNull(AirPlayPersistence.loadSafeAreaRect(activity, 1920, 942))
    }

    @Test fun savingKeepsSafeAreaEditsMadeAfterAWindowResize() {
        invoke("openSettingsMenu")
        resizeWindow(1920, 942)
        invoke("openSafeAreaEditor")
        val edited = SafeAreaRect(20, 20, 1800, 900)
        (field("safeAreaEditorView") as SafeAreaEditorView).setRect(edited, 1920, 942)
        invoke("saveSafeAreaEditor")

        invoke("saveSettingsAndReconnect")

        assertFalse(field("menuOpen") as Boolean)
        assertEquals(edited, AirPlayPersistence.loadSafeAreaRect(activity, 1920, 942))
    }

    @Test fun localBlackCornerSettingPreviewsWithoutChangingVideoSessionAndCanBeCancelled() {
        assertEquals(0, AirPlayPersistence.loadBlackCornerRadiusDp(activity))
        val maskLayer = field("blackCornerOverlay") as CarPlayBlackCornerOverlay
        val root = maskLayer.parent as ViewGroup
        assertTrue(root.indexOfChild(field("videoView") as View) < root.indexOfChild(maskLayer))
        assertTrue(root.indexOfChild(maskLayer) < root.indexOfChild(field("gestureOverlay") as View))
        invoke("openSettingsMenu")
        val mask = field("blackCornerOverlay") as CarPlayBlackCornerOverlay
        assertEquals(0, mask.radiusDp)
        setField("blackCornerRadiusDp", 36)
        mask.radiusDp = 36
        assertEquals(36, mask.radiusDp)
        invoke("cancelSettingsEdits")
        assertEquals(0, mask.radiusDp)
        assertEquals(0, AirPlayPersistence.loadBlackCornerRadiusDp(activity))
        // The local overlay is saved with the other menu settings and survives a settings reload.
        invoke("openSettingsMenu")
        setField("blackCornerRadiusDp", 24)
        invoke("persistMenuSettings")
        invoke("loadPersistedSettings")
        assertEquals(24, mask.radiusDp)
        assertEquals(24, AirPlayPersistence.loadBlackCornerRadiusDp(activity))
        invoke("cancelSettingsEdits")
    }

    private fun resizeWindow(width: Int, height: Int) {
        val sizeClass = Class.forName("com.shilapi.xcertplay.CarPlayHostActivity\$DisplaySize")
        val size = sizeClass.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(width, height)
        setField("activeDisplaySize", size)
    }

    private fun gesture(fingers: Int, x: Float = 400f, y: Float = 700f) {
        touch(MotionEvent.ACTION_DOWN, 1, 100f)
        for (count in 2..fingers) touch(MotionEvent.ACTION_POINTER_DOWN, count, 100f)
        touch(MotionEvent.ACTION_MOVE, fingers, y, x)
        touch(MotionEvent.ACTION_UP, 1, y, x)
    }

    private fun touch(action: Int, count: Int, y: Float, x: Float = 400f) {
        val pointers = Array(count) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val positions = Array(count) { i -> MotionEvent.PointerCoords().apply { this.x = x + i * 50f; this.y = y; pressure = 1f; size = 1f } }
        val indexedAction = if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP)
            action or ((count - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT) else action
        val event = MotionEvent.obtain(0, 10, indexedAction, count, pointers, positions, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try {
            activity.javaClass.getDeclaredMethod("onHostTouch", View::class.java, MotionEvent::class.java)
                .apply { isAccessible = true }.invoke(activity, field("gestureOverlay"), event)
        } finally { event.recycle() }
    }

    private fun attachController(): CarPlayController = CarPlayController(
        activity, CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL,
            identification = Iap2IdentificationConfig("test", "test", "test", "test", "1", "1", 3)),
        AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1", AirPlayDisplayConfig(1920, 990)),
        AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {}, object : AirPlayMediaHandler {}, {},
    ).also { setField("controller", it) }

    @Suppress("UNCHECKED_CAST")
    private fun report(status: CarPlayStatus, generation: Int = 0) {
        val reporter = activity.javaClass.getDeclaredMethod("createStatusReporter", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, generation) as (CarPlayStatus) -> Unit
        reporter(status)
    }

    private fun menu() = field("settingsMenu") as View
    private fun resolutionSlider() = views(menu()).filterIsInstance<SeekBar>()
        .first { it.max == CarPlayDisplayScale.MAX_PERCENT - CarPlayDisplayScale.MIN_PERCENT }
    private fun gestureButton() = views(menu()).filterIsInstance<Button>()
        .first { it.text == activity.getString(R.string.settings_gesture_fingers, field("gestureFingerCount")) }
    private fun additionalSettingsButton() = views(menu()).filterIsInstance<Button>()
        .first { it.text == activity.getString(R.string.settings_advanced) ||
            it.text == activity.getString(R.string.settings_more_options, activity.getString(R.string.connection)) }
    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
    }
    private fun invoke(name: String): Any? = activity.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)
    private fun field(name: String): Any? = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)
    private fun setField(name: String, value: Any?) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
}
