package com.shilapi.xcertplay.update

import android.content.Intent
import android.content.pm.ApplicationInfo
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.A2uiDownloadProgressView
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.useHeadUnitMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateDownloadActivityOwnershipTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var originalFlags = 0
    private lateinit var originalRunMode: CarPlayRunMode
    private val release = UpdateRelease("v999999.0.0-beta.1", "DiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0-beta.1/DiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0-beta.1/SHA256SUMS.txt")

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        originalRunMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.BETA)
        UpdateAvailability.save(app, release)
    }
    @After fun cleanup() {
        UpdateDownloadAttempt.invalidateAll()
        try { UpdateAvailability.clearAllForTest(app) }
        finally {
            AirPlayPersistence.saveRunMode(app, originalRunMode)
            app.applicationInfo.flags = originalFlags
        }
    }
    private fun markAvailable(activity: DiPlayActivity) {
        assertFalse("test activity must not be finishing", activity.isFinishing)
        assertTrue("test activity must support updates", UpdateAvailability.updatesSupported(activity))
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0.1.0-beta.1"
        assertTrue("selected release must be current", UpdateAvailability.isCurrent(activity, UpdateChannel.BETA, version, release))
        DiPlayActivity::class.java.getDeclaredField("updateRelease").apply { isAccessible = true }.set(activity, release)
        val stage = DiPlayActivity::class.java.getDeclaredField("updateStage").apply { isAccessible = true }
        stage.set(activity, stage.type.enumConstants.first { (it as Enum<*>).name == "AVAILABLE" })
    }
    private fun begin(activity: DiPlayActivity): UpdateDownloadAttempt.Token {
        activity.updateDownloadWorker = { /* Do not run network work. */ }
        markAvailable(activity)
        DiPlayActivity::class.java.getDeclaredMethod("downloadUpdate").apply { isAccessible = true }.invoke(activity)
        return DiPlayActivity::class.java.getDeclaredField("updateDownloadAttempt").apply { isAccessible = true }
            .get(activity) as UpdateDownloadAttempt.Token
    }

    @Test fun destroyingOldActivityCannotRetireNewActivityAttempt() {
        val first = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        val second = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val old = begin(first.get())
            assertTrue(UpdateDownloadAttempt.isCurrent(old))
            val current = begin(second.get())
            assertFalse(UpdateDownloadAttempt.isCurrent(old))
            assertTrue(UpdateDownloadAttempt.isCurrent(current))
            first.destroy()
            assertTrue(UpdateDownloadAttempt.isCurrent(current))
        } finally {
            if (!first.get().isDestroyed) first.destroy()
            second.destroy()
        }
    }

    @Test fun checkingInAnotherWindowDoesNotRetireCurrentDownload() {
        val first = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        val second = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val current = begin(first.get())
            second.get().updateCheckWorker = { /* Do not run the network check. */ }
            DiPlayActivity::class.java.getDeclaredMethod("checkForUpdates").apply { isAccessible = true }.invoke(second.get())
            assertTrue(UpdateDownloadAttempt.isCurrent(current))
        } finally { first.destroy(); second.destroy() }
    }

    @Test fun seriousWorkerErrorDeletesPartialFilesReportsFailureAndPropagates() {
        assertWorkerFailure(AssertionError("synthetic error"), interrupted = false)
    }

    @Test fun interruptedWorkerDeletesPartialFilesReportsFailureAndPreservesInterrupt() {
        assertWorkerFailure(InterruptedException("synthetic interruption"), interrupted = true)
    }

    private fun assertWorkerFailure(failure: Throwable, interrupted: Boolean) {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val activity = controller.get()
            markAvailable(activity)
            val directory = AtomicReference<File>()
            val actualError = AtomicReference<Throwable>()
            val interruptedOnExit = AtomicBoolean()
            lateinit var worker: Thread
            activity.beforeUpdateDownload = { target ->
                directory.set(target)
                target.mkdirs()
                File(target, "partial.synthetic").writeText("temporary")
                throw failure
            }
            activity.updateDownloadWorker = { task ->
                worker = Thread {
                    try { task.run() } finally { interruptedOnExit.set(Thread.currentThread().isInterrupted) }
                }.apply { uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> actualError.set(error) }; start() }
            }
            DiPlayActivity::class.java.getDeclaredMethod("downloadUpdate").apply { isAccessible = true }.invoke(activity)
            worker.join(5000)
            assertFalse("worker must terminate", worker.isAlive)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("partial files must be removed", requireNotNull(directory.get()).exists())
            val stage = DiPlayActivity::class.java.getDeclaredField("updateStage").apply { isAccessible = true }.get(activity)
            assertEquals("FAILED", (stage as Enum<*>).name)
            assertEquals(interrupted, interruptedOnExit.get())
            if (failure is Error) assertSame(failure, actualError.get()) else assertNull(actualError.get())
        } finally { controller.destroy() }
    }

    @Test fun unknownDownloadLengthShowsBusyTextWithoutAFalsePercentage() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val activity = controller.get()
            val stage = DiPlayActivity::class.java.getDeclaredField("updateStage").apply { isAccessible = true }
            stage.set(activity, stage.type.enumConstants.first { (it as Enum<*>).name == "DOWNLOADING" })
            val progress = DiPlayActivity::class.java.getDeclaredField("updateProgress").apply { isAccessible = true }
            val row = DiPlayActivity::class.java.getDeclaredMethod("updateRow").apply { isAccessible = true }
            val control = DiPlayActivity::class.java.getDeclaredField("aboutDownloadProgress").apply { isAccessible = true }
            val dispose = DiPlayActivity::class.java.getDeclaredMethod("disposeAboutDownloadProgress").apply { isAccessible = true }
            fun phoneText(): String {
                val group = row.invoke(activity) as android.view.ViewGroup
                val actual = control.get(activity) as A2uiDownloadProgressView
                assertSame(actual.view, group.getChildAt(0))
                return actual.currentText
            }
            progress.set(activity, null)
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_downloading_indeterminate), phoneText())
            dispose.invoke(activity)
            progress.set(activity, 42)
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_downloading, 42), phoneText())
            dispose.invoke(activity)
            AirPlayPersistence.saveRunMode(app, CarPlayRunMode.HEAD_UNIT)
            progress.set(activity, null)
            val legacy = row.invoke(activity) as android.view.ViewGroup
            val native = (0 until legacy.childCount).mapNotNull { legacy.getChildAt(it) as? android.widget.TextView }.single()
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_downloading_indeterminate), native.text.toString())
            progress.set(activity, 42)
            val determinate = row.invoke(activity) as android.view.ViewGroup
            val determinateText = (0 until determinate.childCount).mapNotNull {
                determinate.getChildAt(it) as? android.widget.TextView
            }.single()
            assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_downloading, 42), determinateText.text.toString())
        } finally { controller.destroy() }
    }

    @Test fun repeatedDownloadDoesNotStartAnotherWorker() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val activity = controller.get()
            markAvailable(activity)
            var starts = 0
            activity.updateDownloadWorker = { starts++ }
            val method = DiPlayActivity::class.java.getDeclaredMethod("downloadUpdate").apply { isAccessible = true }
            method.invoke(activity)
            method.invoke(activity)
            assertEquals(1, starts)
        } finally { controller.destroy() }
    }

    @Test fun launchFailureRestoresFailedStage() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            val activity = controller.get()
            markAvailable(activity)
            activity.updateDownloadWorker = { throw IllegalStateException("synthetic startup failure") }
            DiPlayActivity::class.java.getDeclaredMethod("downloadUpdate").apply { isAccessible = true }.invoke(activity)
            val stage = DiPlayActivity::class.java.getDeclaredField("updateStage").apply { isAccessible = true }.get(activity)
            assertEquals("FAILED", (stage as Enum<*>).name)
        } finally { controller.destroy() }
    }

    // The legacy native check control has a separate private implementation from phone A2UI.
    @Test fun detachedLegacyNativeButtonsCannotStartOrCancelNewActivityDownload() {
        useHeadUnitMode()
        val first = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        val second = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create()
        try {
            first.start().resume()
            val oldActivity = first.get()
            markAvailable(oldActivity)
            val row = DiPlayActivity::class.java.getDeclaredMethod("updateRow").apply { isAccessible = true }
                .invoke(oldActivity) as android.view.View
            val oldDownload = requireNotNull(row.findViewWithTag<android.view.View>("update_download_action"))
            val oldCheck = requireNotNull(row.findViewWithTag<android.view.View>("update_check_action"))
            oldActivity.setContentView(row)
            first.visible()
            assertTrue(oldDownload.isAttachedToWindow)
            assertTrue(oldCheck.isAttachedToWindow)
            first.pause()
            assertTrue(oldDownload.isAttachedToWindow)
            val current = begin(second.get())
            oldDownload.performClick()
            oldCheck.performClick()
            assertTrue("paused host must not change the current attempt", UpdateDownloadAttempt.isCurrent(current))
            first.stop().destroy()
            oldDownload.performClick()
            oldCheck.performClick()
            assertTrue("destroyed host must not change the current attempt", UpdateDownloadAttempt.isCurrent(current))
        } finally {
            if (!first.get().isDestroyed) first.stop().destroy()
            second.destroy()
        }
    }

    @Test fun channelRoundTripDuringCopyRetiresTheOriginalSelection() {
        val root = Files.createTempDirectory("synthetic-update-channel").toFile()
        val input = File(root, "release.apk").apply { writeText("synthetic") }
        val output = File(root, "exports").apply { mkdir() }
        val oldExport = File(output, "existing.apk").apply { writeText("keep") }
        val snapshot = UpdateAvailability.channelSnapshot(app)
        val token = UpdateDownloadAttempt.begin()
        try {
            val result = UpdateApkExport.copyToDirectory(output, input,
                { UpdateDownloadAttempt.isCurrent(token) && UpdateAvailability.channelSnapshot(app) == snapshot },
                afterCopy = {
                    UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
                    UpdateAvailability.setChannel(app, UpdateChannel.BETA)
                })
            assertNull(result)
            assertEquals("keep", oldExport.readText())
            assertNotEquals(snapshot, UpdateAvailability.channelSnapshot(app))
        } finally {
            UpdateDownloadAttempt.invalidate(token)
            root.deleteRecursively()
        }
    }
}
