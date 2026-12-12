package com.shilapi.xcertplay

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateDownloadAttempt
import com.shilapi.xcertplay.update.UpdateRelease
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Synthetic local file and starter only: no network or system installer is opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en-w320dp-h240dp")
@LooperMode(LooperMode.Mode.PAUSED)
class AboutStableInstallActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var oldFlags = 0
    private lateinit var oldMode: CarPlayRunMode
    private val release = UpdateRelease("v999999.0.0", "fixture.apk",
        "https://example.com/fixture.apk", "https://example.com/SHA256SUMS.txt")

    @Before fun setup() {
        oldFlags = app.applicationInfo.flags
        oldMode = AirPlayPersistence.loadRunMode(app)
        app.applicationInfo.flags = oldFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
        UpdateAvailability.save(app, release)
    }

    @After fun cleanup() {
        try {
            compose.runOnUiThread {
                controller?.let { current ->
                    val activity = current.get()
                    if (!activity.isDestroyed) {
                        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) current.pause()
                        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) current.stop()
                        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) current.destroy()
                    }
                }
            }
        } finally {
            UpdateDownloadAttempt.invalidateAll()
            UpdateAvailability.clearAllForTest(app)
            AirPlayPersistence.saveRunMode(app, oldMode)
            app.applicationInfo.flags = oldFlags
        }
    }

    private fun start(factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null): DiPlayActivity {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        requireNotNull(controller).get().scheduleOpenUpdateCheck = {}
        if (factory != null) requireNotNull(controller).get().updateInstallProcessorFactory = factory
        requireNotNull(controller).setup().visible()
        focusHost()
        return requireNotNull(controller).get()
    }
    private fun focusHost() {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { requireNotNull(controller).get().window.decorView.hasWindowFocus() }
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun awaitTag(tag: String) = await { count(tag) == 1 }
    private fun containsText(node: androidx.compose.ui.semantics.SemanticsNode, expected: String): Boolean =
        (node.config.contains(SemanticsProperties.Text) &&
            node.config[SemanticsProperties.Text].any { it.text == expected }) ||
            node.children.any { containsText(it, expected) }
    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(all(view.getChildAt(index)))
    }
    private fun row(activity: DiPlayActivity): View = ReflectionHelpers.getField(activity, "updateRowHost")
    private fun scroll(activity: DiPlayActivity): ScrollView =
        all(activity.window.decorView).filterIsInstance<ScrollView>().single()
    private fun clickInstall() {
        await {
            count("update_install_action") == 1 &&
                !compose.onNodeWithTag("update_install_action").fetchSemanticsNode()
                    .config.contains(SemanticsProperties.Disabled)
        }
        compose.onNodeWithTag("update_install_action").performClick()
    }
    private fun assertInstallFailure(activity: DiPlayActivity) {
        awaitTag("update_install_action")
        awaitTag("update-install-feedback")
        val action = compose.onNodeWithTag("update_install_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("update-install-feedback").fetchSemanticsNode()
        assertTrue("Failure must follow its actual Install action", feedback.boundsInWindow.top >= action.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        val error = activity.getString(R.string.update_failed)
        await { containsText(compose.onNodeWithTag("update-install-feedback").fetchSemanticsNode(), error) }
        assertTrue("The error must not also appear as an unanchored native label",
            all(row(activity)).filterIsInstance<TextView>().none { it.text.toString() == error })
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-download-feedback").assertDoesNotExist()
    }
    private fun readyForInstall(activity: DiPlayActivity, selectedRelease: UpdateRelease = release): File {
        val file = File.createTempFile("synthetic-install-", ".apk", activity.cacheDir)
        file.writeBytes(byteArrayOf(1, 2, 3))
        compose.runOnUiThread {
            UpdateAvailability.save(app, selectedRelease)
            ReflectionHelpers.setField(activity, "updateRelease", selectedRelease)
            ReflectionHelpers.setField(activity, "updateFile", file)
            ReflectionHelpers.setField(activity, "updateSavedUri", null)
            ReflectionHelpers.setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(app))
            val type = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
            val ready = requireNotNull(type.enumConstants).single { (it as Enum<*>).name == "READY" }
            ReflectionHelpers.setField(activity, "updateStage", ready)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
        }
        awaitTag("update_install_action")
        return file
    }

    private fun starterFailure(throws: Boolean) {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val starts = AtomicInteger()
            activity.updateInstallWorker = { it.run() }
            activity.updateInstallStart = { _, _ ->
                starts.incrementAndGet()
                if (throws) throw IllegalStateException("synthetic")
                false
            }
            val originalAction = compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id
            val originalRow = row(activity)
            val originalScroll = scroll(activity)
            clickInstall()
            await { starts.get() == 1 }
            assertInstallFailure(activity)
            assertEquals(originalAction, compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id)
            assertSame(originalRow, row(activity))
            assertSame(originalScroll, scroll(activity))
            compose.onNodeWithTag("update_install_action").assertIsEnabled()
            clickInstall()
            await { starts.get() == 2 }
            assertInstallFailure(activity)
            assertTrue("Failed launch must keep the verified file for retry", file.exists())
        } finally { file.delete() }
    }
    @Test fun withoutWindowFocusInstallRemainsDisabledUntilFocusReturns() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            await { count("update_install_action") == 1 &&
                compose.onNodeWithTag("update_install_action").fetchSemanticsNode()
                    .config.contains(SemanticsProperties.Disabled) }
            compose.onNodeWithTag("update_install_action").assertIsNotEnabled()
            focusHost()
            await { count("update_install_action") == 1 &&
                !compose.onNodeWithTag("update_install_action").fetchSemanticsNode()
                    .config.contains(SemanticsProperties.Disabled) }
            compose.onNodeWithTag("update_install_action").assertIsEnabled()
        } finally { file.delete() }
    }

    @Test fun falseStarterReportsUnderOriginalInstallAndCanRetry() = starterFailure(false)
    @Test fun throwingStarterReportsUnderOriginalInstallAndCanRetry() = starterFailure(true)

    @Test fun preparationKeepsOriginalActionDisabledUntilFailure() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            val action = compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id
            val originalRow = row(activity)
            val originalScroll = scroll(activity)
            clickInstall()
            await { pending.size == 1 }
            assertEquals(action, compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id)
            assertSame(originalRow, row(activity))
            compose.onNodeWithTag("update_install_action").assertIsNotEnabled()
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
            assertEquals(0, starts.get())
            // Model a user changing the viewport after starting the operation. The
            // delayed result must not drag them back to the action or page top.
            await {
                originalScroll.height > 0 && originalScroll.childCount == 1 &&
                    originalScroll.getChildAt(0).height > originalScroll.height
            }
            compose.runOnUiThread {
                originalScroll.scrollTo(0, minOf(20,
                    originalScroll.getChildAt(0).height - originalScroll.height))
            }
            val userScrollY = originalScroll.scrollY
            assertTrue("Fixture must provide a nonzero user scroll", userScrollY > 0)
            compose.runOnUiThread { pending.single().run() }
            await { starts.get() == 1 }
            assertInstallFailure(activity)
            assertEquals(action, compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id)
            assertSame(originalRow, row(activity))
            assertSame(originalScroll, scroll(activity))
            assertEquals("Delayed feedback must preserve subsequent user scrolling", userScrollY, originalScroll.scrollY)
            compose.onNodeWithTag("update_install_action").assertIsEnabled()
        } finally { file.delete() }
    }


    private class DelayFirstInstall {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val interceptor = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (captured.complete(Unit)) return withContext(NonCancellable) {
                        release.await()
                        handler.onInterceptAction(action).also { completed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { completed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
    }

    private fun openChannelDialog() {
        awaitTag("update-channel-action")
        compose.onNodeWithTag("update-channel-action").performClick()
        awaitTag("update-channel-cancel")
    }

    private fun cancelChannelDialog() {
        compose.onNodeWithTag("update-channel-cancel").performClick()
        await { count("update-channel-cancel") == 0 }
        focusHost()
    }

    @Test fun cancelledChannelDialogRetiresHeldRealInstallClickButNewClickWorks() {
        val gate = DelayFirstInstall()
        val activity = start(gate::create)
        val file = readyForInstall(activity)
        try {
            val workers = AtomicInteger()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { workers.incrementAndGet(); it.run() }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { gate.captured.isCompleted }
            assertEquals(0, workers.get())
            openChannelDialog()
            cancelChannelDialog()
            // The original interceptor remains held indefinitely; this fresh real
            // click must make progress without waiting for that old event.
            clickInstall()
            await { starts.get() == 1 }
            assertEquals(1, workers.get())
            assertInstallFailure(activity)
            gate.release.complete(Unit)
            await { gate.completed.get() >= 2 }
            assertEquals("The cancelled dialog must retire the old event", 1, workers.get())
            assertEquals(1, starts.get())
        } finally {
            gate.release.complete(Unit)
            file.delete()
        }
    }

    @Test fun channelDialogRetiresQueuedInstallWorkerAndFreshClickWorks() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            openChannelDialog()
            compose.runOnUiThread { pending[0].run() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("A modal channel choice must revoke the old preparation", 0, starts.get())
            cancelChannelDialog()
            clickInstall()
            await { pending.size == 2 }
            compose.runOnUiThread { pending[1].run() }
            await { starts.get() == 1 }
            assertInstallFailure(activity)
        } finally { file.delete() }
    }

    @Test fun successfulSyntheticStarterReturnsWithRetryLabelAndNeedsNewTap() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val starts = AtomicInteger()
            activity.updateInstallWorker = { it.run() }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); true }
            clickInstall()
            await { starts.get() == 1 }
            // This fake launch does not open Android's installer. Drive the
            // normal Activity return lifecycle to exercise the About UI only.
            compose.runOnUiThread {
                requireNotNull(controller).pause()
                requireNotNull(controller).resume()
            }
            focusHost()
            val retryLabel = activity.getString(R.string.settings_update_install_retry)
            await {
                count("update_install_action") == 1 &&
                    containsText(compose.onNodeWithTag("update_install_action").fetchSemanticsNode(), retryLabel)
            }
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
            assertEquals("Returning must not automatically relaunch the installer", 1, starts.get())
            clickInstall()
            await { starts.get() == 2 }
        } finally { file.delete() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longVersionAtLargeFontHasUnclippedInstallationLabel() {
        val original = Configuration(app.resources.configuration)
        val originalScaledDensity = app.resources.displayMetrics.scaledDensity
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(original).apply { fontScale = 1.5f }, app.resources.displayMetrics)
        app.resources.displayMetrics.scaledDensity = app.resources.displayMetrics.density * 1.5f
        var file: File? = null
        try {
            val activity = start()
            val longRelease = release.copy(tagName = "v999999.0.0+release.long-build-metadata.long-build-metadata.20261201")
            file = readyForInstall(activity, longRelease)
            assertEquals(1.5f, activity.resources.configuration.fontScale, 0.001f)
            val viewport = scroll(activity)
            val host = all(row(activity)).single { it.tag == "update_install_action" }
            await { viewport.height > 0 && viewport.width > 0 && host.height > 0 }
            val widthDp = viewport.width / activity.resources.displayMetrics.density
            assertTrue("Fixture viewport must actually be narrow, width=${widthDp}dp", widthDp <= 330f)
            assertTrue("Install host must fit the viewport", host.width <= viewport.width)
            val viewportLocation = IntArray(2)
            val hostLocation = IntArray(2)
            viewport.getLocationInWindow(viewportLocation)
            host.getLocationInWindow(hostLocation)
            compose.runOnUiThread { viewport.scrollBy(0, hostLocation[1] - viewportLocation[1]) }
            val label = activity.getString(R.string.update_install, longRelease.tagName)
            val text = compose.onNodeWithText(label, useUnmergedTree = true)
            await { compose.onAllNodes(androidx.compose.ui.test.hasText(label), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            val node = text.fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue("The long label must wrap in the narrow large-font fixture", layout.lineCount > 1)
            assertFalse("The complete version must fit without overflow", layout.hasVisualOverflow)
            assertTrue("No line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
            assertEquals("Final character must remain in the measured layout", label.length,
                layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
            val lastCharacter = layout.getBoundingBox(label.lastIndex)
            assertTrue("The final character must be inside the text layout",
                lastCharacter.left >= 0f && lastCharacter.right <= layout.size.width &&
                    lastCharacter.top >= 0f && lastCharacter.bottom <= layout.size.height)
            val button = compose.onNodeWithTag("update_install_action").fetchSemanticsNode().boundsInWindow
            val textBounds = node.boundsInWindow
            assertTrue("Text must be within the button vertically", textBounds.top >= button.top && textBounds.bottom <= button.bottom)
            assertTrue("Text must be within the button horizontally", textBounds.left >= button.left && textBounds.right <= button.right)
        } finally {
            file?.delete()
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(original, app.resources.displayMetrics)
            app.resources.displayMetrics.scaledDensity = originalScaledDensity
        }
    }

    @Test fun delayedFailureRevealsFullFeedbackWhenUserHasNotMovedViewport() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            val viewport = scroll(activity)
            await { viewport.height > 0 && viewport.childCount == 1 && viewport.getChildAt(0).height > viewport.height }
            val origin = IntArray(2)
            viewport.getLocationInWindow(origin)
            val host = all(row(activity)).single { it.tag == "update_install_action" }
            await { host.height > 0 }
            val hostLocation = IntArray(2)
            host.getLocationInWindow(hostLocation)
            val desiredBottom = origin[1] + viewport.height - 4
            compose.runOnUiThread { viewport.scrollBy(0, hostLocation[1] + host.height - desiredBottom) }
            val button = compose.onNodeWithTag("update_install_action").fetchSemanticsNode().boundsInWindow
            viewport.getLocationInWindow(origin)
            assertTrue("Fixture must position the button near the bottom of the viewport",
                button.bottom <= origin[1] + viewport.height && button.bottom >= origin[1] + viewport.height - 16)
            val before = viewport.scrollY
            clickInstall()
            await { pending.size == 1 }
            assertEquals("Click must not move the already-visible button", before, viewport.scrollY)
            compose.runOnUiThread { pending.single().run() }
            await { starts.get() == 1 }
            assertInstallFailure(activity)
            await {
                viewport.getLocationInWindow(origin)
                val result = compose.onNodeWithTag("update-install-feedback").fetchSemanticsNode().boundsInWindow
                result.height > 0 && result.top >= origin[1] && result.bottom <= origin[1] + viewport.height
            }
            assertTrue("The unchanged viewport must move to reveal the complete feedback", viewport.scrollY > before)
        } finally { file.delete() }
    }

    @Test fun heldWorkerHasOnlyIndependentOwnerTokenAndCannotActAfterDestroy() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            val attempt = ReflectionHelpers.getField<Any>(activity, "installPreparation")
            val ownerToken = ReflectionHelpers.getField<Any>(attempt, "ownerToken")
            assertEquals("Owner must be an independent identity, not an inner panel",
                Any::class.java, ownerToken.javaClass)
            assertTrue(ownerToken.javaClass.declaredFields.none { !Modifier.isStatic(it.modifiers) })
            assertTrue("Attempt must not be an Activity-capturing inner class", Modifier.isStatic(attempt.javaClass.modifiers))
            val captured = pending.single().javaClass.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
                .map { it.isAccessible = true; it.get(pending.single()) }
            assertTrue("The held task must be the real one with this attempt", captured.any { it === attempt })
            assertTrue("Worker must not directly capture an Activity or an inner panel", captured.none {
                it is Activity || it?.javaClass?.simpleName == "AboutInstallPanel"
            })
            // Keep the actual worker held while the Activity goes through its real
            // lifecycle; no assumption about when garbage collection runs.
            compose.runOnUiThread {
                requireNotNull(controller).pause().stop().destroy()
            }
            assertTrue(activity.isDestroyed)
            assertEquals(0, starts.get())
            compose.runOnUiThread { pending.single().run() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Late work must not launch an installer", 0, starts.get())
            assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }

    @Test fun replacedAboutPanelRejectsOldWorkerAndAcceptsNewClick() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            val originalPanel = ReflectionHelpers.getField<Any>(activity, "aboutInstallPanel")
            // Exercise the real page reconstruction, retaining the same release
            // and channel so only panel ownership distinguishes the old attempt.
            compose.runOnUiThread { ReflectionHelpers.callInstanceMethod<Void>(activity, "render") }
            await {
                ReflectionHelpers.getField<Any?>(activity, "aboutInstallPanel")?.let { it !== originalPanel } == true
            }
            // Start a fresh preparation before releasing the old one: the old
            // callback must neither launch nor cancel the replacement attempt.
            clickInstall()
            await { pending.size == 2 }
            compose.runOnUiThread { pending[0].run() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, starts.get())
            compose.onNodeWithTag("update_install_action").assertIsNotEnabled()
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
            compose.runOnUiThread { pending[1].run() }
            await { starts.get() == 1 }
            assertInstallFailure(activity)
        } finally { file.delete() }
    }

    @Test fun channelRoundTripRejectsQueuedPreparation() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            compose.runOnUiThread {
                UpdateAvailability.setChannel(app, UpdateChannel.BETA)
                UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
                UpdateAvailability.save(app, release)
                pending.single().run()
            }
            await { ReflectionHelpers.getField<Any?>(activity, "installPreparation") == null }
            assertEquals(0, starts.get())
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }

    @Test fun leavingAboutRejectsQueuedPreparation() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            compose.runOnUiThread {
                activity.onBackPressedDispatcher.onBackPressed()
                pending.single().run()
            }
            assertTrue(activity.isFinishing)
            assertEquals(0, starts.get())
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }

    @Test fun pausingRejectsQueuedPreparationAndResumeRequiresNewTap() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starts = AtomicInteger()
            activity.updateInstallWorker = { pending += it }
            activity.updateInstallStart = { _, _ -> starts.incrementAndGet(); false }
            clickInstall()
            await { pending.size == 1 }
            compose.runOnUiThread {
                requireNotNull(controller).pause()
                pending.single().run()
            }
            assertEquals(0, starts.get())
            compose.runOnUiThread { requireNotNull(controller).resume() }
            focusHost()
            awaitTag("update_install_action")
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
            activity.updateInstallWorker = { it.run() }
            clickInstall()
            await { starts.get() == 1 }
            assertInstallFailure(activity)
        } finally { file.delete() }
    }

    @Test fun reentrantChannelChangeDuringFailedStarterDoesNotPublishOldError() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val starts = AtomicInteger()
            activity.updateInstallWorker = { it.run() }
            activity.updateInstallStart = { _, _ ->
                starts.incrementAndGet()
                UpdateAvailability.setChannel(app, UpdateChannel.BETA)
                UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
                UpdateAvailability.save(app, release)
                false
            }
            clickInstall()
            await { starts.get() == 1 }
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }

    @Test fun reentrantLeavingAboutDuringFailedStarterCannotPublishOldError() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val starts = AtomicInteger()
            activity.updateInstallWorker = { it.run() }
            activity.updateInstallStart = { _, _ ->
                starts.incrementAndGet()
                activity.onBackPressedDispatcher.onBackPressed()
                false
            }
            clickInstall()
            await { starts.get() == 1 }
            assertTrue(activity.isFinishing)
            assertNull("Retired panel must not publish a page-wide failure",
                ReflectionHelpers.getField<String?>(activity, "updateMessage"))
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }

    @Test fun reentrantPauseDuringFailedStarterCannotPublishOldError() {
        val activity = start()
        val file = readyForInstall(activity)
        try {
            val starts = AtomicInteger()
            activity.updateInstallWorker = { it.run() }
            activity.updateInstallStart = { _, _ ->
                starts.incrementAndGet()
                requireNotNull(controller).pause()
                false
            }
            clickInstall()
            await { starts.get() == 1 }
            compose.runOnUiThread { requireNotNull(controller).resume() }
            focusHost()
            awaitTag("update_install_action")
            compose.onNodeWithTag("update-install-feedback").assertDoesNotExist()
        } finally { file.delete() }
    }
}
