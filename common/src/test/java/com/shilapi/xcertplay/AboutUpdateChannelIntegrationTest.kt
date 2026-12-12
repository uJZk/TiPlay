package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateRelease
import org.junit.After
import org.junit.Assert.*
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
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Integration tests intentionally do not execute the update worker or access the network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class AboutUpdateChannelIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var originalFlags = 0
    private val scheduledChecks = mutableListOf<Runnable>()
    private val release = UpdateRelease("v999999.0.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try {
            controller?.let {
                // Some cases stop at create(), while others resume the real Activity.
                DiagnosticLogActions.hostPaused(it.get())
                it.destroy()
            }
            UpdateAvailability.clearAllForTest(app)
        } finally {
            app.applicationInfo.flags = originalFlags
        }
    }

    private fun establishWindowFocus() {
        val current = requireNotNull(controller)
        compose.runOnIdle { current.windowFocusChanged(true) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            current.get().window.decorView.hasWindowFocus()
        }
    }

    private fun start(): DiPlayActivity {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create().start().resume().visible()
        val activity = requireNotNull(controller).get()
        // Requires the same small seam as updateInstallWorker, defaulting to the existing Thread.
        activity.updateCheckWorker = { scheduledChecks += it }
        establishWindowFocus()
        return activity
    }

    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(all(view.getChildAt(i)))
    }

    private fun channelButton(activity: DiPlayActivity): A2uiUpdateChannelView? =
        ReflectionHelpers.getField(activity, "updateChannelControl")

    private fun awaitButton(activity: DiPlayActivity): A2uiUpdateChannelView {
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                channelButton(activity) != null &&
                    compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError(UpdateChannelTimeoutDiagnostics.describe(activity, compose), failure)
        }
        return requireNotNull(channelButton(activity))
    }

    /** Preserve callbacks from this specific open choice, never an unmounted Compose modifier. */
    private class ChoiceCallbacks(val select: (UpdateChannel) -> Unit, val cancel: () -> Unit)
    private fun open(activity: DiPlayActivity): ChoiceCallbacks {
        val control = awaitButton(activity)
        compose.onNodeWithTag("update-channel-action").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            UpdateChannel.entries.all { channel ->
                compose.onAllNodes(hasTestTag("update-channel-${channel.name}")).fetchSemanticsNodes().size == 1
            }
        }
        val select = ReflectionHelpers.getField<((UpdateChannel) -> Unit)?>(control, "activeSelection")
        val cancel = ReflectionHelpers.getField<(() -> Unit)?>(control, "activeCancel")
        return ChoiceCallbacks(requireNotNull(select), requireNotNull(cancel))
    }
    private fun choose(channel: UpdateChannel) {
        compose.onNodeWithTag("update-channel-${channel.name}").performClick()
    }
    private fun cancelChoice() {
        compose.onNodeWithTag("update-channel-cancel").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("update-channel-cancel")).fetchSemanticsNodes().isEmpty()
        }
        // Robolectric needs the real host-window focus event after the dialog
        // closes; do not change the production action's focus predicate.
        if (!requireNotNull(controller).get().window.decorView.hasWindowFocus()) establishWindowFocus()
    }
    private fun assertChoiceClosed() {
        for (channel in UpdateChannel.entries) compose.onNodeWithTag("update-channel-${channel.name}").assertDoesNotExist()
    }
    private fun assertChoiceSelected(channel: UpdateChannel) {
        for (option in UpdateChannel.entries) {
            val node = compose.onNodeWithTag("update-channel-${option.name}").fetchSemanticsNode()
            assertEquals(Role.RadioButton, node.config[SemanticsProperties.Role])
            assertEquals(option == channel, node.config[SemanticsProperties.Selected])
        }
    }
    private fun channelShows(activity: DiPlayActivity, resource: Int): Boolean {
        val label = activity.getString(R.string.settings_update_channel) + " · " + activity.getString(resource)
        return compose.onAllNodes(hasTestTag("update-channel-action") and hasText(label)).fetchSemanticsNodes().size == 1
    }
    private fun focusChannel() {
        compose.onNodeWithTag("update-channel-action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
    }

    private fun stage(activity: DiPlayActivity, name: String) {
        val type = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
        ReflectionHelpers.setField(activity, "updateStage", type.enumConstants.single { (it as Enum<*>).name == name })
    }

    private fun stageName(activity: DiPlayActivity): String =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name

    private fun render(activity: DiPlayActivity) = ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
    private fun generation(activity: DiPlayActivity) = ReflectionHelpers.getField<Int>(activity, "updateGeneration")
    private fun syntheticResult(result: UpdateRelease?) {
        val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, result, failed = false))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun unsupportedBuildDoesNotExposeChannelOrStartChecks() {
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        val activity = start()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(channelButton(activity))
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(activity.getString(R.string.settings_update_development_build))).fetchSemanticsNodes().size == 1
        }
        assertTrue(compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().isEmpty())
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun selectingSameChannelDoesNotSaveClearOrCheck() {
        val activity = start()
        awaitButton(activity)
        ReflectionHelpers.setField(activity, "updateRelease", release)
        val file = File("synthetic-apk-placeholder")
        ReflectionHelpers.setField(activity, "updateFile", file)
        ReflectionHelpers.setField(activity, "updateMessage", "sentinel")
        val before = generation(activity)
        open(activity)
        choose(UpdateChannel.STABLE)
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
        assertSame(release, ReflectionHelpers.getField<Any>(activity, "updateRelease"))
        assertSame(file, ReflectionHelpers.getField<Any>(activity, "updateFile"))
        assertEquals("sentinel", ReflectionHelpers.getField<String>(activity, "updateMessage"))
        assertEquals(before, generation(activity))
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun differentChannelPersistsAndClearsBeforeStartingCheckAndRejectsOldResult() {
        val activity = start()
        awaitButton(activity)
        val oldTicket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        ReflectionHelpers.setField(activity, "updateRelease", release)
        ReflectionHelpers.setField(activity, "updateFile", File("synthetic-apk-placeholder"))
        ReflectionHelpers.setField(activity, "updateMessage", "sentinel")
        val before = generation(activity)
        activity.updateCheckWorker = { worker ->
            assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
            assertNull(ReflectionHelpers.getField<Any?>(activity, "updateRelease"))
            assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
            assertNull(ReflectionHelpers.getField<Any?>(activity, "updateMessage"))
            assertEquals("CHECKING", stageName(activity))
            assertEquals(before + 1, generation(activity))
            scheduledChecks += worker
        }
        open(activity)
        choose(UpdateChannel.BETA)
        assertEquals(1, scheduledChecks.size)
        assertFalse(UpdateAvailability.finishCheck(app, oldTicket, 2_000L, release, failed = false))
        assertNull(UpdateAvailability.available(app, "0.2.20"))
    }

    @Test fun downloadingAndVerifyingDisableButtonAndRejectAlreadyOpenDialog() {
        val activity = start()
        awaitButton(activity)
        for (blocked in listOf("DOWNLOADING", "VERIFYING")) {
            compose.runOnIdle { stage(activity, "IDLE"); render(activity) }
            awaitButton(activity)
            val old = open(activity)
            // Change authoritative state before the posted render can disable the control.
            compose.runOnIdle {
                stage(activity, blocked)
                old.select(UpdateChannel.BETA)
                assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
                render(activity)
            }
            awaitButton(activity)
            assertChoiceClosed()
            compose.onNodeWithTag("update-channel-action").assertIsNotEnabled()
            val saved = UpdateAvailability.channel(app)
            val beforeGeneration = generation(activity)
            val beforeChecks = scheduledChecks.size
            // A disabled real control and a delayed item callback must both be inert.
            compose.onNodeWithTag("update-channel-action").performClick()
            assertChoiceClosed()
            compose.runOnIdle { old.select(UpdateChannel.BETA) }
            assertEquals(saved, UpdateAvailability.channel(app))
            assertEquals(beforeGeneration, generation(activity))
            assertEquals(beforeChecks, scheduledChecks.size)
        }
    }

    @Test fun checkingAndReadyRemainSelectable() {
        val activity = start()
        awaitButton(activity)
        for (name in listOf("CHECKING", "READY")) {
            compose.runOnIdle { stage(activity, name); render(activity) }
            awaitButton(activity)
            compose.onNodeWithTag("update-channel-action").assertIsEnabled()
            open(activity)
            assertChoiceSelected(UpdateChannel.STABLE)
            cancelChoice()
            assertChoiceClosed()
        }
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun backgroundRefreshKeepsSurfaceFocusScrollAndOpenDialog() {
        val activity = start()
        val button = awaitButton(activity)
        val buttonId = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id
        val scroll = all(activity.window.decorView).filterIsInstance<ScrollView>().first()
        compose.runOnIdle {
            val decor = activity.window.decorView
            decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, 320, 300)
        }
        focusChannel()
        compose.runOnIdle { scroll.scrollTo(0, 60) }
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        val scrollBefore = scroll.scrollY
        assertTrue("test must exercise nonzero scroll", scrollBefore > 0)
        compose.runOnIdle { syntheticResult(release) }
        assertSame(button, awaitButton(activity))
        assertEquals(buttonId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        assertEquals(scrollBefore, scroll.scrollY)
        val dialog = open(activity)
        compose.runOnIdle { syntheticResult(null) }
        assertSame(button, awaitButton(activity))
        assertSame(dialog.select, ReflectionHelpers.getField<((UpdateChannel) -> Unit)?>(button, "activeSelection"))
        assertChoiceSelected(UpdateChannel.STABLE)
        assertEquals(scrollBefore, scroll.scrollY)
        cancelChoice()
        assertChoiceClosed()
    }

    @Test fun externalChannelChangeUpdatesExistingControlAndBackgroundResultKeepsItsFocus() {
        val activity = start()
        val button = awaitButton(activity)
        val buttonId = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id
        focusChannel()
        // The listener posts its notification; the preference is already authoritative.
        compose.runOnIdle { UpdateAvailability.setChannel(app, UpdateChannel.BETA) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            channelShows(activity, R.string.settings_update_channel_beta)
        }
        assertSame(button, channelButton(activity))
        assertEquals(buttonId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        assertTrue(scheduledChecks.isEmpty())
        compose.runOnIdle { syntheticResult(release) }
        assertSame(button, awaitButton(activity))
        assertEquals(buttonId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        assertTrue(channelShows(activity, R.string.settings_update_channel_beta))
    }

    @Test fun externalChannelChangeBeforeNotificationInvalidatesOpenDialog() {
        val activity = start()
        val button = awaitButton(activity)
        val old = open(activity)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            // Invoke the captured item before servicing the posted preference listener.
            assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
            old.select(UpdateChannel.STABLE)
            assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
            assertTrue(scheduledChecks.isEmpty())
        }
        assertChoiceClosed()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            channelShows(activity, R.string.settings_update_channel_beta)
        }
        assertSame(button, channelButton(activity))
        open(activity)
        assertChoiceSelected(UpdateChannel.BETA)
        choose(UpdateChannel.STABLE)
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
        assertEquals(1, scheduledChecks.size)
    }

    @Test fun externalChangeAwayAndBackStillInvalidatesOldDialogBeforeNotification() {
        val activity = start()
        val button = awaitButton(activity)
        val old = open(activity)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            // Equal final enum value does not restore the original choice epoch.
            assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
            old.select(UpdateChannel.BETA)
            assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
            assertTrue(scheduledChecks.isEmpty())
        }
        assertChoiceClosed()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            channelShows(activity, R.string.settings_update_channel_stable)
        }
        assertSame(button, channelButton(activity))
        open(activity)
        assertChoiceSelected(UpdateChannel.STABLE)
        choose(UpdateChannel.BETA)
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertEquals(1, scheduledChecks.size)
    }

    private fun readyWithSyntheticExport(activity: DiPlayActivity): File {
        val export = File.createTempFile("synthetic-export-", ".apk", activity.cacheDir)
        export.writeBytes(byteArrayOf(1, 2, 3))
        compose.runOnIdle {
            UpdateAvailability.save(app, release)
            ReflectionHelpers.setField(activity, "updateRelease", release)
            ReflectionHelpers.setField(activity, "updateFile", export)
            ReflectionHelpers.setField(activity, "updateSavedPath", export.absolutePath)
            ReflectionHelpers.setField(activity, "updateSavedUri", Uri.parse("content://example.test/export/1"))
            ReflectionHelpers.setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(app))
            stage(activity, "READY")
            render(activity)
        }
        awaitButton(activity)
        awaitInstallLabel(activity.getString(R.string.update_install, release.tagName))
        return export
    }

    private fun awaitReadySelectionRetired(activity: DiPlayActivity, exported: File) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            stageName(activity) == "IDLE" &&
                compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes().isEmpty()
        }
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateRelease"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedPath"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedUri"))
        assertTrue(all(activity.window.decorView).filterIsInstance<android.widget.TextView>().none {
            it.text.toString() == activity.getString(R.string.update_saved_to, exported.absolutePath)
        })
    }

    @Test fun externalChannelChangeRetiresReadySelectionWithoutDeletingExport() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        val savedPath = hasTestTag("about-update-saved-path") and
            hasText(activity.getString(R.string.update_saved_to, exported.absolutePath))
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(savedPath, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        val beforeGeneration = generation(activity)
        compose.runOnIdle { UpdateAvailability.setChannel(app, UpdateChannel.BETA) }
        awaitReadySelectionRetired(activity, exported)
        assertTrue("retired channel must remove the local saved-path surface",
            compose.onAllNodes(savedPath, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertTrue("the user-visible export must be left intact", exported.exists())
        assertEquals(beforeGeneration, generation(activity))
        assertTrue(scheduledChecks.isEmpty())
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
    }

    @Test fun externalChannelRoundTripRetiresReadySelectionEvenWhenChannelValueMatches() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
        }
        awaitReadySelectionRetired(activity, exported)
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
        assertTrue("the user-visible export must be left intact", exported.exists())
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun stoppedPageRetiresReadySelectionWhenItReadsChangedChannelOnRestart() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle {
            requireNotNull(controller).pause().stop()
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            requireNotNull(controller).restart().start().resume().visible()
        }
        establishWindowFocus()
        awaitReadySelectionRetired(activity, exported)
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertTrue(exported.exists())
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun leavingAboutAndReturningAfterExternalChannelRoundTripRetiresReadySelection() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "connection")
            render(activity)
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            // Re-enter before the posted preference notifications run.
            ReflectionHelpers.setField(activity, "page", "about")
            render(activity)
        }
        awaitReadySelectionRetired(activity, exported)
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
        assertTrue(exported.exists())
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun renderBeforeExternalChangeNotificationStillRetiresReadySelection() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            // The new render has a new channel control before the old listener runs.
            render(activity)
        }
        awaitReadySelectionRetired(activity, exported)
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertTrue(exported.exists())
    }

    @Test fun newerSameChannelCacheRetiresReadySelectionAndShowsNewRelease() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        val current = UpdateRelease("v999999.1.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")
        compose.runOnIdle { syntheticResult(current) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            stageName(activity) == "AVAILABLE" && ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease") == current
        }
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedPath"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedUri"))
        assertTrue(exported.exists())
    }

    @Test fun emptySameChannelCacheRetiresReadySelectionWithoutDeletingExport() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle { syntheticResult(null) }
        awaitReadySelectionRetired(activity, exported)
        assertTrue(exported.exists())
    }

    @Test fun sameChannelMatchingReleaseKeepsReadyAfterSuccessfulCheck() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle { syntheticResult(release) }
        assertEquals("READY", stageName(activity))
        assertEquals(release, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        assertEquals(exported, ReflectionHelpers.getField<File>(activity, "updateFile"))
        assertTrue(exported.exists())
        awaitInstallLabel(activity.getString(R.string.update_install, release.tagName))
    }

    @Test fun sameChannelFailedCheckKeepsReadyAndExistingVerifiedFile() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        compose.runOnIdle {
            val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
            assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, null, failed = true))
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("READY", stageName(activity))
        assertEquals(release, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        assertEquals(exported, ReflectionHelpers.getField<File>(activity, "updateFile"))
        assertTrue(exported.exists())
        awaitInstallLabel(activity.getString(R.string.update_install, release.tagName))
    }

    private fun awaitInstallLabel(label: String) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("update_install_action") and hasText(label)).fetchSemanticsNodes().size == 1
        }
    }

    private fun clickInstall() {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes()
            nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
        compose.onNodeWithTag("update_install_action").performClick()
    }

    private fun awaitWorkers(workers: List<Runnable>, count: Int) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            workers.size == count
        }
    }

    @Test fun duplicateTapCannotLaunchAgainWithoutExplicitRetry() {
        val activity = start()
        awaitButton(activity)
        readyWithSyntheticExport(activity)
        val workers = mutableListOf<Runnable>()
        val launches = mutableListOf<Uri?>()
        activity.updateInstallWorker = { workers += it }
        activity.updateInstallStart = { _, uri ->
            launches += uri
            // Model a queued duplicate delivered before Android pauses this Activity.
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            true
        }
        clickInstall()
        awaitWorkers(workers, 1)
        compose.onNodeWithTag("update_install_action").assertIsNotEnabled()
        compose.runOnIdle {
            // A duplicate that was already queued when the button disabled is
            // also rejected by the host, before and after the first launch.
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            assertEquals(1, workers.size)
            workers.single().run()
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            assertEquals(1, workers.size)
        }
        assertEquals(1, launches.size)
        awaitInstallLabel(activity.getString(R.string.settings_update_install_retry))
        clickInstall()
        awaitWorkers(workers, 2)
        compose.runOnIdle { workers[1].run() }
        assertEquals(2, launches.size)
    }

    @Test fun oldPreparationCannotLaunchOrClearReplacementAfterPause() {
        val activity = start()
        awaitButton(activity)
        readyWithSyntheticExport(activity)
        val workers = mutableListOf<Runnable>()
        val launches = mutableListOf<Uri?>()
        activity.updateInstallWorker = { workers += it }
        activity.updateInstallStart = { _, uri -> launches += uri; true }
        clickInstall()
        awaitWorkers(workers, 1)
        compose.runOnIdle { requireNotNull(controller).pause().resume() }
        establishWindowFocus()
        clickInstall()
        awaitWorkers(workers, 2)
        compose.runOnIdle {
            workers[0].run()
            assertTrue("old callback must not launch", launches.isEmpty())
            workers[1].run()
        }
        assertEquals(1, launches.size)
    }

    @Test fun timeoutCannotInstallAfterChannelRoundTrip() {
        val activity = start()
        awaitButton(activity)
        readyWithSyntheticExport(activity)
        val workers = mutableListOf<Runnable>()
        val launches = mutableListOf<Uri?>()
        activity.updateInstallWorker = { workers += it }
        activity.updateInstallStart = { _, uri -> launches += uri; true }
        clickInstall()
        awaitWorkers(workers, 1)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            UpdateAvailability.save(app, release)
            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
            workers.single().run()
            assertTrue("neither timeout nor late worker may launch stale selection", launches.isEmpty())
        }
    }

    @Test fun leavingAboutWhilePreparingDoesNotLaunchOnAnotherPage() {
        val activity = start()
        awaitButton(activity)
        readyWithSyntheticExport(activity)
        val workers = mutableListOf<Runnable>()
        val launches = mutableListOf<Uri?>()
        activity.updateInstallWorker = { workers += it }
        activity.updateInstallStart = { _, uri -> launches += uri; true }
        clickInstall()
        awaitWorkers(workers, 1)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "connection")
            render(activity)
            workers.single().run()
            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
            assertTrue("navigation cancels preparation", launches.isEmpty())
        }
    }

    @Test fun seriousPublicReadErrorIsNotTreatedAsMissingCopy() {
        val activity = start()
        val file = readyWithSyntheticExport(activity)
        val uri = Uri.parse("content://example.test/export/1")
        val fatal = AssertionError("synthetic serious failure")
        shadowOf(activity.contentResolver).registerInputStream(uri, object : InputStream() {
            override fun read(): Int = throw fatal
        })
        val error = assertThrows(AssertionError::class.java) {
            com.shilapi.xcertplay.update.UpdateInstallIo.sameContent(app, uri, file)
        }
        assertSame(fatal, error)
    }

    @Test fun blockedPublicCopyFallsBackOnceAndLateCompletionDoesNotLaunch() {
        val activity = start()
        awaitButton(activity)
        val file = readyWithSyntheticExport(activity)
        val uri = Uri.parse("content://example.test/export/1")
        val entered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val workerFinished = CountDownLatch(1)
        val launches = mutableListOf<Pair<File, Uri?>>()
        val stream = object : InputStream() {
            private val bytes = byteArrayOf(1, 2, 3)
            private var index = 0
            override fun read(): Int {
                entered.countDown()
                check(releaseRead.await(30, TimeUnit.SECONDS))
                return if (index < bytes.size) bytes[index++].toInt() and 0xff else -1
            }
            override fun close() { closed.countDown() }
        }
        shadowOf(activity.contentResolver).registerInputStream(uri, stream)
        activity.updateInstallWorker = { task ->
            com.shilapi.xcertplay.update.UpdateInstallIo.execute(Runnable {
                try { task.run() } finally { workerFinished.countDown() }
            })
        }
        activity.updateInstallStart = { apk, selected -> launches += apk to selected; true }
        try {
            clickInstall()
            // The real A2UI click completes asynchronously on the paused main
            // looper. Drive it until the provider has actually entered read().
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                entered.count == 0L
            }
            assertTrue("No installer should launch before the blocked read times out", launches.isEmpty())
            assertEquals("The provider worker must still be blocked", 1L, workerFinished.count)
            compose.runOnIdle {
                shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
                assertEquals(listOf(file to null), launches)
            }
            awaitInstallLabel(activity.getString(R.string.settings_update_install_retry))
            clickInstall()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                launches.size == 2
            }
            assertEquals("a saturated slot falls back immediately", listOf(file to null, file to null), launches)
            releaseRead.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertTrue("old worker must finish and post its callback", workerFinished.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            assertEquals("late public result must not launch again", listOf(file to null, file to null), launches)
        } finally {
            releaseRead.countDown()
            workerFinished.await(5, TimeUnit.SECONDS)
        }
    }

    @Test fun installWorkerCannotLaunchAfterChannelRoundTripEvenIfSameReleaseReturns() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        var pending: Runnable? = null
        activity.updateInstallWorker = { pending = it }
        compose.runOnIdle {
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            assertNotNull("the original verified selection must enter the install worker", pending)
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            UpdateAvailability.save(app, release)
            requireNotNull(pending).run()
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            stageName(activity) == "AVAILABLE"
        }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertEquals(release, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        assertTrue(exported.exists())
    }

    @Test fun installWorkerCannotLaunchWhenSameChannelCacheChanges() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        val current = UpdateRelease("v999999.1.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")
        var pending: Runnable? = null
        activity.updateInstallWorker = { pending = it }
        compose.runOnIdle {
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            assertNotNull(pending)
            // Model an already completed check while the worker is held.
            UpdateAvailability.save(app, current)
            requireNotNull(pending).run()
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            stageName(activity) == "AVAILABLE" && ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease") == current
        }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertTrue(exported.exists())
    }

    @Test fun installBeforeChannelNotificationRejectsStaleReadySnapshot() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        var installWorkers = 0
        activity.updateInstallWorker = { installWorkers++ }
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            UpdateAvailability.save(app, release)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "installUpdate")
            assertEquals(0, installWorkers)
            assertEquals("AVAILABLE", stageName(activity))
        }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertTrue(exported.exists())
    }

    @Test fun newChannelAlreadyCachedResultReplacesRetiredReadySelection() {
        val activity = start()
        awaitButton(activity)
        val exported = readyWithSyntheticExport(activity)
        val current = UpdateRelease("v999999.1.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.save(app, current)
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            stageName(activity) == "AVAILABLE" &&
                ReflectionHelpers.getField<UpdateRelease?>(activity, "updateRelease") == current
        }
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateFile"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedPath"))
        assertNull(ReflectionHelpers.getField<Any?>(activity, "updateSavedUri"))
        assertTrue(exported.exists())
        assertTrue(scheduledChecks.isEmpty())
    }

    @Test fun pausedActivityInvalidatesOldDialogAndResumeAllowsNewChoice() {
        val activity = start()
        awaitButton(activity)
        val old = open(activity)
        val originalGeneration = generation(activity)
        compose.runOnIdle {
            requireNotNull(controller).pause()
            old.select(UpdateChannel.BETA)
            assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
            assertEquals(originalGeneration, generation(activity))
            assertTrue(scheduledChecks.isEmpty())
        }
        assertChoiceClosed()
        compose.runOnIdle { requireNotNull(controller).resume() }
        establishWindowFocus()
        awaitButton(activity)
        compose.onNodeWithTag("update-channel-action").assertIsEnabled()
        compose.runOnIdle {
            old.select(UpdateChannel.BETA)
            assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
            assertEquals(originalGeneration, generation(activity))
            assertTrue(scheduledChecks.isEmpty())
        }
        open(activity)
        assertChoiceSelected(UpdateChannel.STABLE)
        compose.runOnIdle { old.cancel() }
        assertChoiceSelected(UpdateChannel.STABLE)
        choose(UpdateChannel.BETA)
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertEquals(originalGeneration + 1, generation(activity))
        assertEquals(1, scheduledChecks.size)
    }

    @Test fun pageRebuildDismissesOldDialogAndItsCallbackCannotChangeChannel() {
        val activity = start()
        awaitButton(activity)
        val old = open(activity)
        compose.runOnIdle { activity.onConfigurationChanged(Configuration(activity.resources.configuration)) }
        awaitButton(activity)
        assertChoiceClosed()
        compose.runOnIdle {
            old.select(UpdateChannel.BETA)
            assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
            assertTrue(scheduledChecks.isEmpty())
        }
        open(activity)
        assertChoiceSelected(UpdateChannel.STABLE)
        choose(UpdateChannel.BETA)
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertEquals(1, scheduledChecks.size)
    }

    @Test fun activityRecreationReadsPersistedChannelAndInvalidatesOldDialog() {
        UpdateAvailability.setChannel(app, UpdateChannel.BETA)
        val oldActivity = start()
        awaitButton(oldActivity)
        val oldDialog = open(oldActivity)
        compose.runOnIdle { requireNotNull(controller).recreate() }
        val currentActivity = requireNotNull(controller).get()
        currentActivity.updateCheckWorker = { scheduledChecks += it }
        awaitButton(currentActivity)
        assertTrue(channelShows(currentActivity, R.string.settings_update_channel_beta))
        assertChoiceClosed()
        compose.runOnIdle {
            oldDialog.select(UpdateChannel.STABLE)
            assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
            assertTrue(scheduledChecks.isEmpty())
        }
        open(currentActivity)
        assertChoiceSelected(UpdateChannel.BETA)
        choose(UpdateChannel.STABLE)
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
        assertEquals(1, scheduledChecks.size)
    }

}
