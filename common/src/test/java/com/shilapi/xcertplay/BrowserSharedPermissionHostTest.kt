package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercises the real host registry; all permission outcomes are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [HostConnectionSettingsRefreshTest.Bootstrap::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserSharedPermissionHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<CarPlayHostActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val permission = Manifest.permission.BLUETOOTH_CONNECT
    private var originalDisabled = false
    private var originalAudioDisabled = false
    private var originalLocationEnabled = false
    private var originalPermissionGrants: Map<String, Boolean> = emptyMap()
    private var iphoneHistoryPresent = false
    private var iphoneHistoryValue = false
    private val platformRequests = mutableMapOf<Int, Intent>()
    private lateinit var originalMode: BrowserCarPlaySettings.Mode
    private lateinit var originalRunMode: CarPlayRunMode

    @Before fun setup() {
        val history = app.getSharedPreferences("tiplay_permission_requests", 0)
        iphoneHistoryPresent = history.contains(permission)
        iphoneHistoryValue = history.getBoolean(permission, false)
        history.edit().remove(permission).commit()
        // These tests change only Robolectric's synthetic grants. Preserve each
        // effective grant independently so one case cannot affect the next.
        originalPermissionGrants = listOf(
            permission,
            LocalNetworkPermission.PERMISSION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        ).associateWith { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        originalDisabled = BrowserCarPlaySettings.disabled(app)
        originalAudioDisabled = BrowserCarPlayAudioSettings.disabled(app)
        originalLocationEnabled = AirPlayPersistence.loadLocationReportingEnabled(app)
        originalMode = BrowserCarPlaySettings.mode(app)
        originalRunMode = AirPlayPersistence.loadRunMode(app)
        grantBrowserSettingsReceiverPermission()
        shadowOf(app).denyPermissions(permission)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        BrowserCarPlaySettings.setDisabled(app, true)
        BrowserCarPlayAudioSettings.saveDisabled(app, true)
    }

    @After fun cleanup() {
        try {
            controller?.let { c ->
                if (!c.get().isDestroyed) {
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                    if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
                }
            }
            CarPlayBackgroundSession.clear()
            browserReadiness().clear()
            BrowserCarPlaySettings.setDisabled(app, originalDisabled)
            BrowserCarPlayAudioSettings.saveDisabled(app, originalAudioDisabled)
            BrowserCarPlaySettings.saveMode(app, originalMode)
            AirPlayPersistence.saveRunMode(app, originalRunMode)
            AirPlayPersistence.saveLocationReportingEnabled(app, originalLocationEnabled)
        } finally {
            app.getSharedPreferences("tiplay_permission_requests", 0).edit().apply {
                if (iphoneHistoryPresent) putBoolean(permission, iphoneHistoryValue) else remove(permission)
            }.commit()
            for ((name, granted) in originalPermissionGrants) {
                if (granted) shadowOf(app).grantPermissions(name) else shadowOf(app).denyPermissions(name)
            }
        }
    }

    private fun open(saved: Bundle? = null) {
        controller = Robolectric.buildActivity(CarPlayHostActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            if (saved == null) it.setup().visible() else it.create(saved).start().resume().visible()
        }
        requireNotNull(controller).windowFocusChanged(true)
    }

    private fun launch(origin: BrowserPermissionOrigin, permissions: Array<String> = arrayOf(permission)): RuntimePermissionLaunch =
        activity.javaClass.getDeclaredMethod("tryLaunchWirelessPermissions", Array<String>::class.java,
            BrowserPermissionOrigin::class.java).apply { isAccessible = true }
            .invoke(activity, permissions, origin) as RuntimePermissionLaunch

    private fun gate(): FirstUseRuntimePermissionGate =
        activity.javaClass.getDeclaredField("sharedWirelessPermissionGate").apply { isAccessible = true }
            .get(activity) as FirstUseRuntimePermissionGate

    private fun setField(name: String, value: Any?) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
    private fun resumeRestoredStartup() {
        activity.javaClass.getDeclaredMethod("showRestoredPermissionState").apply { isAccessible = true }.invoke(activity)
    }

    private fun requestCode(): Int {
        val code = requireNotNull(shadowOf(activity).lastRequestedPermission).requestCode
        val started = requireNotNull(shadowOf(activity).nextStartedActivityForResult) {
            "The system permission request must launch its result activity"
        }
        assertEquals("The started system request must belong to this launcher", code, started.requestCode)
        platformRequests[code] = started.intent
        return code
    }

    /** Deliver through Activity first so Android retires its in-flight permission request.
     * Direct registry injection is reserved for the deliberately duplicated late result below.
     */
    private fun finishPlatformRequest(code: Int, grants: Map<String, Boolean>) {
        val intent = requireNotNull(platformRequests.remove(code))
        val names = grants.keys.toTypedArray()
        val values = names.map { if (grants.getValue(it)) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED }.toIntArray()
        val result = Intent()
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", names)
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", values)
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, result)
    }

    // The registry injection intentionally simulates a duplicate, already retired result.
    private fun deliver(code: Int, granted: Boolean) =
        activity.activityResultRegistry.dispatchResult(code, mapOf(permission to granted))

    private fun iphoneRequestedBefore(): Boolean =
        app.getSharedPreferences("tiplay_permission_requests", 0).getBoolean(permission, false)

    @Test fun iphoneHistoryIsRecordedOnlyAfterMatchingDeniedResult() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        val code = requestCode()
        assertFalse("Launching is not a completed permission result", iphoneRequestedBefore())
        finishPlatformRequest(code, mapOf(permission to false))
        assertTrue("A matching denial is a completed system result", iphoneRequestedBefore())
    }

    @Test fun iphoneCanceledAndMismatchedResultsDoNotWriteHistory() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        val canceled = requestCode()
        finishPlatformRequest(canceled, emptyMap())
        assertFalse("An empty result cannot establish request history", iphoneRequestedBefore())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        val mismatch = requestCode()
        finishPlatformRequest(mismatch, mapOf(Manifest.permission.RECORD_AUDIO to false))
        assertFalse("A result for a different permission cannot establish history", iphoneRequestedBefore())
    }

    @Test fun anotherOwnerAndBusyIphoneRequestDoNotWriteIphoneHistory() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val code = requestCode()
        assertEquals(RuntimePermissionLaunch.BUSY, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        assertFalse(iphoneRequestedBefore())
        finishPlatformRequest(code, mapOf(permission to false))
        assertFalse("Another owner's result cannot write iPhone history", iphoneRequestedBefore())
    }

    @Test fun lateOldRequestCannotReleaseAnotherEntryTicket() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val old = requestCode()
        assertEquals(RuntimePermissionLaunch.BUSY, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        finishPlatformRequest(old, mapOf(permission to false))
        assertFalse("The first platform result retires its ticket", gate().busy)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        val current = requestCode()
        assertNotEquals(old, current)
        deliver(old, false)
        assertTrue("A late old registry key cannot release the new ticket", gate().busy)
        finishPlatformRequest(current, mapOf(permission to false))
        assertFalse(gate().busy)
    }

    @Test fun busyAndCanceledStartupPreserveLocalPermissionHistory() {
        open()
        val prefs = app.getSharedPreferences("tiplay_browser_link", 0)
        val before = LocalNetworkPermission.requestedHistory(app)
        try {
            prefs.edit().remove("local_network_requested").commit()
            shadowOf(app).denyPermissions(LocalNetworkPermission.PERMISSION)
            assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
            val old = requestCode()
            assertEquals(RuntimePermissionLaunch.BUSY, launch(BrowserPermissionOrigin.WIRELESS_STARTUP,
                arrayOf(LocalNetworkPermission.PERMISSION)))
            assertFalse("Busy must not mark local network as requested", LocalNetworkPermission.requestedBefore(app))
            finishPlatformRequest(old, mapOf(permission to false))
            assertFalse(gate().busy)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.WIRELESS_STARTUP,
                arrayOf(LocalNetworkPermission.PERMISSION)))
            val localCode = requestCode()
            val state = Bundle()
            requireNotNull(controller).saveInstanceState(state)
            assertTrue("Recreated startup can offer neutral local-network recovery", state.getBoolean("browser_permission_local_uncertain"))
            assertFalse("A launched request does not write history before a real result", LocalNetworkPermission.requestedBefore(app))
            finishPlatformRequest(localCode, emptyMap())
            assertFalse(gate().busy)
            assertFalse("Canceled request leaves history untouched", LocalNetworkPermission.requestedBefore(app))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.WIRELESS_STARTUP,
                arrayOf(LocalNetworkPermission.PERMISSION)))
            val deniedCode = requestCode()
            finishPlatformRequest(deniedCode, mapOf(LocalNetworkPermission.PERMISSION to false))
            assertTrue("An actual matching result marks history", LocalNetworkPermission.requestedBefore(app))
        } finally {
            prefs.edit().apply {
                if (before.present) putBoolean("local_network_requested", before.value) else remove("local_network_requested")
            }.commit()
        }
    }

    @Test fun recreationDoesNotRestoreBusyOrLetAnOldKeyReleaseANewTicket() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val old = requestCode()
        val saved = Bundle()
        requireNotNull(controller).saveInstanceState(saved).pause().stop().destroy()
        controller = null
        open(saved)
        assertFalse("Recreation does not restore a stale in-memory ticket", gate().busy)
        // Android preserves the in-flight platform request across recreation. It must finish
        // before a new platform request can be accepted; delivering a registry map alone does
        // not clear Activity's own in-flight permission state.
        finishPlatformRequest(old, mapOf(permission to false))
        assertFalse("Finishing the retired request cannot create a ticket", gate().busy)
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val current = requestCode()
        assertNotEquals(old, current)
        deliver(old, false)
        assertTrue("Old result must not consume the new Activity's ticket", gate().busy)
        finishPlatformRequest(current, mapOf(permission to false))
        assertFalse(gate().busy)
    }

    @Test fun recreationDoesNotTreatAnOverlappingSystemRequestAsGranted() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val old = requestCode()
        val saved = Bundle()
        requireNotNull(controller).saveInstanceState(saved).pause().stop().destroy()
        controller = null
        open(saved)
        assertFalse(gate().busy)
        // The framework synchronously returns an empty result while the earlier system
        // permission request is still active. It must not be mistaken for a grant.
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
        assertFalse("A platform-canceled overlapping request must not stay busy", gate().busy)
        assertFalse("A canceled request after recreation must remain retryable", iphoneRequestedBefore())
        assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(permission))
        finishPlatformRequest(old, mapOf(permission to false))
        assertFalse(gate().busy)
        assertFalse("A retired result cannot write iPhone history", iphoneRequestedBefore())
    }

    @Test fun restoredStartupDoesNotRepromptAnUnresolvedPermission() {
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveLocationReportingEnabled(app, false)
        val saved = Bundle().apply {
            putString("browser_permission_origin", BrowserPermissionOrigin.WIRELESS_STARTUP.name)
            putBoolean("browser_permission_start_check", true)
        }
        open(saved)
        assertNull("A recreated host must not immediately replay the old permission dialog",
            shadowOf(activity).lastRequestedPermission)
        assertFalse(gate().busy)
        val field = activity.javaClass.getDeclaredField("restoredPermissionOrigin").apply { isAccessible = true }
        assertNull("Actual focus return retires the saved hint", field.get(activity))
    }

    @Test fun restoredGrantedWirelessContinuesExistingMicrophonePrerequisite() {
        open()
        reportReadyBrowser()
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlayAudioSettings.saveDisabled(app, false)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val requests = mutableListOf<String>()
        setField("microphonePermission", object : ActivityResultLauncher<String>() {
            override fun launch(input: String, options: ActivityOptionsCompat?) { requests += input }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestPermission()
        })
        setField("restoredPermissionOrigin", BrowserPermissionOrigin.LOCAL_NETWORK)
        setField("restoredWirelessStartCheck", true)
        setField("browserConnectionRequested", true)
        setField("wirelessEnabled", true)
        setField("wirelessHotspotMode", WirelessHotspotMode.MANUAL)
        setField("microphonePermissionResolved", false)
        setField("locationPermissionAvailable", true)
        resumeRestoredStartup()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), requests)
        assertFalse("The old wireless prompt is not replayed", gate().busy)
        // The wireless grant can be revoked while microphone authorization is open.
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        setField("microphonePermissionResolved", true)
        activity.javaClass.getDeclaredMethod("requestStartupPrerequisites").apply { isAccessible = true }.invoke(activity)
        assertFalse("An asynchronous prerequisite must not re-prompt old wireless", gate().busy)
        assertEquals(true, activity.javaClass.getDeclaredField("restoredStartupNoWirelessPrompt")
            .apply { isAccessible = true }.get(activity))
        // This callback is only wired to a successfully committed, explicit wireless/ALL choice.
        activity.javaClass.getDeclaredMethod("resumeAfterExplicitWirelessModeSelection").apply { isAccessible = true }.invoke(activity)
        assertTrue("An explicit wireless mode choice can retry", gate().busy)
    }

    @Test fun restoredGrantedWirelessContinuesExistingLocationPrerequisite() {
        open()
        reportReadyBrowser()
        BrowserCarPlaySettings.setDisabled(app, false)
        BrowserCarPlayAudioSettings.saveDisabled(app, true)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val requests = mutableListOf<List<String>>()
        setField("locationPermission", object : ActivityResultLauncher<Array<String>>() {
            override fun launch(input: Array<String>, options: ActivityOptionsCompat?) { requests += input.toList() }
            override fun unregister() = Unit
            override fun getContract() = ActivityResultContracts.RequestMultiplePermissions()
        })
        setField("restoredPermissionOrigin", BrowserPermissionOrigin.LOCAL_NETWORK)
        setField("restoredWirelessStartCheck", true)
        setField("browserConnectionRequested", true)
        setField("wirelessEnabled", true)
        setField("wirelessHotspotMode", WirelessHotspotMode.MANUAL)
        setField("microphonePermissionResolved", true)
        setField("locationReportingEnabled", true)
        setField("locationPermissionAvailable", false)
        setField("awaitingLocationPermission", false)
        resumeRestoredStartup()
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), requests.single().toSet())
        assertFalse("The old wireless prompt is not replayed", gate().busy)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        setField("awaitingLocationPermission", false)
        setField("locationPermissionAvailable", true)
        activity.javaClass.getDeclaredMethod("requestStartupPrerequisites").apply { isAccessible = true }.invoke(activity)
        assertFalse("A later location callback must not re-prompt old wireless", gate().busy)
    }

    @Test fun resultConsumedAfterSaveDoesNotRestorePermanentBusy() {
        open()
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.CAR_BLUETOOTH))
        val old = requestCode()
        val saved = Bundle()
        requireNotNull(controller).saveInstanceState(saved)
        assertTrue(deliver(old, false))
        requireNotNull(controller).pause().stop().destroy()
        controller = null
        open(saved)
        assertFalse("A stale saved owner must never recreate busy", gate().busy)
        assertEquals(RuntimePermissionLaunch.STARTED, launch(BrowserPermissionOrigin.IPHONE_BLUETOOTH))
    }
}
