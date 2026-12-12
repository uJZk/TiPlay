package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Button
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateRelease
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateLiveAvailabilityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var originalFlags = 0
    private var hadRunMode = false
    private var originalRunMode: String? = null
    private val release = UpdateRelease("v999999.0.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")

    @Before fun clearBefore() {
        originalFlags = app.applicationInfo.flags
        val preferences = app.getSharedPreferences("xcertplay_airplay", 0)
        hadRunMode = preferences.contains("run_mode")
        originalRunMode = preferences.getString("run_mode", null)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
    }
    @After fun clearAfter() {
        try {
            controller?.destroy()
            UpdateAvailability.clearAllForTest(app)
        } finally {
            val editor = app.getSharedPreferences("xcertplay_airplay", 0).edit()
            if (hadRunMode) editor.putString("run_mode", originalRunMode) else editor.remove("run_mode")
            editor.commit()
            app.applicationInfo.flags = originalFlags
        }
    }

    private fun start(): DiPlayActivity {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        controller!!.get().scheduleOpenUpdateCheck = {}
        controller!!.create().start().visible()
        return controller!!.get()
    }

    private fun complete(release: UpdateRelease?) {
        val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, release, failed = false))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun texts(view: View): Sequence<String> = sequence {
        if (view is TextView) yield(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(texts(view.getChildAt(i)))
    }
    private fun shows(activity: DiPlayActivity, text: String) = texts(activity.window.decorView).any { it == text }
    private fun awaitDownloadAction() {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runCatching { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
                .getOrDefault(false)
        }
        compose.onNodeWithTag("update_download_action").assertExists().assertIsEnabled()
            .assertTextEquals(app.getString(R.string.update_download))
    }
    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    @Test fun openPageReflectsAcceptedAvailableAndNoUpdateResults() {
        val activity = start()
        // The visible interactive page is RESUMED; STARTED alone does not establish its Compose surface.
        controller!!.resume()
        assertEquals(CarPlayRunMode.PHONE_BROWSER, AirPlayPersistence.loadRunMode(app))
        fun awaitCheckAction() {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                runCatching { compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().size == 1 }
                    .getOrDefault(false) // A row replacement can temporarily remove every Compose root.
            }
            compose.onNodeWithTag("update_check_action").assertExists()
        }
        awaitCheckAction()
        compose.onNodeWithTag("update_download_action").assertDoesNotExist()
        complete(release)
        awaitDownloadAction()
        val availableVersion = activity.getString(R.string.settings_update_available_version, release.tagName)
        val noticeTag = "connection_hint:update"
        // Check the actual page notice, not an unrelated copy of the same text.
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = compose.onAllNodes(hasTestTag(noticeTag), useUnmergedTree = true).fetchSemanticsNodes()
            nodes.singleOrNull()?.let { node ->
                node.config.contains(SemanticsProperties.Text) &&
                    node.config[SemanticsProperties.Text].joinToString("") { it.text } == availableVersion
            } == true
        }
        val notice = compose.onNodeWithTag(noticeTag, useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(availableVersion, notice.config[SemanticsProperties.Text].joinToString("") { it.text })
        complete(null)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag(noticeTag), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag(noticeTag, useUnmergedTree = true).assertDoesNotExist()
        awaitCheckAction()
        compose.onNodeWithTag("update_download_action").assertDoesNotExist()
        controller!!.pause()
    }

    @Test fun retainedUpstreamNativeRowStillUsesNativeCheckActions() {
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.HEAD_UNIT)
        val activity = start()
        assertEquals(CarPlayRunMode.HEAD_UNIT, AirPlayPersistence.loadRunMode(app))
        val stageClass = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
        fun setStage(name: String) {
            val stage = requireNotNull(stageClass.enumConstants).single { (it as Enum<*>).name == name }
            ReflectionHelpers.setField(activity, "updateStage", stage)
        }
        fun row() = ReflectionHelpers.callInstanceMethod<View>(activity, "updateRow")
        fun assertNativeCheck(row: View) {
            val button = requireNotNull(row.findViewWithTag<Button>("update_check_action"))
            assertEquals(activity.getString(R.string.update_check), button.text.toString())
            assertNull(ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(activity, "updateCheckControl"))
        }
        setStage("IDLE")
        assertNativeCheck(row())
        ReflectionHelpers.setField(activity, "updateRelease", release)
        setStage("AVAILABLE")
        val available = row()
        assertNativeCheck(available)
        assertTrue(texts(available).any { it == activity.getString(R.string.update_download) })
        setStage("IDLE")
        assertNativeCheck(row())
    }

    @Test fun backgroundResultKeepsAboutPageAndRetainsUpdateActionFocus() {
        val activity = start()
        controller!!.resume()
        val decor = activity.window.decorView
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError(UpdateChannelTimeoutDiagnostics.describe(activity, compose), failure)
        }
        val channel = ReflectionHelpers.getField<A2uiUpdateChannelView>(activity, "updateChannelControl")
        val channelNodeId = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            views(decor).any { it.tag == "update_check_action" && it.isAttachedToWindow }
        }
        compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        complete(release)
        assertSame(channel, ReflectionHelpers.getField<A2uiUpdateChannelView>(activity, "updateChannelControl"))
        assertEquals(channelNodeId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val control = ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(activity, "updateCheckControl")
            control?.hasFocus() == true
        }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        controller!!.pause()
    }

    @Test fun stoppedPageIgnoresQueuedNotificationAndReadsCacheOnRestart() {
        val activity = start()
        assertEquals("IDLE", (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name)
        assertNull(ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease"))
        val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, release, failed = false))
        controller!!.stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("stopped page must ignore the queued notification", "IDLE",
            (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name)
        assertNull(ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease"))
        controller!!.start()
        assertEquals("AVAILABLE", (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name)
        assertEquals(release, ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease"))
        // The Compose surface belongs to the resumed page and is disposed while stopped.
        controller!!.resume()
        awaitDownloadAction()
        controller!!.pause()
    }

    @Test fun backgroundResultDoesNotReplaceManualCheckingOrDownloading() {
        val activity = start()
        val stageClass = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
        for (stageName in listOf("CHECKING", "DOWNLOADING", "VERIFYING", "READY")) {
            val stage = stageClass.enumConstants.single { (it as Enum<*>).name == stageName }
            ReflectionHelpers.setField(activity, "updateStage", stage)
            complete(release)
            assertTrue((ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name == stageName)
        }
    }

    @Test fun mainPageHintTracksResultsAndStopsAfterDisposal() {
        // Config.NONE has no manifest version. The page deliberately hides update
        // hints if the installed version is unknown, so model an installed APK.
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        val originalVersion = packageInfo.versionName
        packageInfo.versionName = "0.2.20"
        shadowOf(app.packageManager).installPackage(packageInfo)
        val activity = start()
        assertEquals("0.2.20", activity.packageManager.getPackageInfo(activity.packageName, 0).versionName)
        val page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
        val label = activity.getString(R.string.settings_update_available_version, release.tagName)
        try {
            controller!!.resume()
            compose.runOnUiThread { activity.setContentView(page.view) }
            compose.onNodeWithTag("connection_hint:update").assertDoesNotExist()
            complete(release)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val nodes = runCatching { compose.onAllNodes(hasTestTag("connection_hint:update"),
                    useUnmergedTree = true).fetchSemanticsNodes() }.getOrDefault(emptyList())
                nodes.singleOrNull()?.let { node ->
                    node.config.contains(SemanticsProperties.Text) &&
                        node.config[SemanticsProperties.Text].joinToString("") { it.text } == label
                } == true
            }
            val hints = ReflectionHelpers.getField<A2uiPageHintsView>(page, "hints")
            val beforeDispose = hints.messages.toList()
            page.dispose()
            assertEquals(View.GONE, hints.view.visibility)
            complete(null)
            assertEquals("Disposed page must ignore later update notifications", beforeDispose, hints.messages)
            assertEquals(View.GONE, hints.view.visibility)
            compose.onNodeWithTag("connection_hint:update").assertDoesNotExist()
        } finally {
            page.dispose()
            packageInfo.versionName = originalVersion
            shadowOf(app.packageManager).installPackage(packageInfo)
        }
    }

    @Test fun supersededAndOldChannelResultsCannotPublish() {
        val activity = start()
        val old = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        val currentChannel = UpdateAvailability.channel(app)
        val other = if (currentChannel == UpdateChannel.STABLE) UpdateChannel.BETA else UpdateChannel.STABLE
        UpdateAvailability.setChannel(app, other)
        assertFalse(UpdateAvailability.finishCheck(app, old, 1_000L, release, failed = false))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shows(activity, activity.getString(R.string.update_download)))
    }
}
