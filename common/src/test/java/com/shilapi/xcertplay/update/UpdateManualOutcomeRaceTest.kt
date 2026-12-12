package com.shilapi.xcertplay.update

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.useHeadUnitMode
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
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

/** All network responses and both activity workers are local and controlled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateManualOutcomeRaceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()
    private var originalFlags = 0
    private var originalVersion: String? = null
    private var hadMode = false
    private var originalMode: String? = null
    private val old = release("v999998.0.0")
    private val latest = release("v999999.0.0")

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
            val editor = app.getSharedPreferences("xcertplay_airplay", 0).edit()
            if (hadMode) editor.putString("run_mode", originalMode) else editor.remove("run_mode")
            editor.commit()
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

    private fun stage(activity: DiPlayActivity) =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name

    private fun beginManual(activity: DiPlayActivity,
        request: (Context, UpdateAvailability.ChannelSnapshot) -> UpdateCheckOutcome): Runnable {
        var captured: Runnable? = null
        activity.updateCheckWorker = { captured = it }
        activity.updateCheckRequest = request
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "checkForUpdates")
        assertEquals("CHECKING", stage(activity))
        return requireNotNull(captured)
    }

    private fun runOffMain(worker: Runnable) {
        val thrown = AtomicReference<Throwable?>(null)
        val thread = Thread {
            try { worker.run() } catch (failure: Throwable) { thrown.set(failure) }
        }
        thread.start()
        thread.join(5_000)
        assertFalse("controlled worker did not finish", thread.isAlive)
        thrown.get()?.let { throw AssertionError("controlled worker failed", it) }
    }

    private fun failedDetailed(context: Context, snapshot: UpdateAvailability.ChannelSnapshot): UpdateCheckOutcome =
        UpdateCheck.checkDetailed(context, force = true, expectedSnapshot = snapshot, openConnection = { url ->
            object : HttpURLConnection(url) {
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun getResponseCode() = 200
                override fun getInputStream() = ByteArrayInputStream("invalid synthetic JSON".toByteArray())
            }
        })

    private fun release(tag: String) = UpdateRelease(tag, "TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/$tag/TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/$tag/SHA256SUMS.txt")

    private fun newerSuccess(other: DiPlayActivity) {
        val ticket = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(other, ticket, 2_001L, latest, failed = false))
    }

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    private fun assertLatestShown(activity: DiPlayActivity) {
        assertEquals(latest, UpdateAvailability.available(app, "0.2.20"))
        assertEquals("AVAILABLE", stage(activity))
        assertEquals(latest, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
    }

    @Test fun oldFinishedFailureCannotOverwriteNewSameChannelSuccess() {
        val first = start()
        val other = start()
        val actual = AtomicReference<UpdateCheckOutcome>()
        val worker = beginManual(first) { context, snapshot ->
            failedDetailed(context, snapshot).also { actual.set(it) }
        }
        runOffMain(worker)
        assertEquals(UpdateCheckResult.Failed, actual.get().result)
        assertNotNull("old failure must already have had a ticket", actual.get().ticket)
        assertEquals("CHECKING", stage(first)) // UI callback is still queued on paused main.
        newerSuccess(other)
        drain()
        assertLatestShown(first)
    }

    @Test fun uncontestedTicketedFailureKeepsPreviousCacheAndShowsFailure() {
        val first = start()
        UpdateAvailability.save(app, old)
        val actual = AtomicReference<UpdateCheckOutcome>()
        val worker = beginManual(first) { context, snapshot ->
            failedDetailed(context, snapshot).also { actual.set(it) }
        }
        runOffMain(worker)
        assertNotNull(actual.get().ticket)
        drain()
        assertEquals("FAILED", stage(first))
        assertEquals(first.getString(R.string.settings_update_check_failed), ReflectionHelpers.getField<String?>(first, "updateMessage"))
        assertEquals(old, UpdateAvailability.available(app, "0.2.20"))
    }

    @Test fun failureBeforeTicketCannotOverwriteNewSameChannelSuccess() {
        val first = start()
        val other = start()
        val worker = beginManual(first) { _, _ -> throw IOException("synthetic network-selection failure") }
        runOffMain(worker)
        assertEquals("CHECKING", stage(first))
        newerSuccess(other)
        drain()
        assertLatestShown(first)
    }

    private fun olderInFlightSuccessAfterTicketlessFailure(hasUpdate: Boolean) {
        val first = start()
        val other = start()
        val inFlight = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        // B has already started when A samples its scheduling checkpoint.
        val worker = beginManual(first) { _, _ -> throw IOException("synthetic network-selection failure") }
        runOffMain(worker)
        assertEquals("CHECKING", stage(first))
        assertTrue(UpdateAvailability.finishCheck(other, inFlight, 2_001L,
            if (hasUpdate) latest else null, failed = false))
        drain()
        if (hasUpdate) {
            assertLatestShown(first)
        } else {
            assertEquals("IDLE", stage(first))
            assertNull(ReflectionHelpers.getField<String?>(first, "updateMessage"))
            assertNull(UpdateAvailability.available(app, "0.2.20"))
        }
    }

    @Test fun earlierInFlightTicketSuccessWithUpdateSupersedesTicketlessFailure() =
        olderInFlightSuccessAfterTicketlessFailure(hasUpdate = true)

    @Test fun earlierInFlightTicketSuccessWithoutUpdateSupersedesTicketlessFailure() =
        olderInFlightSuccessAfterTicketlessFailure(hasUpdate = false)

    @Test fun uncontestedFailureBeforeTicketShowsFailureAndKeepsCache() {
        val first = start()
        UpdateAvailability.save(app, old)
        val worker = beginManual(first) { _, _ -> throw IOException("synthetic network-selection failure") }
        runOffMain(worker)
        drain()
        assertEquals("FAILED", stage(first))
        assertEquals(first.getString(R.string.settings_update_check_failed), ReflectionHelpers.getField<String?>(first, "updateMessage"))
        assertEquals(old, UpdateAvailability.available(app, "0.2.20"))
    }

    @Test fun startedNewTicketKeepsCompletedFailureUntilNewSuccess() {
        val first = start()
        val other = start()
        UpdateAvailability.save(app, old)
        val worker = beginManual(first) { context, snapshot -> failedDetailed(context, snapshot) }
        runOffMain(worker)
        val inFlight = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        drain()
        assertEquals("FAILED", stage(first))
        assertEquals(first.getString(R.string.settings_update_check_failed), ReflectionHelpers.getField<String?>(first, "updateMessage"))
        assertEquals(old, UpdateAvailability.available(app, "0.2.20"))
        assertTrue(UpdateAvailability.finishCheck(other, inFlight, 2_001L, latest, failed = false))
        drain()
        assertLatestShown(first)
    }

    @Test fun newerFailureDoesNotEraseAlreadyDisplayedFailure() {
        val first = start()
        val other = start()
        UpdateAvailability.save(app, old)
        val worker = beginManual(first) { context, snapshot -> failedDetailed(context, snapshot) }
        runOffMain(worker)
        val inFlight = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        drain()
        assertEquals("FAILED", stage(first))
        assertTrue(UpdateAvailability.finishCheck(other, inFlight, 2_001L, null, failed = true))
        drain()
        assertEquals("FAILED", stage(first))
        assertEquals(first.getString(R.string.settings_update_check_failed), ReflectionHelpers.getField<String?>(first, "updateMessage"))
        assertEquals(old, UpdateAvailability.available(app, "0.2.20"))
    }

    @Test fun laterSuccessWithoutUpdateClearsAlreadyDisplayedFailure() {
        val first = start()
        val other = start()
        UpdateAvailability.save(app, old)
        val worker = beginManual(first) { context, snapshot -> failedDetailed(context, snapshot) }
        runOffMain(worker)
        val inFlight = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        drain()
        assertEquals("FAILED", stage(first))
        assertTrue(UpdateAvailability.finishCheck(other, inFlight, 2_001L, null, failed = false))
        drain()
        assertEquals("IDLE", stage(first))
        assertNull(ReflectionHelpers.getField<String?>(first, "updateMessage"))
        assertNull(UpdateAvailability.available(app, "0.2.20"))
    }

    private fun otherCompletesAfterOldUiOwnershipRead(failed: Boolean) {
        val first = start()
        val other = start()
        UpdateAvailability.save(app, old)
        val worker = beginManual(first) { context, snapshot -> failedDetailed(context, snapshot) }
        runOffMain(worker)
        val inFlight = requireNotNull(UpdateAvailability.beginCheck(other, 2_000L, force = true))
        var hookRan = false
        first.afterUpdateCheckOwnershipRead = {
            if (!hookRan) {
                hookRan = true
                assertTrue(UpdateAvailability.finishCheck(other, inFlight, 2_001L, null, failed = failed))
            }
        }
        try { drain() } finally { first.afterUpdateCheckOwnershipRead = {} }
        assertTrue("new result must complete after the old callback's ownership read", hookRan)
        if (failed) {
            assertEquals("FAILED", stage(first))
            assertEquals(first.getString(R.string.settings_update_check_failed), ReflectionHelpers.getField<String?>(first, "updateMessage"))
            assertEquals(old, UpdateAvailability.available(app, "0.2.20"))
        } else {
            assertEquals("IDLE", stage(first))
            assertNull(ReflectionHelpers.getField<String?>(first, "updateMessage"))
            assertNull(UpdateAvailability.available(app, "0.2.20"))
        }
    }

    @Test fun successAfterOwnershipReadStillClearsOldFailure() =
        otherCompletesAfterOldUiOwnershipRead(failed = false)

    @Test fun failureAfterOwnershipReadStillKeepsOldFailure() =
        otherCompletesAfterOldUiOwnershipRead(failed = true)
}
