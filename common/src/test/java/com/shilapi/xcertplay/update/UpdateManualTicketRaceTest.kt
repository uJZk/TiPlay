package com.shilapi.xcertplay.update

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.useHeadUnitMode
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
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

/** Two head-unit windows with synthetic HTTP; worker ordering is explicitly controlled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateManualTicketRaceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val windows = mutableListOf<ActivityController<DiPlayActivity>>()
    private val workers = mutableListOf<Runnable>()
    private var flags = 0
    private var version: String? = null
    private var hadMode = false
    private var mode: String? = null
    private val calls = AtomicInteger()
    private val current = release("v999999.0.0")
    private val old = release("v999998.0.0")

    private fun release(tag: String) = UpdateRelease(tag, "TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/$tag/TiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/$tag/SHA256SUMS.txt")
    private fun catalog(tag: String) = """[{"tag_name":"$tag","draft":false,"prerelease":false,"assets":[{"name":"TiPlay.apk","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/$tag/TiPlay.apk"},{"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/$tag/SHA256SUMS.txt"}]}]"""

    @Before fun setup() {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        version = info.versionName
        info.versionName = "0.2.20"
        shadowOf(app.packageManager).installPackage(info)
        flags = app.applicationInfo.flags
        app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        val prefs = app.getSharedPreferences("xcertplay_airplay", 0)
        hadMode = prefs.contains("run_mode")
        mode = prefs.getString("run_mode", null)
        useHeadUnitMode(app)
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try {
            windows.asReversed().forEach { it.pause().stop().destroy() }
            UpdateAvailability.clearAllForTest(app)
        } finally {
            val edit = app.getSharedPreferences("xcertplay_airplay", 0).edit()
            if (hadMode) edit.putString("run_mode", mode) else edit.remove("run_mode")
            edit.commit()
            app.applicationInfo.flags = flags
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            info.versionName = version
            shadowOf(app.packageManager).installPackage(info)
        }
    }

    private fun window(): DiPlayActivity {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "settings"))
        controller.get().scheduleOpenUpdateCheck = {}
        windows.add(controller)
        val activity = controller.create().start().resume().visible().get()
        val category = activity.javaClass.getDeclaredField("settingsCategory").apply { isAccessible = true }
        category.set(activity, category.type.enumConstants.single { (it as Enum<*>).name == "ABOUT" })
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "render")
        return activity
    }

    private fun stage(activity: DiPlayActivity) =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name

    private fun beginManual(activity: DiPlayActivity,
                            request: (Context, UpdateAvailability.ChannelSnapshot) -> UpdateCheckOutcome) {
        activity.updateCheckWorker = { workers.add(it) }
        activity.updateCheckRequest = request
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "checkForUpdates")
        assertEquals("CHECKING", stage(activity))
        assertEquals(1, workers.size)
    }

    private fun fakeConnection(url: URL, body: String) = object : HttpURLConnection(url) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
    }

    private fun realCheck(context: Context, snapshot: UpdateAvailability.ChannelSnapshot, body: String,
                          onOpen: () -> Unit = {}): UpdateCheckOutcome =
        UpdateCheck.checkDetailed(context, force = true, expectedSnapshot = snapshot, openConnection = { url ->
            calls.incrementAndGet()
            onOpen()
            fakeConnection(url, body)
        })

    private fun visibleText(view: View): Sequence<String> = sequence {
        if (view is TextView && view.isShown) yield(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(visibleText(view.getChildAt(i)))
    }

    private fun assertCurrentShown(activity: DiPlayActivity) {
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertEquals("AVAILABLE", stage(activity))
        assertEquals(current, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
        assertTrue(visibleText(activity.window.decorView).any {
            it == activity.getString(R.string.settings_update_available_version, current.tagName)
        })
    }

    private fun changeAfterSelection(roundTrip: Boolean) {
        val first = window()
        val second = window()
        var selections = 0
        lateinit var outcome: UpdateCheckOutcome
        beginManual(first) { context, expected ->
            // This boundary represents a successful network selection. The actual
            // ticket has not yet been created and no connection has been opened.
            selections++
            UpdateAvailability.setChannel(second, UpdateChannel.BETA)
            if (roundTrip) UpdateAvailability.setChannel(second, UpdateChannel.STABLE)
            UpdateAvailability.save(second, current)
            realCheck(context, expected, catalog(old.tagName)).also { outcome = it }
        }
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, selections)
        assertEquals(0, calls.get())
        assertNull(outcome.ticket)
        assertEquals(UpdateCheckResult.Skipped, outcome.result)
        assertCurrentShown(first)
    }

    @Test fun channelChangeAfterNetworkSelectionCannotOpenHttp() = changeAfterSelection(false)
    @Test fun channelRoundTripAfterNetworkSelectionCannotOpenHttp() = changeAfterSelection(true)

    @Test fun newerSameChannelManualCheckSupersedesOldAndDisplaysNewCache() {
        val first = window()
        val second = window()
        lateinit var oldOutcome: UpdateCheckOutcome
        lateinit var newOutcome: UpdateCheckOutcome
        beginManual(first) { context, expected ->
            realCheck(context, expected, catalog(old.tagName), onOpen = {
                newOutcome = realCheck(second, UpdateAvailability.channelSnapshot(second), catalog(current.tagName))
            }).also { oldOutcome = it }
        }
        workers.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, calls.get())
        assertEquals(UpdateCheckResult.Available(current), newOutcome.result)
        assertEquals(UpdateCheckResult.Superseded, oldOutcome.result)
        assertNotEquals(oldOutcome.ticket, newOutcome.ticket)
        assertCurrentShown(first)
    }

    @Test fun activeManualTicketBlocksNormalBackgroundLookup() {
        val snapshot = UpdateAvailability.channelSnapshot(app)
        val manual = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true, expectedSnapshot = snapshot))
        assertEquals(UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT, UpdateAvailability.openCheckGate(app, 1_001L))
        val background = UpdateCheck.checkDetailed(app, force = false, expectedSnapshot = snapshot, openConnection = { url ->
            calls.incrementAndGet(); fakeConnection(url, "[]")
        })
        assertEquals(UpdateCheckResult.Skipped, background.result)
        assertNull(background.ticket)
        assertEquals(0, calls.get())
        assertTrue(UpdateAvailability.finishCheck(app, manual, 1_002L, current, failed = false))
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
    }

    private fun newerCacheBeforeUiCallback(oldBody: String, expected: UpdateCheckResult) {
        val first = window()
        val second = window()
        val result = AtomicReference<UpdateCheckOutcome>()
        beginManual(first) { context, snapshot ->
            realCheck(context, snapshot, oldBody).also(result::set)
        }
        val pending = workers.removeAt(0)
        val error = AtomicReference<Throwable>()
        val thread = Thread({ try { pending.run() } catch (failure: Throwable) { error.set(failure) } }, "synthetic-old-check")
        thread.start()
        thread.join(5_000)
        assertFalse("old worker must finish and queue its main-thread result", thread.isAlive)
        assertNull(error.get())
        assertEquals(expected, result.get().result)
        assertEquals("CHECKING", stage(first))
        val newer = realCheck(second, UpdateAvailability.channelSnapshot(second), catalog(current.tagName))
        assertEquals(UpdateCheckResult.Available(current), newer.result)
        assertNotEquals(result.get().ticket, newer.ticket)
        assertEquals(current, UpdateAvailability.available(app, "0.2.20"))
        assertEquals("Old UI callback must still be queued", "CHECKING", stage(first))
        shadowOf(Looper.getMainLooper()).idle()
        assertCurrentShown(first)
    }

    @Test fun acceptedOldAvailableCannotOverrideNewerCacheBeforeUiCallback() =
        newerCacheBeforeUiCallback(catalog(old.tagName), UpdateCheckResult.Available(old))

    @Test fun acceptedOldUpToDateCannotHideNewerCacheBeforeUiCallback() =
        newerCacheBeforeUiCallback("[]", UpdateCheckResult.UpToDate)
}
