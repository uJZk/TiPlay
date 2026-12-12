package com.shilapi.xcertplay

import android.Manifest
import android.content.Intent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.*
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedConstruction
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.android.util.concurrent.PausedExecutorService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserMainHostTest {
    private lateinit var activity: CarPlayHostActivity
    private lateinit var controllers: MockedConstruction<CarPlayController>

    @Before fun setUp() {
        RuntimeEnvironment.getApplication().getSharedPreferences("tiplay_carplay", 0).edit().clear().commit()
        AirPlayReceiverService.publish("stopped")
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        reportReadyBrowser()
        controllers = mockConstruction(CarPlayController::class.java) { mock, _ ->
            `when`(mock.phoneBrowserMode()).thenReturn(true)
        }
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        setField("teardownExecutor", PausedExecutorService())
        setField("airPlayIdentity", AirPlayIdentity.generate())
        setField("microphonePermissionResolved", true)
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
        browserReadiness().clear()
    }

    @Test fun noBrowserBlocksStartupEvenWithCachedViewportAndAllPermissions() {
        browserReadiness().clear()
        assertNotNull("A previous canvas is still cached", TeslaBrowserLink.lastViewport(activity))
        setField("browserConnectionRequested", true)
        setField("wirelessPermissionsReady", true)
        setField("vpnReady", true)
        setField("pendingDisplaySize", null)
        invoke("requestStartupPrerequisites")
        invoke("maybeStartCarPlay")
        assertTrue(controllers.constructed().isEmpty())
        assertNull(field("controller"))
        invoke("updateDebugOverlays")
        val status = (field("browserMainPage") as BrowserMainSettingsMenu).status.text.toString()
        assertTrue(status.startsWith("Waiting for browser connection | "))
        assertTrue(status.endsWith(" | AirPlay stopped"))
    }

    private fun prepareWirelessRadioWait() {
        BrowserConnectionDraft(true, BrowserConnectionDraft.Source.LOCAL, "Phone hotspot", "password1",
            ManualHotspotSecurity.WPA2, "", "", phoneAddress = "AA:BB:CC:DD:EE:FF").save(activity)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        setField("wirelessEnabled", true)
        setField("locationReportingEnabled", false)
        setField("browserConnectionRequested", true)
        setField("wirelessPermissionsReady", true)
        setField("microphonePermissionResolved", true)
        setField("pendingDisplaySize", null)
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        invoke("maybeStartCarPlay")
        assertTrue(field("waitingForBrowserBluetooth") as Boolean)
    }

    @Test fun disabledPhoneRadioWaitsWithoutConstructingControllersOrSchedulingHeavyRetries() {
        prepareWirelessRadioWait()
        repeat(8) {
            reportReadyBrowser()
            invoke("checkBrowserCarPlay")
            invoke("maybeStartCarPlay")
        }
        assertTrue(controllers.constructed().isEmpty())
        assertNull(field("controller"))
        assertFalse(field("reconnectScheduled") as Boolean)
        assertEquals(0, field("reconnectAttempts"))
        assertEquals(BrowserConnectionProblem.BLUETOOTH, field("browserConnectionProblem"))
    }

    @Test fun adapterOnBroadcastResumesThePendingFailedConnectionWithoutWaitingForTheIdlePoll() {
        prepareWirelessRadioWait()
        attachController()
        BrowserCarPlayWatch(activity, {}, { invoke("checkBrowserCarPlay") }).use {
            shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
            activity.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        }
        assertFalse(field("waitingForBrowserBluetooth") as Boolean)
        assertEquals(1, field("restartGeneration"))
        assertTrue(field("handshakeResetInProgress") as Boolean)
        assertNull(field("controller"))
    }

    @Test fun radioWakeStillRequiresLiveBrowserEnabledCarPlayAndCurrentPermissionGrants() {
        prepareWirelessRadioWait()
        val old = attachController()
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        browserReadiness().clear()
        invoke("checkBrowserCarPlay")
        assertSame(old, field("controller"))
        reportReadyBrowser()
        BrowserCarPlaySettings.setDisabled(activity, true)
        invoke("checkBrowserCarPlay")
        assertSame(old, field("controller"))
        BrowserCarPlaySettings.setDisabled(activity, false)
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        invoke("checkBrowserCarPlay")
        assertSame(old, field("controller"))
        assertEquals(0, field("restartGeneration"))
        assertTrue(field("waitingForBrowserBluetooth") as Boolean)
    }

    @Test fun radioOffCannotRetireAnAlreadyRunningWifiSession() {
        val old = attachController()
        setField("wirelessEnabled", true)
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        invoke("checkBrowserCarPlay")
        assertSame(old, field("controller"))
        assertFalse(field("waitingForBrowserBluetooth") as Boolean)
        verify(old, never()).close()
    }

    @Test fun currentSessionActivationClearsAnOlderRadioWaitWithoutRestartingTheRecoveredWifiSession() {
        prepareWirelessRadioWait()
        val current = attachController()
        val session = mock(AirPlaySession::class.java)
        `when`(current.isCurrentControlSession(session)).thenReturn(true)
        val listener = activity.javaClass.getDeclaredMethod("createSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, 0) as AirPlaySessionListener
        listener.onSessionActive(session)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(field("waitingForBrowserBluetooth") as Boolean)
        assertEquals("connected", field("browserCarPlayPhase"))
        invoke("checkBrowserCarPlay")
        assertSame(current, field("controller"))
        assertEquals(0, field("restartGeneration"))
        verify(current, never()).close()
    }

    @Test fun aRadioPausedByTheOwnedHandoffOrUsbModeDoesNotBlockPreparation() {
        setField("wirelessEnabled", true)
        shadowOf(activity.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        activity.getSharedPreferences("diplay_bt_suspend", 0).edit().putBoolean("restore_initially_enabled", true).commit()
        assertFalse(invoke("awaitBrowserBluetoothRadio") as Boolean)
        activity.getSharedPreferences("diplay_bt_suspend", 0).edit().clear().commit()
        setField("wirelessEnabled", false)
        assertFalse(invoke("awaitBrowserBluetoothRadio") as Boolean)
    }

    @Test fun idleMainPageWithoutAConnectionRequestDoesNotStartCarPlay() {
        setField("browserConnectionRequested", false)
        setField("wirelessPermissionsReady", true)
        setField("microphonePermissionResolved", true)
        setField("locationPermissionAvailable", true)
        setField("pendingDisplaySize", null)
        invoke("maybeStartCarPlay")
        assertTrue(controllers.constructed().isEmpty())
        assertNull(field("controller"))
    }

    @Test fun allModeWirelessStartRejectsInvalidSavedNetworkAndExplainsWhy() {
        CarPlayBackgroundSession.clear()
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.ALL)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "synthetic-password")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        invoke("loadPersistedSettings")
        setField("wirelessEnabled", true) // ALL selected wireless after USB became unavailable.
        setField("browserConnectionRequested", true)
        setField("wirelessPermissionsReady", true)
        setField("locationReportingEnabled", false)
        setField("microphonePermissionResolved", true)
        setField("pendingDisplaySize", null)
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        page.showNetworkConfigurationError(null)

        invoke("maybeStartCarPlay")

        assertTrue(controllers.constructed().isEmpty())
        assertNull(field("controller"))
        val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        val error = requireNotNull(BrowserConnectionDraft.load(activity).copy(wireless = true).validationError())
        assertEquals(activity.getString(error), hints.messages.firstOrNull { it.first == "network-config" }?.second)

        AirPlayPersistence.saveManualHotspotSsid(activity, "Synthetic hotspot")
        invoke("updateDebugOverlays")
        assertNull(hints.messages.firstOrNull { it.first == "network-config" })
    }

    @Test fun enabledSettingsResumeIdleConnectionPreparation() {
        setField("browserConnectionRequested", false)
        setField("startupRetryStopped", true)
        // Hold startup at permission preparation so the test observes the idle request transition.
        setField("awaitingLocationPermission", true)
        setField("locationPermissionAvailable", false)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)

        invoke("applyBrowserSettings")

        assertTrue(field("browserConnectionRequested") as Boolean)
        assertFalse(field("startupRetryStopped") as Boolean)
        assertNull(field("controller"))
        assertTrue(controllers.constructed().isEmpty())
    }

    @Test fun resumingAirPlayOnlyDoesNotRequestCarPlayLocationButEnablingCarPlayDoes() {
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, false)
        BrowserCarPlaySettings.setDisabled(activity, true)
        invoke("onResume")
        assertTrue(requests.isEmpty())
        assertTrue(AirPlayPersistence.loadLocationReportingEnabled(activity))

        BrowserCarPlaySettings.setDisabled(activity, false)
        invoke("onResume")
        assertEquals(1, requests.size)
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requests.single().toSet())
    }

    @Test fun lateLocationDenialWhileCarPlayDisabledPreservesSettingAndCanRetry() {
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)
        setField("locationReportingEnabled", true)
        setField("awaitingLocationPermission", true)
        BrowserCarPlaySettings.setDisabled(activity, true)
        activity.javaClass.getDeclaredMethod("onLocationPermissionResult", Map::class.java)
            .apply { isAccessible = true }.invoke(activity, mapOf(Manifest.permission.ACCESS_FINE_LOCATION to false))
        assertFalse(field("awaitingLocationPermission") as Boolean)
        assertTrue(field("locationReportingEnabled") as Boolean)
        assertTrue(AirPlayPersistence.loadLocationReportingEnabled(activity))
        assertTrue(requests.isEmpty())

        BrowserCarPlaySettings.setDisabled(activity, false)
        invoke("requestStartupPrerequisites")
        assertEquals(1, requests.size)
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requests.single().toSet())
    }

    @Test fun canceledOrMismatchedWiredResultDoesNotPretendPermissionWasResolved() {
        val callback = activity.javaClass.getDeclaredMethod("onWiredPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        // Avoid starting another Android permission flow while inspecting the result.
        browserReadiness().clear()
        for (result in listOf(emptyMap(), mapOf(Manifest.permission.RECORD_AUDIO to true))) {
            setField("awaitingWiredPermissions", true)
            setField("pendingWiredPermissions", setOf(LocalNetworkPermission.PERMISSION))
            setField("wiredPermissionsResolved", false)
            callback.invoke(activity, result)
            assertFalse(field("awaitingWiredPermissions") as Boolean)
            assertFalse(field("wiredPermissionsResolved") as Boolean)
            assertNull(field("pendingWiredPermissions"))
            assertTrue(field("wiredPermissionCanceled") as Boolean)
            // All subsequent automatic prerequisite paths share this guard.
            assertEquals(false, invoke("requestWiredPermissions"))
        }
        // A new physical iPhone attachment is an explicit retry opportunity.
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.USB)
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        newIntent(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
        assertFalse(field("wiredPermissionCanceled") as Boolean)
        // A complete denial remains a resolved request and retains the existing USB fallback.
        setField("awaitingWiredPermissions", true)
        setField("pendingWiredPermissions", setOf(LocalNetworkPermission.PERMISSION))
        callback.invoke(activity, mapOf(LocalNetworkPermission.PERMISSION to false))
        assertTrue(field("wiredPermissionsResolved") as Boolean)
    }

    @Test fun automaticPermissionLaunchWarningsSurviveMainPageRebuild() {
        setField("wiredPermissionLaunchFailed", true)
        setField("locationPermissionLaunchFailed", true)
        invoke("buildBrowserSettingsMenu")
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_wired_permission_launch_failed),
            hints.messages.firstOrNull { it.first == "startup-wired-permission" }?.second)
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_location_permission_launch_failed),
            hints.messages.firstOrNull { it.first == "startup-location-permission" }?.second)
    }

    @Test fun wiredCancellationThenGrantThenRevocationAllowsAnotherAttempt() {
        val observe = activity.javaClass.getDeclaredMethod("observeWiredLocalNetworkState", LocalNetworkPermission.State::class.java)
            .apply { isAccessible = true }
        val report = activity.javaClass.getDeclaredMethod("showStartupPermissionLaunchFailure",
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        setField("wiredPermissionCanceled", true)
        report.invoke(activity, true, true)
        observe.invoke(activity, LocalNetworkPermission.State.DENIED)
        assertTrue(field("wiredPermissionCanceled") as Boolean)
        assertTrue(field("wiredPermissionLaunchFailed") as Boolean)
        observe.invoke(activity, LocalNetworkPermission.State.GRANTED)
        assertFalse(field("wiredPermissionCanceled") as Boolean)
        assertFalse(field("wiredPermissionLaunchFailed") as Boolean)
        observe.invoke(activity, LocalNetworkPermission.State.DENIED)
        assertFalse("Later revocation must not resurrect the old cancel guard", field("wiredPermissionCanceled") as Boolean)
        var attempts = 0
        setField("wiredPermissions", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { attempts++ }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        val launch = activity.javaClass.getDeclaredMethod("launchWiredPermissions", List::class.java)
            .apply { isAccessible = true }
        assertEquals(true, launch.invoke(activity, listOf(LocalNetworkPermission.PERMISSION)))
        assertEquals(1, attempts)
        setField("wiredPermissionCanceled", true)
        observe.invoke(activity, LocalNetworkPermission.State.NOT_NEEDED)
        assertFalse(field("wiredPermissionCanceled") as Boolean)
    }

    @Test fun disablingLocationClearsOnlyItsStartupFailureHint() {
        val report = activity.javaClass.getDeclaredMethod("showStartupPermissionLaunchFailure",
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        report.invoke(activity, true, true)
        report.invoke(activity, false, true)
        setField("locationReportingEnabled", true)
        val change = activity.javaClass.getDeclaredMethod("onLocationReportingChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        change.invoke(activity, false)
        assertNull(hints.messages.firstOrNull { it.first == "startup-location-permission" })
        assertNotNull(hints.messages.firstOrNull { it.first == "startup-wired-permission" })

        report.invoke(activity, false, true)
        AirPlayPersistence.saveLocationReportingEnabled(activity, false)
        invoke("loadConnectionSettings")
        assertNull(hints.messages.firstOrNull { it.first == "startup-location-permission" })
        assertNotNull(hints.messages.firstOrNull { it.first == "startup-wired-permission" })
    }

    @Test fun wiredPermissionLaunchFailureClearsPendingAndKeepsExplicitRetryAvailable() {
        var attempts = 0
        setField("wiredPermissions", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                attempts++
                throw IllegalStateException("unavailable")
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        val launch = activity.javaClass.getDeclaredMethod("launchWiredPermissions", List::class.java)
            .apply { isAccessible = true }
        assertEquals(false, launch.invoke(activity, listOf(LocalNetworkPermission.PERMISSION)))
        assertEquals(1, attempts)
        assertFalse(field("awaitingWiredPermissions") as Boolean)
        assertFalse(field("wiredPermissionsResolved") as Boolean)
        assertNull(field("pendingWiredPermissions"))
        assertNull(field("pendingWiredPermissionLaunch"))
        assertTrue(field("wiredPermissionCanceled") as Boolean)
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_wired_permission_launch_failed),
            hints.messages.firstOrNull { it.first == "startup-wired-permission" }?.second)
        page.refresh()
        assertNotNull(hints.messages.firstOrNull { it.first == "startup-wired-permission" })
        assertEquals(false, invoke("requestWiredPermissions"))
        assertEquals(1, attempts)
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.USB)
        BrowserCarPlaySettings.setDisabled(activity, false)
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        newIntent(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
        assertFalse(field("wiredPermissionCanceled") as Boolean)
        setField("wiredPermissions", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) = Unit
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        assertEquals(true, launch.invoke(activity, listOf(LocalNetworkPermission.PERMISSION)))
        assertNull(hints.messages.firstOrNull { it.first == "startup-wired-permission" })
    }

    @Test fun synchronousWiredResultIsNotUndoneWhenLauncherThrowsAfterCallback() {
        browserReadiness().clear()
        val callback = activity.javaClass.getDeclaredMethod("onWiredPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        setField("wiredPermissions", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                callback.invoke(activity, input.associateWith { true })
                throw SecurityException("after callback")
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        val launch = activity.javaClass.getDeclaredMethod("launchWiredPermissions", List::class.java)
            .apply { isAccessible = true }
        assertEquals(true, launch.invoke(activity, listOf(LocalNetworkPermission.PERMISSION)))
        assertTrue(field("wiredPermissionsResolved") as Boolean)
        assertFalse(field("awaitingWiredPermissions") as Boolean)
        assertFalse(field("wiredPermissionCanceled") as Boolean)
        assertNull(field("pendingWiredPermissionLaunch"))
    }

    @Test fun wiredCancellationPropagatesAndOnlyClearsItsOwnPendingRequest() {
        browserReadiness().clear()
        val callback = activity.javaClass.getDeclaredMethod("onWiredPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        val launch = activity.javaClass.getDeclaredMethod("launchWiredPermissions", List::class.java)
            .apply { isAccessible = true }
        val canceled = java.util.concurrent.CancellationException("canceled")
        var synchronousResult = false
        setField("wiredPermissions", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                if (synchronousResult) callback.invoke(activity, input.associateWith { true })
                throw canceled
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        fun attempt() {
            try {
                launch.invoke(activity, listOf(LocalNetworkPermission.PERMISSION))
                fail("CancellationException must propagate")
            } catch (wrapped: java.lang.reflect.InvocationTargetException) {
                assertSame(canceled, wrapped.cause)
            }
        }
        attempt()
        assertFalse(field("awaitingWiredPermissions") as Boolean)
        assertNull(field("pendingWiredPermissions"))
        assertNull(field("pendingWiredPermissionLaunch"))
        assertFalse(field("wiredPermissionCanceled") as Boolean)
        assertFalse(field("wiredPermissionsResolved") as Boolean)
        synchronousResult = true
        attempt()
        assertTrue("A synchronous completed result must not be undone", field("wiredPermissionsResolved") as Boolean)
        assertFalse(field("awaitingWiredPermissions") as Boolean)
        assertFalse(field("wiredPermissionCanceled") as Boolean)
    }

    @Test fun locationLaunchFailurePreservesSettingAndAllowsDeliberateRetry() {
        var attempts = 0
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                attempts++
                throw SecurityException("unavailable")
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)
        setField("locationReportingEnabled", true)
        setField("locationPermissionAvailable", false)
        invoke("requestLocationPermission")
        assertEquals(1, attempts)
        assertFalse(field("awaitingLocationPermission") as Boolean)
        assertNull(field("pendingLocationPermissionLaunch"))
        assertTrue(field("locationPermissionCanceled") as Boolean)
        assertTrue(field("locationReportingEnabled") as Boolean)
        assertTrue(AirPlayPersistence.loadLocationReportingEnabled(activity))
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_location_permission_launch_failed),
            hints.messages.firstOrNull { it.first == "startup-location-permission" }?.second)
        page.refresh()
        assertNotNull(hints.messages.firstOrNull { it.first == "startup-location-permission" })
        invoke("requestLocationPermission")
        assertEquals(1, attempts)
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        val change = activity.javaClass.getDeclaredMethod("onLocationReportingChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        change.invoke(activity, false)
        change.invoke(activity, true)
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requests.single().toSet())
        assertNull(hints.messages.firstOrNull { it.first == "startup-location-permission" })
    }

    @Test fun synchronousLocationResultIsNotUndoneWhenLauncherThrowsAfterCallback() {
        browserReadiness().clear()
        BrowserCarPlaySettings.setDisabled(activity, false)
        setField("locationReportingEnabled", true)
        setField("locationPermissionAvailable", false)
        val callback = activity.javaClass.getDeclaredMethod("onLocationPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                callback.invoke(activity, input.associateWith { true })
                throw IllegalStateException("after callback")
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        invoke("requestLocationPermission")
        assertTrue(field("locationPermissionAvailable") as Boolean)
        assertFalse(field("awaitingLocationPermission") as Boolean)
        assertFalse(field("locationPermissionCanceled") as Boolean)
        assertNull(field("pendingLocationPermissionLaunch"))
    }

    @Test fun locationCancellationPropagatesAndOnlyClearsItsOwnPendingRequest() {
        browserReadiness().clear()
        BrowserCarPlaySettings.setDisabled(activity, false)
        setField("locationReportingEnabled", true)
        setField("locationPermissionAvailable", false)
        val callback = activity.javaClass.getDeclaredMethod("onLocationPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        val launch = activity.javaClass.getDeclaredMethod("requestLocationPermission")
            .apply { isAccessible = true }
        val canceled = java.util.concurrent.CancellationException("canceled")
        var synchronousResult = false
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) {
                if (synchronousResult) {
                    shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                    callback.invoke(activity, input.associateWith { true })
                }
                throw canceled
            }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        fun attempt() {
            try {
                launch.invoke(activity)
                fail("CancellationException must propagate")
            } catch (wrapped: java.lang.reflect.InvocationTargetException) {
                assertSame(canceled, wrapped.cause)
            }
        }
        attempt()
        assertFalse(field("awaitingLocationPermission") as Boolean)
        assertNull(field("pendingLocationPermissionLaunch"))
        assertFalse(field("locationPermissionCanceled") as Boolean)
        assertTrue(field("locationReportingEnabled") as Boolean)
        synchronousResult = true
        attempt()
        assertTrue("A synchronous grant must not be undone", field("locationPermissionAvailable") as Boolean)
        assertFalse(field("awaitingLocationPermission") as Boolean)
        assertFalse(field("locationPermissionCanceled") as Boolean)
    }

    @Test fun locationGrantInSettingsClearsCanceledGuardBeforeLaterRevocation() {
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        BrowserCarPlaySettings.setDisabled(activity, false)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, false)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)
        setField("menuOpen", false)
        setField("locationPermissionCanceled", true)
        setField("locationPermissionLaunchFailed", true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        invoke("onResume")
        assertFalse(field("locationPermissionCanceled") as Boolean)
        assertFalse(field("locationPermissionLaunchFailed") as Boolean)
        assertTrue(requests.isEmpty())
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        invoke("onResume")
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requests.single().toSet())
    }

    @Test fun incompleteLocationResultWithActualGrantDoesNotLeaveCanceledGuard() {
        browserReadiness().clear()
        BrowserCarPlaySettings.setDisabled(activity, false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        setField("awaitingLocationPermission", true)
        setField("locationPermissionCanceled", true)
        activity.javaClass.getDeclaredMethod("onLocationPermissionResult", Map::class.java)
            .apply { isAccessible = true }.invoke(activity, emptyMap<String, Boolean>())
        assertTrue(field("locationPermissionAvailable") as Boolean)
        assertFalse(field("locationPermissionCanceled") as Boolean)
    }

    @Test fun canceledWiredPermissionContinuesUsbWithoutReopeningTheRequest() {
        val vpnRequests = mutableListOf<Intent>()
        setField("vpnConsent", object : ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: ActivityOptionsCompat?) { vpnRequests += input }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.StartActivityForResult()
        })
        val consent = Intent("test.VPN_CONSENT")
        org.robolectric.shadows.ShadowVpnService.setPrepareResult(consent)
        try {
            BrowserCarPlaySettings.setDisabled(activity, false)
            setField("wirelessEnabled", false)
            setField("locationReportingEnabled", false)
            setField("microphonePermissionResolved", true)
            setField("awaitingWiredPermissions", true)
            setField("pendingWiredPermissions", setOf(LocalNetworkPermission.PERMISSION))
            setField("wiredPermissionsResolved", false)
            activity.javaClass.getDeclaredMethod("onWiredPermissionResult", Map::class.java)
                .apply { isAccessible = true }.invoke(activity, emptyMap<String, Boolean>())
            assertEquals(listOf(consent), vpnRequests)
            assertFalse(field("wiredPermissionsResolved") as Boolean)
            assertFalse(field("awaitingWiredPermissions") as Boolean)
            assertTrue(field("awaitingVpnConsent") as Boolean)
        } finally {
            org.robolectric.shadows.ShadowVpnService.setPrepareResult(null)
        }
    }

    @Test fun canceledOrMismatchedLocationResultPreservesEnabledSettingAndCanRetry() {
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        AirPlayPersistence.saveLocationReportingEnabled(activity, true)
        setField("locationReportingEnabled", true)
        setField("menuOpen", false)
        val callback = activity.javaClass.getDeclaredMethod("onLocationPermissionResult", Map::class.java)
            .apply { isAccessible = true }
        for (result in listOf(emptyMap(), mapOf(Manifest.permission.ACCESS_FINE_LOCATION to false))) {
            setField("awaitingLocationPermission", true)
            callback.invoke(activity, result)
            assertFalse(field("awaitingLocationPermission") as Boolean)
            assertTrue(field("locationReportingEnabled") as Boolean)
            assertTrue(AirPlayPersistence.loadLocationReportingEnabled(activity))
            assertTrue("Cancellation must not immediately re-open the Android dialog", requests.isEmpty())
        }
        invoke("requestLocationPermission")
        assertTrue("Cancellation must not cause an automatic retry", requests.isEmpty())
        // A deliberate off/on interaction is a new request, unlike resume or
        // unrelated prerequisite callbacks in the same Activity session.
        val change = activity.javaClass.getDeclaredMethod("onLocationReportingChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        change.invoke(activity, false)
        change.invoke(activity, true)
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            requests.single().toSet())
    }

    @Test fun disablingCarPlayClosesTheStackAndBlocksPendingStartup() {
        attachController()
        BrowserCarPlaySettings.setDisabled(activity, true)
        invoke("applyBrowserSettings")
        assertNull(field("controller"))
        assertFalse(field("browserConnectionRequested") as Boolean)
        invoke("maybeStartCarPlay")
        assertNull(field("controller"))
    }

    @Test fun disablingWhilePhoneBluetoothIsOffStillRetiresTheControllerAndCancelsRecovery() {
        prepareWirelessRadioWait()
        val old = attachController()
        var retried = false
        val retry = Runnable { retried = true }
        setField("reconnectTask", retry)
        setField("reconnectScheduled", true)
        (field("mainHandler") as Handler).postDelayed(retry, 1_000)

        BrowserCarPlaySettings.setDisabled(activity, true)
        invoke("applyBrowserSettings")

        assertNull(field("controller"))
        assertFalse(field("browserConnectionRequested") as Boolean)
        assertFalse(field("waitingForBrowserBluetooth") as Boolean)
        assertFalse(field("reconnectScheduled") as Boolean)
        assertNull(field("reconnectTask"))
        (field("teardownExecutor") as PausedExecutorService).runAll()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        verify(old).close()
        assertFalse(retried)
        invoke("maybeStartCarPlay")
        assertNull(field("controller"))
        assertEquals(1, controllers.constructed().size)
    }

    @Test fun carPlayOptOutAndRestoreKeepActiveAirPlayDisplayLoan() {
        attachController()
        TeslaBrowserLink.pauseCarPlayDisplay()
        try {
            assertTrue("AirPlay pause must reach the link worker", TeslaBrowserLink.awaitIdle())
            assertTrue(TeslaBrowserLink.airPlayActive)
            BrowserCarPlaySettings.setDisabled(activity, true)
            invoke("applyBrowserSettings")
            assertNull(field("controller"))
            assertFalse(field("browserConnectionRequested") as Boolean)
            assertTrue(TeslaBrowserLink.airPlayActive)
            BrowserCarPlaySettings.setDisabled(activity, false)
            invoke("applyBrowserSettings")
            assertTrue(field("browserConnectionRequested") as Boolean)
            (field("teardownExecutor") as PausedExecutorService).runAll()
            shadowOf(Looper.getMainLooper()).idle()
            invoke("checkBrowserCarPlay")
            assertNull(field("controller"))
            assertTrue(field("recoveryPendingAfterAirPlay") as Boolean)
            assertTrue(TeslaBrowserLink.airPlayActive)
        } finally {
            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue("AirPlay cleanup must reach the link worker", TeslaBrowserLink.awaitIdle())
        }
    }

    @Test fun reenableAfterTeardownWaitsForAirPlayToReleaseDisplay() {
        attachController()
        TeslaBrowserLink.pauseCarPlayDisplay()
        try {
            assertTrue("AirPlay pause must reach the link worker", TeslaBrowserLink.awaitIdle())
            BrowserCarPlaySettings.setDisabled(activity, true)
            invoke("applyBrowserSettings")
            (field("teardownExecutor") as PausedExecutorService).runAll()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(field("controller"))
            BrowserCarPlaySettings.setDisabled(activity, false)
            invoke("applyBrowserSettings")
            setField("wirelessPermissionsReady", true)
            setField("vpnReady", true)
            setField("microphonePermissionResolved", true)
            setField("locationPermissionAvailable", true)
            setField("pendingDisplaySize", null)
            invoke("maybeStartCarPlay")
            assertNull(field("controller"))
            assertTrue(field("recoveryPendingAfterAirPlay") as Boolean)
            assertTrue(TeslaBrowserLink.airPlayActive)
            val generation = field("restartGeneration") as Int
            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue("AirPlay release must reach the link worker", TeslaBrowserLink.awaitIdle())
            invoke("checkBrowserCarPlay")
            assertFalse(TeslaBrowserLink.airPlayActive)
            assertTrue((field("restartGeneration") as Int) > generation)
        } finally {
            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue("AirPlay cleanup must reach the link worker", TeslaBrowserLink.awaitIdle())
        }
    }

    @Test fun enablingAudioAfterStartingWithoutItRequestsMicrophoneOnlyOnce() {
        val requests = mutableListOf<String>()
        setField("microphonePermission", object : ActivityResultLauncher<String>() {
            override fun launch(input: String, options: ActivityOptionsCompat?) { requests += input }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestPermission()
        })
        setField("microphonePermissionResolved", false)
        setField("locationReportingEnabled", true)
        setField("locationPermissionAvailable", false)
        setField("awaitingLocationPermission", true) // Hold the next prerequisite.
        BrowserCarPlayAudioSettings.saveDisabled(activity, true)
        try {
            invoke("requestStartupPrerequisites")
            assertTrue(requests.isEmpty())
            assertFalse(field("microphonePermissionResolved") as Boolean)

            BrowserCarPlayAudioSettings.saveDisabled(activity, false)
            invoke("requestStartupPrerequisites")
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), requests)

            // A denial is a resolved permission result; it must not prompt again on retry.
            setField("microphonePermissionResolved", true)
            invoke("requestStartupPrerequisites")
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), requests)
        } finally {
            BrowserCarPlayAudioSettings.saveDisabled(activity, false)
        }
    }

    @Test fun disablingDuringPrerequisiteWaitUpdatesStatusWithoutAController() {
        setField("browserConnectionRequested", true)
        setField("wirelessEnabled", true)
        invoke("updateDebugOverlays")
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        assertEquals("CarPlay waiting | AirPlay stopped", main.status.text.toString())
        BrowserCarPlaySettings.setDisabled(activity, true)
        invoke("applyBrowserSettings")
        assertEquals("CarPlay disabled | AirPlay stopped", main.status.text.toString())
        assertNull(field("controller"))
    }

    @Test fun phoneMainPageKeepsDraftAndControllerWhileAdvancedValuesRefresh() {
        val controller = attachController()
        `when`(controller.phoneBrowserMode()).thenReturn(true)
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        main.draft.localSsid = "Unsaved hotspot"
        AirPlayPersistence.saveFps(activity, 35)
        AirPlayPersistence.saveHevcEnabled(activity, false)
        AirPlayPersistence.saveRightHandDrive(activity, true)
        invoke("openSettingsMenu")
        invoke("onResume")
        assertEquals("Unsaved hotspot", main.draft.localSsid)
        assertEquals(35, field("fps"))
        assertFalse(field("hevcEnabled") as Boolean)
        assertTrue(field("rightHandDrive") as Boolean)
        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
        assertFalse(field("menuOpen") as Boolean) // Main page does not gate session recovery.
        report(CarPlayStatus.StartingHotspot)
        assertEquals("CarPlay preparing | AirPlay stopped", main.status.text.toString())
        main.draft.save(activity)
        assertEquals(35, AirPlayPersistence.loadFps(activity))
        assertFalse(AirPlayPersistence.loadHevcEnabled(activity))
    }

    @Test fun choosingAPairedCarUsesTheSelectionCallbackWithoutRestartingCarPlay() {
        val controller = attachController()
        `when`(controller.phoneBrowserMode()).thenReturn(true)
        val adapter = activity.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val device = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(device).setName("Car")
        shadowOf(adapter).setBondedDevices(setOf(device))
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        mockConstruction(CarBluetoothSelection::class.java, { selection, _ ->
            `when`(selection.select(device.address)).thenReturn(null)
        }).use { selections ->
            // This unit test has no Activity lifecycle, so verify the callback supplied by the
            // real host directly. A2uiCarBluetoothHostIntegrationTest exercises the resumed UI.
            val field = main.javaClass.getDeclaredField("chooseCarDevice").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val select = field.get(main) as (String) -> Int?
            assertNull(select(device.address))
            assertEquals(1, selections.constructed().size)
            verify(selections.constructed().single()).select(device.address)
        }
        assertSame(controller, field("controller"))
        verify(controller, never()).close()
    }

    @Test fun wirelessWaitingConnectingAndListeningHaveDistinctTitles() {
        attachController()
        setField("wirelessEnabled", true)
        setField("browserConnectionRequested", true)
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        report(CarPlayStatus.WaitingForPairedIphone)
        assertEquals("CarPlay waiting | AirPlay stopped", main.status.text.toString())
        report(CarPlayStatus.ConnectingBluetooth)
        assertEquals("CarPlay connecting | AirPlay stopped", main.status.text.toString())
        report(CarPlayStatus.RunningWireless)
        assertEquals("CarPlay ready | AirPlay stopped", main.status.text.toString())
    }

    @Test fun idleReadinessDoesNotClaimReadyBeforeAnIphoneIsSelected() {
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        main.draft.wireless = true
        main.draft.phoneAddress = null
        setField("browserConnectionRequested", false)
        invoke("updateDebugOverlays")
        assertEquals("CarPlay waiting | AirPlay stopped", main.status.text.toString())
    }

    @Test fun savingConnectionDraftDoesNotOverwriteCustomResolution() {
        val draft = (field("browserMainPage") as BrowserMainSettingsMenu).draft
        draft.wireless = false
        for (percent in listOf(73, 157, 160)) {
            AirPlayPersistence.saveDisplayScalePercent(activity, percent)
            draft.save(activity)
            assertEquals(percent, AirPlayPersistence.loadDisplayScalePercent(activity))
        }
    }

    @Test fun savedSettingsRestartTheRunningSessionImmediatelyAndPreserveIncompleteMainEdits() {
        val oldController = attachController()
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        main.draft.localSsid = "Unsaved hotspot"
        main.draft.localPassword = "unsavedsecret"
        main.draft.externalSsid = "Unsaved car Wi-Fi"
        main.draft.externalPassword = "othersecret"
        main.draft.phoneAddress = "02:00:00:00:00:99"
        main.draft.wireless = !main.draft.wireless
        val unsaved = main.draft.copy()
        AirPlayPersistence.saveFps(activity, 35)
        AirPlayPersistence.saveHevcEnabled(activity, false)
        AirPlayPersistence.saveRightHandDrive(activity, true)

        invoke("applyBrowserSettings")

        assertEquals(1, field("restartGeneration"))
        assertNull(field("controller"))
        assertTrue(field("handshakeResetInProgress") as Boolean)
        assertTrue(field("browserConnectionRequested") as Boolean)
        assertEquals(35, field("fps"))
        assertFalse(field("hevcEnabled") as Boolean)
        assertTrue(field("rightHandDrive") as Boolean)
        assertSame(main, field("browserMainPage"))
        assertEquals(unsaved, main.draft)
        assertNotEquals(unsaved.localSsid, AirPlayPersistence.loadManualHotspotSsid(activity))
        assertNotEquals(unsaved.phoneAddress, DiPlayPreferences.phoneAddress(activity))


        // Startup is deliberately held so this assertion observes the real old-stack teardown.
        setField("pendingDisplaySize", null)
        setField("wirelessPermissionsReady", false)
        (field("teardownExecutor") as PausedExecutorService).runAll()
        shadowOf(Looper.getMainLooper()).idle()
        verify(oldController).close()
        assertEquals(unsaved, main.draft)
    }

    @Test fun returningFromAdvancedIsOnlyNavigationAndPreservesIncompleteMainEdits() {
        val controller = attachController()
        val main = field("browserMainPage") as BrowserMainSettingsMenu
        main.draft.localSsid = "Unsaved main-page hotspot"
        val unsaved = main.draft.copy()
        AirPlayPersistence.saveFps(activity, 35)
        PendingReconnect.mark(controller)

        newIntent(CarPlaySettingsNavigation.mainIntent(activity))
        invoke("onResume")

        assertSame(controller, field("controller"))
        assertEquals(0, field("restartGeneration"))
        assertEquals(unsaved, main.draft)
        assertEquals(35, field("fps"))
        assertTrue(PendingReconnect.isPending(controller))
        verify(controller, never()).close()
    }

    @Test fun phoneBrowserModeKeepsBydVehicleDataAndOutputsOutOfTheRuntime() {
        com.shilapi.xcertplay.hud.BydOutputSettings.setBatteryToIphone(activity, true)
        com.shilapi.xcertplay.hud.BydOutputSettings.setWheelSpeedToIphone(activity, true)
        setField("locationReportingEnabled", true)
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        val phone = invoke("createRuntimeConfig") as CarPlayRuntimeConfig
        assertFalse(phone.headUnitIntegrations)
        assertFalse(phone.identification.vehicleStatusEnabled)
        assertFalse(phone.identification.vehicleSpeedEnabled)
        assertTrue(phone.locationReportingEnabled)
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
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.ALL)
        attachController()
        AirPlayPersistence.saveWirelessEnabled(activity, true)
        invoke("loadPersistedSettings")
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(0x05ac)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java)
            .apply { isAccessible = true }.invoke(activity, intent)
        assertEquals(BrowserCarPlaySettings.Mode.ALL, BrowserCarPlaySettings.mode(activity))
        assertFalse(field("wirelessEnabled") as Boolean)
        assertTrue(field("vpnReady") as Boolean)
        assertFalse((field("shuttingDown") as AtomicBoolean).get())
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun switchingToUsbRequestsVpnConsentAndDoesNotRepeatPendingConsent() {
        org.robolectric.shadows.ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.ALL)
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

    @Test fun allModePageFollowsHostTransportAndBackgroundOwnership() {
        CarPlayBackgroundSession.clear()
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.ALL)
        val usb = activity.getSystemService(UsbManager::class.java)
        val device = mock(UsbDevice::class.java)
        `when`(device.deviceName).thenReturn("test-apple")
        `when`(device.vendorId).thenReturn(0x05ac)
        shadowOf(usb).addOrUpdateUsbDevice(device, false)
        assertFalse(usb.hasPermission(device))
        val running = attachController()
        `when`(running.configuredTransport()).thenReturn(CarPlayTransport.WIRELESS)
        setField("wirelessEnabled", false) // The next wired preference is not this controller's transport.
        (field("browserMainPage") as BrowserMainSettingsMenu).dispose()
        setField("browserMainPage", null)
        val view = invoke("buildBrowserSettingsMenu") as android.view.View
        val page = field("browserMainPage") as BrowserMainSettingsMenu
        assertTrue(page.draft.allTransports) // Loaded from the actual saved ALL mode.
        page.draft.phoneAddress = null
        page.update("Preparing", false, browserReady = false)
        fun phoneHint(): String? {
            page.refresh()
            val hints = org.robolectric.util.ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
            return hints.messages.firstOrNull { it.first == "phone" }?.second
        }
        val hintView = view.findViewWithTag<androidx.compose.ui.platform.ComposeView>("connection_hints")
        assertSame(hintView, (hintView.parent as android.widget.LinearLayout).getChildAt(0))
        try {
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_hint_phone_wireless), phoneHint())
            `when`(running.configuredTransport()).thenReturn(CarPlayTransport.WIRED)
            assertNull(phoneHint())
            `when`(running.isClosed()).thenReturn(true)
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_hint_phone_wireless), phoneHint())

            // A process-owned wireless controller remains authoritative during handoff.
            `when`(running.isClosed()).thenReturn(false)
            `when`(running.configuredTransport()).thenReturn(CarPlayTransport.WIRELESS)
            setField("controller", null)
            CarPlayBackgroundSession.store(running, mock(AndroidMediaSink::class.java), 800, 480, Any(),
                CarPlaySessionDisplay(800, 480, android.view.Surface.ROTATION_0, false, false, 800, 480)) { it() }
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_hint_phone_wireless), phoneHint())
            `when`(running.configuredTransport()).thenReturn(CarPlayTransport.WIRED)
            assertNull(phoneHint())
            // Device removal restores the conditional hint even before the host switches transport.
            shadowOf(usb).removeUsbDevice(device)
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_hint_phone_wireless), phoneHint())
        } finally {
            page.dispose()
            CarPlayBackgroundSession.clear()
            shadowOf(usb).removeUsbDevice(device)
        }
    }

    @Test fun transportHintUsesCurrentControllerBeforeNextConnectionSettings() {
        CarPlayBackgroundSession.clear()
        val running = attachController()
        `when`(running.configuredTransport()).thenReturn(CarPlayTransport.WIRELESS)
        setField("wirelessEnabled", false) // Next attempt prefers wired; this controller is still wireless.
        assertEquals(CarPlayTransport.WIRELESS, invoke("browserTransportForHint"))
        // A session in the process-wide handoff still owns its original transport.
        setField("controller", null)
        CarPlayBackgroundSession.store(running, mock(AndroidMediaSink::class.java), 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, android.view.Surface.ROTATION_0, false, false, 800, 480)) { it() }
        assertEquals(CarPlayTransport.WIRELESS, invoke("browserTransportForHint"))
        `when`(running.isClosed()).thenReturn(true)
        assertNull(invoke("browserTransportForHint"))
        // A partially retired background session has unknown transport.
        CarPlayBackgroundSession::class.java.getDeclaredField("sink").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, null)
        assertTrue(CarPlayBackgroundSession.hasSession())
        assertNull(invoke("browserTransportForHint"))
        CarPlayBackgroundSession.clear()
        setField("connectionSettingsLoaded", false)
        assertNull(invoke("browserTransportForHint"))
        setField("connectionSettingsLoaded", true)
        assertEquals(CarPlayTransport.WIRED, invoke("browserTransportForHint"))
        setField("wirelessEnabled", true)
        assertEquals(CarPlayTransport.WIRELESS, invoke("browserTransportForHint"))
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

    private fun invoke(name: String): Any? = activity.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)
    private fun newIntent(intent: Intent) {
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java)
            .apply { isAccessible = true }.invoke(activity, intent)
    }
    private fun field(name: String): Any? = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)
    private fun setField(name: String, value: Any?) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
}
