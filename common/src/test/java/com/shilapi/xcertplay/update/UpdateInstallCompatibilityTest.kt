package com.shilapi.xcertplay.update

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Looper
import androidx.core.content.FileProvider
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.FileProviderPathTestShadow
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28, 33], shadows = [FileProviderPathTestShadow::class])
class UpdateInstallCompatibilityTest {
    private var originalFlags = 0
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()
    private val apkType = "application/vnd.android.package-archive"
    private val publicCopy = Uri.parse("content://media/external/downloads/42")
    private val release = UpdateRelease("v999999.0.0-beta.1", "DiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0-beta.1/DiPlay.apk",
        "https://github.com/uJZk/TiPlay/releases/download/v999999.0.0-beta.1/SHA256SUMS.txt")

    @After fun clearAvailability() {
        val app = RuntimeEnvironment.getApplication()
        try {
            controllers.asReversed().forEach { it.pause().stop().destroy() }
            UpdateAvailability.clearAllForTest(app)
        } finally { app.applicationInfo.flags = originalFlags }
    }

    // Robolectric gives each test a new cache dir; FileProvider keeps the first one in a static cache.
    @Before fun resetFileProviderCache() {
        val app = RuntimeEnvironment.getApplication()
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        com.shilapi.xcertplay.useHeadUnitMode()
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (cache.get(null) as MutableMap<*, *>).clear()
    }

    private fun newActivity(): DiPlayActivity {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        controller.get().scheduleOpenUpdateCheck = {}
        controllers.add(controller)
        return controller.create().start().resume().get()
    }

    private fun markReady(activity: DiPlayActivity) {
        val field = DiPlayActivity::class.java.getDeclaredField("updateStage").apply { isAccessible = true }
        field.set(activity, field.type.enumConstants.first { (it as Enum<*>).name == "READY" })
        setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(activity))
    }

    private fun install(publicUriReadable: Boolean, installers: Int, publicBytes: ByteArray = byteArrayOf(1)): Intent {
        val activity = newActivity()
        activity.updateInstallWorker = { it.run() }
        val apk = File(activity.cacheDir, "update/test/DiPlay.apk").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        if (publicUriReadable) shadowOf(activity.contentResolver).registerInputStream(publicCopy, ByteArrayInputStream(publicBytes))
        UpdateAvailability.setChannel(activity, UpdateChannel.BETA)
        UpdateAvailability.save(activity, release)
        val fields = mapOf("updateFile" to apk, "updateSavedUri" to publicCopy, "updateRelease" to release)
        fields.forEach { (name, value) ->
            DiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }
        markReady(activity)
        val query = Intent(Intent.ACTION_VIEW).setDataAndType(if (publicUriReadable) publicCopy else Uri.parse("content://x"), apkType)
        repeat(installers) {
            shadowOf(activity.packageManager).addResolveInfoForIntent(query, ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = "installer$it"; name = "Install" }
            })
        }
        DiPlayActivity::class.java.getDeclaredMethod("installUpdate").apply { isAccessible = true }.invoke(activity)
        return shadowOf(activity).nextStartedActivity
    }

    @Test fun severalInstallersAskTheDriver() {
        val started = install(publicUriReadable = true, installers = 2)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        val view = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(publicCopy, view.data)
        assertEquals(apkType, view.type)
    }

    @Test fun oneInstallerOpensDirectlyWithoutPermissionPrecheck() {
        val started = install(publicUriReadable = true, installers = 1)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(publicCopy, started.data)
        val report = UpdateAvailability.report(RuntimeEnvironment.getApplication(), System.currentTimeMillis())
        assertEquals(true, report.contains("lastInstall=direct uri=public installers=1"))
    }

    @Test fun changingChannelBeforeInstallRejectsTheRetiredRelease() {
        val activity = newActivity()
        val apk = File(activity.cacheDir, "update/test/DiPlay.apk").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        UpdateAvailability.setChannel(activity, UpdateChannel.BETA)
        UpdateAvailability.save(activity, release)
        setField(activity, "updateRelease", release)
        setField(activity, "updateFile", apk)
        markReady(activity)
        activity.updateInstallWorker = { throw AssertionError("Retired selection must not start installer work") }

        UpdateAvailability.setChannel(activity, UpdateChannel.STABLE)
        invokeInstall(activity)

        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(getField(activity, "updateFile"))
        assertNull(getField(activity, "updateRelease"))
    }

    @Test fun changingChannelDuringPublicCopyCheckPreventsInstallerLaunch() {
        val activity = newActivity()
        val apk = File(activity.cacheDir, "update/test/DiPlay.apk").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        UpdateAvailability.setChannel(activity, UpdateChannel.BETA)
        UpdateAvailability.save(activity, release)
        setField(activity, "updateRelease", release)
        setField(activity, "updateFile", apk)
        setField(activity, "updateSavedUri", publicCopy)
        markReady(activity)
        shadowOf(activity.contentResolver).registerInputStream(publicCopy, ByteArrayInputStream(byteArrayOf(1)))
        var pending: Runnable? = null
        activity.updateInstallWorker = { pending = it }

        invokeInstall(activity)
        assertNotNull("The current release entered the installer worker", pending)
        UpdateAvailability.setChannel(activity, UpdateChannel.STABLE)
        pending!!.run()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(getField(activity, "updateFile"))
        assertNull(getField(activity, "updateRelease"))
    }

    private fun invokeInstall(activity: DiPlayActivity) =
        DiPlayActivity::class.java.getDeclaredMethod("installUpdate").apply { isAccessible = true }.invoke(activity)

    private fun setField(activity: DiPlayActivity, name: String, value: Any?) =
        DiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)

    private fun getField(activity: DiPlayActivity, name: String): Any? =
        DiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    @Test fun failedPrivateProviderLaunchKeepsPublicPathAndShowsFailure() {
        val activity = newActivity()
        val outside = File(activity.cacheDir, "update-other/DiPlay.apk").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        UpdateAvailability.setChannel(activity, UpdateChannel.BETA)
        UpdateAvailability.save(activity, release)
        setField(activity, "updateRelease", release)
        setField(activity, "updateFile", outside)
        setField(activity, "updateSavedPath", "Downloads/TiPlay/synthetic.apk")
        setField(activity, "updateSavedUri", null)
        markReady(activity)
        activity.updateInstallWorker = { it.run() }
        invokeInstall(activity)
        assertEquals(activity.getString(com.shilapi.xcertplay.host.R.string.update_failed), getField(activity, "updateMessage"))
        assertEquals("Downloads/TiPlay/synthetic.apk", getField(activity, "updateSavedPath"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun providerRejectsSiblingDirectoriesWithTheSameUpdatePrefix() {
        val context = RuntimeEnvironment.getApplication()
        val outside = File(context.cacheDir, "update-other/DiPlay.apk")
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, "${context.packageName}.update-apks", outside)
        }
    }

    @Test fun swappedPublicCopyFallsBackToTheProviderUri() {
        val started = install(publicUriReadable = true, installers = 0, publicBytes = byteArrayOf(2))
        assertEquals(true, started.data!!.authority!!.endsWith(".update-apks"))
    }

    // Robolectric before API 29 opens unknown content URIs without error, so it cannot model a deleted row.
    @Config(sdk = [33])
    @Test fun deletedPublicCopyFallsBackToTheProviderUri() {
        val started = install(publicUriReadable = false, installers = 0)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("content", started.data!!.scheme)
        assertEquals(true, started.data!!.authority!!.endsWith(".update-apks"))
    }
}
