package com.shilapi.xcertplay.update

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.useHeadUnitMode
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.util.ReflectionHelpers

/** Synthetic HTTP and two Activity instances; never opens a real socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateManualEpochIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()
    private val workers = mutableListOf<Runnable>()
    private val networkCalls = AtomicInteger()
    private var originalFlags = 0
    private var originalVersion: String? = null
    private var hadMode = false
    private var originalMode: String? = null

    private val current = UpdateRelease("v999999.0.0", "TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0/TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0/SHA256SUMS.txt")
    private val response = """[{"tag_name":"v999999.0.0","draft":false,"prerelease":false,"assets":[{"name":"TiPlay.apk","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/v999999.0.0/TiPlay.apk"},{"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/v999999.0.0/SHA256SUMS.txt"}]}]"""

    @Before fun setup() {
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        originalVersion = packageInfo.versionName
        packageInfo.versionName = "0.2.20"
        shadowOf(app.packageManager).installPackage(packageInfo)
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        val mode = app.getSharedPreferences("xcertplay_airplay", 0)
        hadMode = mode.contains("run_mode")
        originalMode = mode.getString("run_mode", null)
        useHeadUnitMode(app)
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try {
            controllers.asReversed().forEach { it.pause().stop().destroy() }
            UpdateAvailability.clearAllForTest(app)
        } finally {
            val edit = app.getSharedPreferences("xcertplay_airplay", 0).edit()
            if (hadMode) edit.putString("run_mode", originalMode) else edit.remove("run_mode")
            edit.commit()
            app.applicationInfo.flags = originalFlags
            val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
            packageInfo.versionName = originalVersion
            shadowOf(app.packageManager).installPackage(packageInfo)
        }
    }

    private fun start(): DiPlayActivity {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        controller.get().scheduleOpenUpdateCheck = {}
        controllers.add(controller)
        return controller.create().start().resume().visible().get()
    }

    private fun beginManual(activity: DiPlayActivity, request: (android.content.Context, UpdateAvailability.ChannelSnapshot) -> UpdateCheckOutcome) {
        activity.updateCheckWorker = { workers.add(it) }
        activity.updateCheckRequest = request
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "checkForUpdates")
        assertEquals("CHECKING", stage(activity))
        assertEquals(1, workers.size)
    }

    private fun stage(activity: DiPlayActivity) =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name

    private fun checked(context: android.content.Context, snapshot: UpdateAvailability.ChannelSnapshot,
                        onOpen: () -> Unit = {}, body: String = response): UpdateCheckOutcome =
        UpdateCheck.checkDetailed(context, force = true, expectedSnapshot = snapshot, openConnection = { url ->
            networkCalls.incrementAndGet()
            onOpen()
            fakeConnection(url, body)
        })

    private fun fakeConnection(url: URL, body: String) = object : HttpURLConnection(url) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
    }

    private fun switchInOtherWindow(other: DiPlayActivity, roundTrip: Boolean) {
        UpdateAvailability.setChannel(other, UpdateChannel.BETA)
        if (roundTrip) UpdateAvailability.setChannel(other, UpdateChannel.STABLE)
        UpdateAvailability.save(other, current)
    }

    private fun assertNotMisreported(activity: DiPlayActivity) {
        assertNotEquals("FAILED", stage(activity))
        val message = ReflectionHelpers.getField<String?>(activity, "updateMessage")
        assertNotEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_update_check_failed), message)
        assertNotEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_failed), message)
    }

    private fun queuedChange(roundTrip: Boolean) {
        val first = start()
        val other = start()
        beginManual(first) { context, snapshot -> checked(context, snapshot) }
        switchInOtherWindow(other, roundTrip)
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("A stale queued request must not open even one connection", 0, networkCalls.get())
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertNotMisreported(first)
        assertNotEquals("CHECKING", stage(first))
    }

    @Test fun queuedManualCheckCannotStartOnChangedChannel() = queuedChange(roundTrip = false)
    @Test fun queuedManualCheckCannotStartAfterChannelRoundTrip() = queuedChange(roundTrip = true)

    private fun inFlightChange(roundTrip: Boolean, failResponse: Boolean) {
        val first = start()
        val other = start()
        beginManual(first) { context, snapshot ->
            checked(context, snapshot, onOpen = { switchInOtherWindow(other, roundTrip) },
                body = if (failResponse) "invalid synthetic json" else response.replace("999999.0.0", "999998.0.0"))
        }
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, networkCalls.get())
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertNotMisreported(first)
        assertNotEquals("CHECKING", stage(first))
    }

    @Test fun inFlightResultCannotReplaceOtherChannelsCache() = inFlightChange(roundTrip = false, failResponse = false)
    @Test fun inFlightFailureAfterChannelChangeIsNotReported() = inFlightChange(roundTrip = false, failResponse = true)
    @Test fun inFlightResultAfterRoundTripCannotReplaceNewCache() = inFlightChange(roundTrip = true, failResponse = false)
    @Test fun inFlightFailureAfterRoundTripIsNotReported() = inFlightChange(roundTrip = true, failResponse = true)

    @Test fun staleExpectedSnapshotCannotInvalidateCurrentTicket() {
        val old = UpdateAvailability.channelSnapshot(app)
        UpdateAvailability.setChannel(app, UpdateChannel.BETA)
        val active = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true,
            expectedSnapshot = UpdateAvailability.channelSnapshot(app)))
        assertNull(UpdateAvailability.beginCheck(app, 1_001L, force = true, expectedSnapshot = old))
        assertTrue("Rejecting the old epoch must not supersede a valid check",
            UpdateAvailability.finishCheck(app, active, 1_002L, current, failed = false))
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
    }

    @Test fun currentChannelSuccessAndFailureStillReachUi() {
        val activity = start()
        beginManual(activity) { context, snapshot -> checked(context, snapshot) }
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("AVAILABLE", stage(activity))
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertEquals(1, networkCalls.get())
        beginManual(activity) { context, snapshot ->
            UpdateCheck.checkDetailed(context, force = true, expectedSnapshot = snapshot, openConnection = {
                networkCalls.incrementAndGet()
                throw IOException("synthetic failure")
            })
        }
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("FAILED", stage(activity))
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.settings_update_check_failed),
            ReflectionHelpers.getField<String?>(activity, "updateMessage"))
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertEquals(2, networkCalls.get())
    }
}
