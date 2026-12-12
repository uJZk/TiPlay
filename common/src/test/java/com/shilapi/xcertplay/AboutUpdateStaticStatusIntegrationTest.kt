package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateDownloadAttempt
import com.shilapi.xcertplay.update.UpdateRelease
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import org.robolectric.shadows.ShadowWindowManagerGlobal
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Uses synthetic update metadata and in-memory network responses; no installer is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class AboutUpdateStaticStatusIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var originalFlags = 0
    private var hadLanguageKey = false
    private var originalLanguageValue: String? = null
    private var hadRunModeKey = false
    private var originalRunModeValue: String? = null
    private val queuedChecks = mutableListOf<Runnable>()
    private val release = UpdateRelease("v999999.0.0", "fixture.apk", "https://example.com/fixture.apk", "https://example.com/SHA256SUMS.txt")

    private class Probe {
        val processors = CopyOnWriteArrayList<Processor>()
        val messages = CopyOnWriteArrayList<Pair<Int, A2uiServerToClientMessage>>()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        fun create(catalog: A2uiCatalog): Processor {
            val index = processors.size
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
            val wrapped = object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    messages.add(index to message)
                    actual.processMessage(message)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try { actual.collectMessages() } finally { exited.incrementAndGet() }
                }
            }
            processors.add(wrapped)
            return wrapped
        }
    }

    /** Blocks the first real consumer across Activity destruction, then observes its exit. */
    private class DelayedFirstConsumerProbe {
        val processors = CopyOnWriteArrayList<Processor>()
        val messages = CopyOnWriteArrayList<Pair<Int, A2uiServerToClientMessage>>()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val firstReleased = AtomicInteger()
        val releaseFirst = CompletableDeferred<Unit>()
        fun create(catalog: A2uiCatalog): Processor {
            val index = processors.size
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
            val wrapped = object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    messages.add(index to message)
                    actual.processMessage(message)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try {
                        if (index == 0) withContext(NonCancellable) {
                            releaseFirst.await()
                            firstReleased.incrementAndGet()
                        }
                        actual.collectMessages()
                    } finally { exited.incrementAndGet() }
                }
            }
            processors.add(wrapped)
            return wrapped
        }
    }

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        val languagePrefs = app.getSharedPreferences("diplay", 0)
        hadLanguageKey = languagePrefs.contains("app_language")
        originalLanguageValue = languagePrefs.getString("app_language", null)
        val modePrefs = app.getSharedPreferences("xcertplay_airplay", 0)
        hadRunModeKey = modePrefs.contains("run_mode")
        originalRunModeValue = modePrefs.getString("run_mode", null)
        AppLocale.save(app, AppLocale.ENGLISH)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }
    @After fun cleanup() {
        try {
            compose.runOnIdle {
                controller?.let { if (!it.get().isDestroyed) it.pause().stop().destroy() }
            }
        } finally {
            UpdateAvailability.clearAllForTest(app)
            val languageEdit = app.getSharedPreferences("diplay", 0).edit()
            if (hadLanguageKey) languageEdit.putString("app_language", originalLanguageValue)
            else languageEdit.remove("app_language")
            languageEdit.commit()
            val modeEdit = app.getSharedPreferences("xcertplay_airplay", 0).edit()
            if (hadRunModeKey) modeEdit.putString("run_mode", originalRunModeValue)
            else modeEdit.remove("run_mode")
            modeEdit.commit()
            app.applicationInfo.flags = originalFlags
        }
    }

    private fun newController(factory: (A2uiCatalog) -> Processor): ActivityController<DiPlayActivity> =
        Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).also {
            it.get().updateStatusProcessorFactory = factory
            it.get().updateCheckWorker = { work -> queuedChecks.add(work) }
            it.get().scheduleOpenUpdateCheck = {}
        }
    private fun newController(probe: Probe): ActivityController<DiPlayActivity> = newController(probe::create)

    private fun start(probe: Probe): DiPlayActivity {
        controller = newController(probe).create().start().resume().visible()
        return requireNotNull(controller).get()
    }
    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(all(view.getChildAt(i)))
    }
    private fun row(activity: DiPlayActivity) = ReflectionHelpers.getField<FrameLayout>(activity, "updateRowHost")
    private fun semanticDescendants(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(node)
        node.children.forEach { yieldAll(semanticDescendants(it)) }
    }
    /** Read only this surface's own unmerged root, never a different Activity or surface. */
    private fun statusNodes(control: A2uiUpdateStatusView, text: String): List<SemanticsNode> {
        val roots = all(control.view).filterIsInstance<RootForTest>().toList()
        if (roots.size != 1) return emptyList()
        return semanticDescendants(roots.single().semanticsOwner.unmergedRootSemanticsNode).filter { node ->
            node.config.getOrNull(SemanticsProperties.TestTag) == "about-update-status" &&
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }.toList()
    }
    private fun statusControl(activity: DiPlayActivity): A2uiUpdateStatusView? {
        val rowStatus = ReflectionHelpers.getField<A2uiUpdateStatusView?>(activity, "updateStatusControl")
        val panel = ReflectionHelpers.getField<Any?>(activity, "aboutInstallPanel")
        val installStatus = panel?.let { ReflectionHelpers.getField<A2uiUpdateStatusView?>(it, "statusControl") }
        return rowStatus ?: installStatus
    }
    private fun statusSnapshot(activity: DiPlayActivity, text: String): Pair<ComposeView, Int>? {
        var result: Pair<ComposeView, Int>? = null
        compose.runOnIdle {
            val control = statusControl(activity)
            val decor = activity.window.decorView
            if (control != null && control.view.isAttachedToWindow && decor.windowToken != null &&
                control.view.windowToken === decor.windowToken) {
                val node = statusNodes(control, text).singleOrNull()
                if (node != null) result = control.view to node.id
            }
        }
        return result
    }
    private fun statusView(activity: DiPlayActivity, text: String): ComposeView? =
        statusSnapshot(activity, text)?.first
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun awaitText(activity: DiPlayActivity, text: String): ComposeView {
        await { statusView(activity, text) != null }
        return requireNotNull(statusView(activity, text))
    }
    private fun progressControl(activity: DiPlayActivity): A2uiDownloadProgressView? =
        ReflectionHelpers.getField(activity, "aboutDownloadProgress")

    /** Check the visible A2UI semantics as well as its host's currently rendered value. */
    private fun awaitProgress(activity: DiPlayActivity, text: String): A2uiDownloadProgressView {
        await {
            val control = progressControl(activity)
            control != null && control.view.isAttachedToWindow && control.currentText == text &&
                compose.onAllNodes(hasTestTag("about_download_progress") and hasText(text), useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
        }
        return requireNotNull(progressControl(activity))
    }

    private fun assertVisibleProgress(activity: DiPlayActivity, control: A2uiDownloadProgressView, text: String) {
        assertSame(control, awaitProgress(activity, text))
        assertTrue(control.view.isShown)
    }
    private fun setStage(activity: DiPlayActivity, name: String) {
        val type = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
        val entry = requireNotNull(type.enumConstants).single { (it as Enum<*>).name == name }
        ReflectionHelpers.setField(activity, "updateStage", entry)
    }
    private fun renderStage(activity: DiPlayActivity, name: String) = compose.runOnIdle {
        setStage(activity, name)
        ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
    }
    private fun stageName(activity: DiPlayActivity) =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name
    private fun data(probe: Probe, index: Int): A2uiUpdateDataModelMessage =
        probe.messages.filter { it.first == index }.map { it.second }
            .filterIsInstance<A2uiUpdateDataModelMessage>().first()
    private fun publishBackground(value: UpdateRelease?) {
        val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, value, failed = false))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun debugBuildDoesNotCreateStatusSurfaceOrUpdateActions() {
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        val probe = Probe()
        val activity = start(probe)
        renderStage(activity, "CHECKING")
        shadowOf(Looper.getMainLooper()).idle()
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_update_development_build))).fetchSemanticsNodes().size == 1 }
        assertNull(activity.window.decorView.findViewWithTag<View>("update_check_action"))
        assertTrue(compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().isEmpty())
        assertTrue(probe.processors.isEmpty())
        assertTrue(queuedChecks.isEmpty())
    }

    @Test fun headUnitUpdateRowKeepsNativeStaticStatusWithoutCreatingProcessor() {
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.HEAD_UNIT)
        val probe = Probe()
        // Construct without Activity startup to avoid background work scheduling.
        val activity = newController(probe).get()
        for ((stage, resource) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying)) {
            setStage(activity, stage)
            val legacyRow = ReflectionHelpers.callInstanceMethod<View>(activity, "updateRow")
            val status = all(legacyRow).filterIsInstance<TextView>()
                .single { it.text.toString() == activity.getString(resource) }
            assertEquals(TextView::class.java, status.javaClass)
            assertTrue(all(legacyRow).none { it is androidx.compose.ui.platform.ComposeView })
            assertEquals(stage, stageName(activity))
        }
        assertTrue(probe.processors.isEmpty())
        assertTrue(queuedChecks.isEmpty())
    }

    @Test fun statusOrderPreservesMessageAndDoesNotIntroduceActions() {
        val probe = Probe()
        val activity = start(probe)
        for ((stage, resource) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying)) {
            ReflectionHelpers.setField(activity, "updateMessage", "synthetic status message")
            renderStage(activity, stage)
            val status = awaitText(activity, activity.getString(resource))
            val views = all(row(activity)).toList()
            val message = views.filterIsInstance<TextView>().single { it.text == "synthetic status message" }
            assertTrue(views.indexOf(message) < views.indexOf(status))
            assertTrue(views.filterIsInstance<Button>().isEmpty())
            assertEquals(stage, stageName(activity))
        }
        assertTrue(queuedChecks.isEmpty())
    }

    @Test fun otherStatesKeepExpectedTextAndActions() {
        val probe = Probe()
        UpdateAvailability.save(app, release)
        val activity = start(probe)
        compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
        assertTrue(activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
        val downloads = mutableListOf<Runnable>()
        activity.updateDownloadWorker = { downloads.add(it) }
        ReflectionHelpers.setField(activity, "updateRelease", release)
        for (name in listOf("IDLE", "FAILED", "AVAILABLE", "READY")) {
            renderStage(activity, name)
            await { row(activity).findViewWithTag<View>("update_check_action")?.isAttachedToWindow == true }
            val buttons = all(row(activity)).filterIsInstance<Button>().map { it.text.toString() }.toList()
            compose.onNodeWithTag("update_check_action").assertExists()
            when (name) {
                "AVAILABLE" -> {
                    await { compose.onAllNodes(hasTestTag("update_download_action") and
                        hasText(activity.getString(R.string.update_download))).fetchSemanticsNodes().size == 1 }
                    val scroll = all(activity.window.decorView).filterIsInstance<ScrollView>().first()
                    val button = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
                    compose.runOnUiThread {
                        val location = IntArray(2)
                        scroll.getLocationInWindow(location)
                        val delta = kotlin.math.ceil(button.positionInWindow.y + button.size.height -
                            (location[1] + scroll.height - scroll.paddingBottom)).toInt()
                        if (delta > 0) scroll.scrollBy(0, delta)
                    }
                    compose.waitForIdle()
                    compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled().performClick()
                    await { stageName(activity) == "DOWNLOADING" && downloads.size == 1 }
                    val attempt = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
                    assertTrue("the actual download action accepted one current attempt", UpdateDownloadAttempt.isCurrent(attempt))
                }
                "READY" -> {
                    assertFalse(buttons.contains(activity.getString(R.string.update_install, release.tagName)))
                    await { compose.onAllNodes(hasTestTag("update_install_action") and
                        hasText(activity.getString(R.string.update_install, release.tagName)))
                        .fetchSemanticsNodes().size == 1 }
                }
                else -> assertEquals(0, buttons.size)
            }
        }
        ReflectionHelpers.setField(activity, "updateProgress", 37)
        renderStage(activity, "DOWNLOADING")
        awaitProgress(activity, activity.getString(R.string.update_downloading, 37))
        assertTrue(all(row(activity)).filterIsInstance<Button>().none())
        assertTrue("download uses its own processor, not a static status processor", probe.processors.isEmpty())
        assertTrue(queuedChecks.isEmpty())
    }

    @Test fun readyInstallPreparationKeepsActionAndA2uiVerificationAndCancelsOnPause() {
        val probe = Probe()
        val activity = start(probe)
        fun restoreWindowFocus() {
            compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
        }
        // Robolectric does not always dispatch window focus when resumed.
        // The production button correctly requires a focused window.
        restoreWindowFocus()
        val exported = File.createTempFile("synthetic-install-", ".apk", activity.cacheDir)
        exported.writeBytes(byteArrayOf(1, 2, 3))
        try {
            val workers = CopyOnWriteArrayList<Runnable>()
            var launches = 0
            activity.updateInstallWorker = { workers.add(it) }
            activity.updateInstallStart = { _, _ -> launches++; true }
            compose.runOnIdle {
                UpdateAvailability.save(app, release)
                ReflectionHelpers.setField(activity, "updateRelease", release)
                ReflectionHelpers.setField(activity, "updateFile", exported)
                ReflectionHelpers.setField(activity, "updateSavedPath", exported.absolutePath)
                ReflectionHelpers.setField(activity, "updateSavedUri", Uri.parse("content://example.test/export/1"))
                ReflectionHelpers.setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(app))
                setStage(activity, "READY")
                ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
            }
            await {
                val nodes = compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes()
                nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
            }
            val original = compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id
            val originalRow = row(activity)
            compose.onNodeWithTag("update_install_action").performClick()
            await { workers.size == 1 }
            assertEquals(0, launches)
            assertNotNull(ReflectionHelpers.getField<Any?>(activity, "installPreparation"))
            compose.onNodeWithTag("update_install_action").assertIsNotEnabled()
            assertEquals(original, compose.onNodeWithTag("update_install_action").fetchSemanticsNode().id)
            assertSame(originalRow, row(activity))
            // A disabled node may omit OnClick entirely, or expose it for
            // accessibility. If present, exercise it as a queued duplicate.
            val disabled = compose.onNodeWithTag("update_install_action").fetchSemanticsNode()
            if (disabled.config.contains(SemanticsActions.OnClick)) {
                compose.onNodeWithTag("update_install_action").performSemanticsAction(SemanticsActions.OnClick) { it() }
            } else {
                assertFalse("Disabled action must not expose an absent OnClick",
                    disabled.config.contains(SemanticsActions.OnClick))
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, workers.size)
            assertEquals(0, launches)
            val verification = awaitText(activity, activity.getString(R.string.update_verifying))
            assertEquals("READY", stageName(activity))
            assertTrue(generateSequence(verification as View) { it.parent as? View }
                .takeWhile { it !== row(activity) }
                .any { it is androidx.compose.ui.platform.ComposeView })
            await { probe.entered.get() == 1 && probe.messages.any { it.first == 0 && it.second is A2uiUpdateDataModelMessage } }
            assertEquals("about-update-status", data(probe, 0).surfaceId)
            assertEquals("/status", data(probe, 0).path)
            assertEquals(activity.getString(R.string.update_verifying), data(probe, 0).value)
            assertTrue(exported.exists())
            compose.runOnIdle { requireNotNull(controller).pause() }
            assertNull(ReflectionHelpers.getField<Any?>(activity, "installPreparation"))
            assertEquals(1, workers.size)
            assertEquals(0, launches)
            compose.runOnIdle { requireNotNull(controller).resume() }
            restoreWindowFocus()
            await {
                val nodes = compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes()
                nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
            }
            compose.onNodeWithTag("update_install_action").assertIsEnabled()
            // Run the actual held worker only after resumption; cancellation must
            // prevent the former preparation from launching or showing its status.
            compose.runOnIdle { workers.single().run() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("READY", stageName(activity))
            assertEquals(0, launches)
            assertNull(ReflectionHelpers.getField<Any?>(activity, "installPreparation"))
            assertNull(statusView(activity, activity.getString(R.string.update_verifying)))
            assertTrue(exported.exists())
        } finally {
            exported.delete()
        }
    }

    @Test fun statusIsBoundToActualA2uiModelAndOldProcessorCannotChangeNewSurface() {
        val probe = Probe()
        val activity = start(probe)
        renderStage(activity, "CHECKING")
        awaitText(activity, activity.getString(R.string.update_checking))
        await { probe.entered.get() == 1 && probe.messages.any { it.first == 0 && it.second is A2uiUpdateDataModelMessage } }
        val old = probe.processors[0]
        val oldData = data(probe, 0)
        assertEquals("about-update-status", oldData.surfaceId)
        assertEquals("/status", oldData.path)
        assertEquals(activity.getString(R.string.update_checking), oldData.value)
        old.processMessage(A2uiUpdateDataModelMessage(oldData.surfaceId, oldData.path, "synthetic model proof"))
        awaitText(activity, "synthetic model proof")
        renderStage(activity, "VERIFYING")
        awaitText(activity, activity.getString(R.string.update_verifying))
        await { probe.entered.get() == 2 && probe.exited.get() == 1 && probe.messages.any { it.first == 1 && it.second is A2uiUpdateDataModelMessage } }
        val latest = probe.processors[1]
        val latestData = data(probe, 1)
        assertEquals(activity.getString(R.string.update_verifying), latestData.value)
        old.processMessage(A2uiUpdateDataModelMessage(oldData.surfaceId, oldData.path, "synthetic stale value"))
        // An observed update on the current processor is a real message-consumption barrier.
        latest.processMessage(A2uiUpdateDataModelMessage(latestData.surfaceId, latestData.path, "synthetic current barrier"))
        awaitText(activity, "synthetic current barrier")
        assertNull(statusView(activity, "synthetic stale value"))
        assertEquals("VERIFYING", stageName(activity))
    }

    @Test fun statusLookupDoesNotAttributeAnotherAttachedSurfaceToCurrentStatus() {
        val probe = Probe()
        val activity = start(probe)
        renderStage(activity, "CHECKING")
        val checking = activity.getString(R.string.update_checking)
        val verifying = activity.getString(R.string.update_verifying)
        val current = awaitText(activity, checking)
        val other = A2uiUpdateStatusView(activity, UpdateStaticStatus.VERIFYING)
        try {
            compose.runOnIdle { row(activity).addView(other.view) }
            await {
                var otherReady = false
                compose.runOnIdle {
                    otherReady = other.view.isAttachedToWindow && statusNodes(other, verifying).size == 1
                }
                otherReady
            }
            assertSame(current, statusView(activity, checking))
            assertNull("matching text in another attached surface must not match the current status",
                statusView(activity, verifying))
        } finally {
            compose.runOnIdle { other.dispose(); row(activity).removeView(other.view) }
        }
    }

    @Test fun acceptedBackgroundCacheDoesNotReplaceCheckingOrVerifyingSurface() {
        val probe = Probe()
        val activity = start(probe)
        for ((stage, resource) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying)) {
            renderStage(activity, stage)
            val before = awaitText(activity, activity.getString(resource))
            val beforeNode = requireNotNull(statusSnapshot(activity, activity.getString(resource))).second
            val created = probe.processors.size
            compose.runOnIdle { publishBackground(release) }
            assertEquals(stage, stageName(activity))
            assertSame(before, statusView(activity, activity.getString(resource)))
            assertEquals(beforeNode, requireNotNull(statusSnapshot(activity, activity.getString(resource))).second)
            assertEquals(created, probe.processors.size)
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun backgroundCacheKeepsStatusFocusedChannelAndNonzeroScroll() {
        val probe = Probe()
        val activity = start(probe)
        val previousTouchMode = ShadowWindowManagerGlobal.getInTouchMode()
        val decor = activity.window.decorView
        val previousWindowFocus = decor.hasWindowFocus()
        try {
            compose.runOnIdle {
                requireNotNull(controller).windowFocusChanged(true)
                // Native requestFocusFromTouch previously left touch mode before
                // requesting focus. Keep that precondition for Compose semantics.
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
            }
            await { decor.hasWindowFocus() }
            assertFalse(ShadowWindowManagerGlobal.getInTouchMode())
            for ((stage, resource) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying)) {
                renderStage(activity, stage)
                val status = awaitText(activity, activity.getString(resource))
                val statusNode = requireNotNull(statusSnapshot(activity, activity.getString(resource))).second
                val root = row(activity)
                val scroll = all(activity.window.decorView).filterIsInstance<ScrollView>().single()
                await { scroll.childCount > 0 && scroll.height > 0 && scroll.getChildAt(0).height > scroll.height }
                await { compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1 }
                fun channelEnabled() = !compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
                    .config.contains(SemanticsProperties.Disabled)
                // VERIFYING intentionally disables channel changes; use the real Back
                // button to check focus there. CHECKING keeps the channel selectable.
                val channelAllowed = stage == "CHECKING"
                await { channelEnabled() == channelAllowed }
                val backLabel = activity.getString(R.string.back)
                if (channelAllowed) {
                    compose.onNodeWithTag("update-channel-action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                } else {
                    await { compose.onAllNodes(hasText(backLabel)).fetchSemanticsNodes().size == 1 }
                    compose.onNodeWithText(backLabel).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                }
                fun isFocused() = if (channelAllowed) compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().config[SemanticsProperties.Focused] else
                    compose.onNodeWithText(backLabel).fetchSemanticsNode().config[SemanticsProperties.Focused]
                await { isFocused() }
                compose.runOnIdle { scroll.scrollTo(0, minOf(24, scroll.getChildAt(0).height - scroll.height)) }
                assertTrue("$stage focus must survive scrolling before the background update", isFocused())
                val beforeY = scroll.scrollY
                assertTrue("test must exercise nonzero scroll", beforeY > 0)
                val beforeProcessors = probe.processors.size
                compose.runOnIdle { publishBackground(release) }
                assertSame(root, row(activity))
                assertSame(status, statusView(activity, activity.getString(resource)))
                assertEquals(statusNode, requireNotNull(statusSnapshot(activity, activity.getString(resource))).second)
                assertEquals("$stage channel availability must remain stable", channelAllowed, channelEnabled())
                assertTrue("$stage focus target must retain focus", isFocused())
                assertEquals(beforeY, scroll.scrollY)
                assertEquals(beforeProcessors, probe.processors.size)
                assertEquals(stage, stageName(activity))
            }
        } finally {
            compose.runOnIdle {
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, previousTouchMode))
                requireNotNull(controller).windowFocusChanged(previousWindowFocus)
            }
        }
    }

    @Test fun downloadProgressUsesA2uiAndThenUsesA2uiVerification() {
        val probe = Probe()
        val activity = start(probe)
        fun refreshDownload(progress: Int?) {
            compose.runOnIdle {
                setStage(activity, "DOWNLOADING")
                ReflectionHelpers.setField(activity, "updateProgress", progress)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "refreshUpdateUi",
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType!!,
                        ReflectionHelpers.getField<Int>(activity, "updateGeneration")))
            }
        }
        refreshDownload(null)
        val unknown = activity.getString(R.string.update_downloading_indeterminate)
        awaitProgress(activity, unknown)
        val node = compose.onNodeWithTag("about_download_progress", useUnmergedTree = true).fetchSemanticsNode()
        assertFalse("percentage changes must not be announced as a live region",
            node.config.contains(SemanticsProperties.LiveRegion))
        assertFalse("download progress is status text, not a heading",
            node.config.contains(SemanticsProperties.Heading))
        assertTrue(probe.processors.isEmpty())
        var previous = unknown
        for (percent in listOf(1, 37, 100)) {
            refreshDownload(percent)
            val expected = activity.getString(R.string.update_downloading, percent)
            awaitProgress(activity, expected)
            assertEquals(0, compose.onAllNodes(hasTestTag("about_download_progress") and hasText(previous),
                useUnmergedTree = true).fetchSemanticsNodes().size)
            assertTrue(probe.processors.isEmpty())
            previous = expected
        }
        renderStage(activity, "VERIFYING")
        awaitText(activity, activity.getString(R.string.update_verifying))
        assertEquals(0, compose.onAllNodes(hasTestTag("about_download_progress") and hasText(previous),
            useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, probe.processors.size)
        assertEquals(activity.getString(R.string.update_verifying), data(probe, 0).value)
    }

    /** Real About download action; the worker is captured so this test never accesses the network. */
    private fun beginCapturedAboutDownload(
        progressFactory: ((A2uiCatalog) -> Processor)? = null,
        beforeDownload: (DiPlayActivity) -> Unit = {},
    ): Pair<DiPlayActivity, A2uiDownloadProgressView> {
        UpdateAvailability.save(app, release)
        val activity = if (progressFactory == null) start(Probe()) else {
            controller = newController(Probe()).also { it.get().updateProgressProcessorFactory = progressFactory }
                .create().start().resume().visible()
            requireNotNull(controller).get()
        }
        val scheduled = mutableListOf<Runnable>()
        activity.updateDownloadWorker = { scheduled += it }
        await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
        beforeDownload(activity)
        compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
        assertTrue("fixture: Activity and decor window have focus",
            activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
        val control = requireNotNull(ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(activity, "updateCheckControl"))
        val token = requireNotNull(activity.window.decorView.windowToken)
        assertTrue("fixture: live SDK control belongs to this Activity window", control.isStableMode() &&
            control.view.isAttachedToWindow && control.view.isShown && control.view.windowToken === token &&
            control.composeView.windowToken === token)
        compose.onNodeWithTag("update_download_action").assertIsEnabled().performClick()
        await { stageName(activity) == "DOWNLOADING" && scheduled.size == 1 }
        val attempt = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
        assertTrue("one accepted download owns the current attempt", UpdateDownloadAttempt.isCurrent(attempt))
        val initial = activity.getString(R.string.update_downloading_indeterminate)
        return activity to awaitProgress(activity, initial)
    }

    /** Exercises the same guarded method invoked by the real worker's main-thread progress callback. */
    private fun deliverProgress(activity: DiPlayActivity, percent: Int) = compose.runOnIdle {
        ReflectionHelpers.setField(activity, "updateProgress", percent)
        ReflectionHelpers.callInstanceMethod<Void>(activity, "syncVisibleDownloadProgress")
    }

    @Test fun delayedProgressProcessorKeepsOneVisibleAccessibleLabelAndCatchesUp() {
        val probe = DelayedFirstConsumerProbe()
        try {
            val (activity, progress) = beginCapturedAboutDownload(progressFactory = probe::create)
            val initial = activity.getString(R.string.update_downloading_indeterminate)
            await { probe.entered.get() == 1 }
            val initialNode = compose.onNodeWithTag("about_download_progress", useUnmergedTree = true).fetchSemanticsNode()
            assertTrue(initialNode.layoutInfo.isPlaced && initialNode.size.height > 0 && initialNode.size.width > 0)
            assertFalse(initialNode.config.contains(SemanticsProperties.LiveRegion))
            val initialHeight = progress.view.height
            assertTrue("The visible fallback reserves actual measured height", initialHeight > 0)
            deliverProgress(activity, 37)
            val latest = activity.getString(R.string.update_downloading, 37)
            assertVisibleProgress(activity, progress, latest)
            assertEquals(0, compose.onAllNodes(hasTestTag("about_download_progress") and hasText(initial),
                useUnmergedTree = true).fetchSemanticsNodes().size)
            probe.releaseFirst.complete(Unit)
            await { probe.firstReleased.get() == 1 && probe.processors.first().activeSurfaces.value.isNotEmpty() }
            // The fallback and surface have the same semantics tag. A real change of
            // semantics node identity shows that the accessible surface took over.
            await {
                val nodes = compose.onAllNodes(hasTestTag("about_download_progress") and hasText(latest),
                    useUnmergedTree = true).fetchSemanticsNodes()
                nodes.size == 1 && nodes.single().id != initialNode.id && nodes.single().layoutInfo.isPlaced
            }
            assertEquals(initialHeight, progress.view.height)
            assertFalse(compose.onNodeWithTag("about_download_progress", useUnmergedTree = true)
                .fetchSemanticsNode().config.contains(SemanticsProperties.LiveRegion))
            val creates = probe.messages.filter { it.first == 0 }.map { it.second }.filterIsInstance<A2uiCreateSurfaceMessage>()
            assertEquals(1, creates.size)
            assertFalse(creates.single().shouldSendDataModel)
            assertTrue(probe.messages.none { it.first == 0 && it.second is A2uiUpdateDataModelMessage })
        } finally {
            probe.releaseFirst.complete(Unit)
        }
    }

    @Test fun oldDelayedProgressProcessorCannotReplaceRecreatedVisibleProgress() {
        val probe = DelayedFirstConsumerProbe()
        try {
            val (activity, old) = beginCapturedAboutDownload(progressFactory = probe::create)
            val oldText = old.currentText
            await { probe.entered.get() == 1 }
            compose.runOnIdle {
                ReflectionHelpers.setField(activity, "updateProgress", 46)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
            }
            val currentText = activity.getString(R.string.update_downloading, 46)
            val current = awaitProgress(activity, currentText)
            assertNotSame(old, current)
            assertFalse(old.view.isAttachedToWindow)
            await { probe.entered.get() == 2 }
            probe.releaseFirst.complete(Unit)
            await { probe.firstReleased.get() == 1 && probe.exited.get() >= 1 }
            assertEquals(oldText, old.currentText)
            assertVisibleProgress(activity, current, currentText)
            deliverProgress(activity, 57)
            assertVisibleProgress(activity, current, activity.getString(R.string.update_downloading, 57))
            assertEquals(oldText, old.currentText)
            assertEquals(0, compose.onAllNodes(hasTestTag("about_download_progress") and hasText(oldText),
                useUnmergedTree = true).fetchSemanticsNodes().size)
        } finally {
            probe.releaseFirst.complete(Unit)
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun realAboutDownloadProgressPreservesPageRowLabelFocusAndUserScroll() {
        val originalTouchMode = ShadowWindowManagerGlobal.getInTouchMode()
        var originalFocus: Boolean? = null
        try {
            val (activity, progress) = beginCapturedAboutDownload { host ->
                originalFocus = host.window.decorView.hasWindowFocus()
                compose.runOnIdle {
                    requireNotNull(controller).windowFocusChanged(true)
                    ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                        ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                }
                // Match the real small-screen interaction: reveal the download
                // control before attempting to focus it, as the action test does.
                val scroll = all(host.window.decorView).filterIsInstance<ScrollView>().single()
                await { scroll.height > 0 }
                val download = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
                compose.runOnUiThread {
                    val location = IntArray(2)
                    scroll.getLocationInWindow(location)
                    val delta = kotlin.math.ceil(download.positionInWindow.y + download.size.height -
                        (location[1] + scroll.height - scroll.paddingBottom)).toInt()
                    if (delta > 0) scroll.scrollBy(0, delta)
                }
                compose.waitForIdle()
                val control = requireNotNull(ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(host, "updateCheckControl"))
                val inner = control.composeView.getChildAt(0)
                compose.runOnUiThread { inner.requestFocusFromTouch() }
                compose.onNodeWithTag("update_download_action")
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.RequestFocus) {
                        val accepted = it()
                        assertTrue("focus request: composeFocusable=${control.composeView.isFocusable} " +
                            "composeTouchFocusable=${control.composeView.isFocusableInTouchMode} " +
                            "composeFocused=${control.composeView.isFocused} windowFocus=${host.hasWindowFocus()} " +
                            "innerFocusable=${inner.isFocusable} innerFocused=${inner.isFocused} " +
                            "focusOwner=${host.window.decorView.findFocus()?.javaClass?.simpleName}", accepted)
                    }
                assertTrue(compose.onNodeWithTag("update_download_action").fetchSemanticsNode().config[SemanticsProperties.Focused])
            }
            val decor = activity.window.decorView
            await { decor.hasWindowFocus() }
            // Establish equal-width percentages before recording the viewport so a legitimate
            // height change from indeterminate text cannot explain a later scroll clamp.
            deliverProgress(activity, 11)
            await { progress.currentText == activity.getString(R.string.update_downloading, 11) }
            val originalRow = row(activity)
            val originalScroll = all(decor).filterIsInstance<ScrollView>().single()
            val back = activity.getString(R.string.back)
            await { originalScroll.height > 0 && originalScroll.childCount == 1 && originalScroll.getChildAt(0).height > originalScroll.height }
            compose.runOnIdle { originalScroll.scrollTo(0, 0) }
            await {
                val nodes = compose.onAllNodes(hasText(back)).fetchSemanticsNodes()
                nodes.size == 1 && nodes.single().layoutInfo.isPlaced && nodes.single().size.width > 0 &&
                    nodes.single().size.height > 0 && originalScroll.isAttachedToWindow && decor.hasWindowFocus()
            }
            compose.onNodeWithText(back).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            await { compose.onNodeWithText(back).fetchSemanticsNode().config[SemanticsProperties.Focused] }
            compose.runOnIdle { originalScroll.scrollTo(0, minOf(24, originalScroll.getChildAt(0).height - originalScroll.height)) }
            val originalY = originalScroll.scrollY
            assertTrue("The test must exercise an actual user viewport", originalY > 0)
            for (percent in listOf(22, 33, 44)) {
                deliverProgress(activity, percent)
                val text = activity.getString(R.string.update_downloading, percent)
                await { progress.currentText == text }
                assertSame(originalScroll, all(decor).filterIsInstance<ScrollView>().single())
                assertSame(originalRow, row(activity))
                assertVisibleProgress(activity, progress, text)
                assertTrue(progress.view.isAttachedToWindow && progress.view.isShown)
                assertEquals(originalY, originalScroll.scrollY)
                assertTrue(compose.onNodeWithText(back).fetchSemanticsNode().config[SemanticsProperties.Focused])
                assertEquals("DOWNLOADING", stageName(activity))
            }
        } finally {
            compose.runOnIdle {
                ReflectionHelpers.callStaticMethod<Void>(ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, originalTouchMode))
                originalFocus?.let { controller?.windowFocusChanged(it) }
            }
        }
    }

    @Test fun backgroundProgressDoesNotMutateUntilResumeThenCatchesUp() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        val originalRow = row(activity)
        compose.runOnIdle { requireNotNull(controller).pause() }
        deliverProgress(activity, 27)
        assertEquals(original, progress.currentText)
        compose.runOnIdle { requireNotNull(controller).resume() }
        val expected = activity.getString(R.string.update_downloading, 27)
        await { progress.currentText == expected }
        assertSame(originalRow, row(activity))
        assertVisibleProgress(activity, progress, expected)
    }

    @Test fun hiddenProgressDoesNotMutateUntilVisibleAndRevalidated() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        val originalRow = row(activity)
        compose.runOnIdle { originalRow.visibility = View.GONE }
        deliverProgress(activity, 38)
        assertEquals(original, progress.currentText)
        compose.runOnIdle { originalRow.visibility = View.VISIBLE }
        deliverProgress(activity, 38)
        val expected = activity.getString(R.string.update_downloading, 38)
        await { progress.currentText == expected }
        assertSame(originalRow, row(activity))
        assertVisibleProgress(activity, progress, expected)
    }

    @Test fun retiredChannelNeverMutatesTheOldProgressView() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            UpdateAvailability.save(app, release)
            ReflectionHelpers.setField(activity, "updateProgress", 49)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "syncVisibleDownloadProgress")
            assertEquals(original, progress.currentText)
        }
    }

    @Test fun replacementDownloadTokenNeverMutatesOldProgress() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        val replacement = UpdateDownloadAttempt.begin()
        try {
            deliverProgress(activity, 51)
            assertEquals(original, progress.currentText)
        } finally { UpdateDownloadAttempt.invalidate(replacement) }
    }

    @Test fun obsoleteGenerationAndDifferentStageCannotMutateOldProgress() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        val generation = ReflectionHelpers.getField<Int>(activity, "updateGeneration")
        compose.runOnIdle { ReflectionHelpers.setField(activity, "updateGeneration", generation + 1) }
        deliverProgress(activity, 62)
        assertEquals(original, progress.currentText)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "updateGeneration", generation)
            setStage(activity, "VERIFYING")
        }
        deliverProgress(activity, 73)
        assertEquals(original, progress.currentText)
    }

    @Test fun simulatedPageChangeAndDestroyNeverMutateOldProgress() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "connection")
            ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
        }
        assertFalse(progress.view.isAttachedToWindow)
        deliverProgress(activity, 84)
        assertEquals(original, progress.currentText)
        compose.runOnIdle { requireNotNull(controller).pause().stop().destroy() }
        deliverProgress(activity, 95)
        assertEquals(original, progress.currentText)
    }

    @Test fun reattachedProgressCatchesUpWithoutAnotherProgressCallback() {
        val (activity, progress) = beginCapturedAboutDownload()
        val oldText = progress.currentText
        val parent = progress.view.parent as ViewGroup
        val index = parent.indexOfChild(progress.view)
        val params = progress.view.layoutParams
        compose.runOnIdle {
            parent.removeView(progress.view)
            assertFalse(progress.view.isAttachedToWindow)
            ReflectionHelpers.setField(activity, "updateProgress", 46)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "syncVisibleDownloadProgress")
            assertEquals("A detached label cannot be updated", oldText, progress.currentText)
            parent.addView(progress.view, index, params)
            assertTrue(progress.view.isAttachedToWindow)
        }
        // No further sync/worker callback: the actual attach event must schedule catch-up.
        val latest = activity.getString(R.string.update_downloading, 46)
        await { progress.currentText == latest }
        assertVisibleProgress(activity, progress, latest)
    }

    private fun staleBeforeProgressReattach(retire: () -> Unit) {
        val (activity, progress) = beginCapturedAboutDownload()
        val oldText = progress.currentText
        val parent = progress.view.parent as ViewGroup
        val index = parent.indexOfChild(progress.view)
        val params = progress.view.layoutParams
        val posts = CopyOnWriteArrayList<Pair<View, Runnable>>()
        activity.postAboutProgressSync = { view, task -> posts += view to task }
        compose.runOnIdle {
            parent.removeView(progress.view)
            ReflectionHelpers.setField(activity, "updateProgress", 57)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "syncVisibleDownloadProgress")
            assertEquals(oldText, progress.currentText)
            retire()
            parent.addView(progress.view, index, params)
        }
        await { posts.any { it.first === progress.view } }
        val attachTask = posts.single { it.first === progress.view }.second
        compose.runOnIdle { attachTask.run() }
        assertEquals("A real old attach callback must not refresh retired ownership", oldText, progress.currentText)
    }

    @Test fun reattachCannotReviveProgressAfterChannelRoundTrip() = staleBeforeProgressReattach {
        UpdateAvailability.setChannel(app, UpdateChannel.BETA)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
        UpdateAvailability.save(app, release)
    }

    @Test fun reattachCannotReviveProgressAfterAnotherAttemptStarts() {
        var replacement: UpdateDownloadAttempt.Token? = null
        try {
            staleBeforeProgressReattach { replacement = UpdateDownloadAttempt.begin() }
        } finally { replacement?.let(UpdateDownloadAttempt::invalidate) }
    }

    @Test fun queuedOldAttachCannotWriteAReplacementRow() {
        val (activity, oldProgress) = beginCapturedAboutDownload()
        val oldText = oldProgress.currentText
        val parent = oldProgress.view.parent as ViewGroup
        val index = parent.indexOfChild(oldProgress.view)
        val params = oldProgress.view.layoutParams
        val posts = CopyOnWriteArrayList<Pair<View, Runnable>>()
        activity.postAboutProgressSync = { view, task -> posts += view to task }
        lateinit var newProgress: A2uiDownloadProgressView
        compose.runOnIdle {
            parent.removeView(oldProgress.view)
            ReflectionHelpers.setField(activity, "updateProgress", 68)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "syncVisibleDownloadProgress")
            assertEquals(oldText, oldProgress.currentText)
            parent.addView(oldProgress.view, index, params) // Captures the real old attach callback.
            assertTrue(posts.any { it.first === oldProgress.view })
            ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
            newProgress = requireNotNull(progressControl(activity))
            assertEquals(activity.getString(R.string.update_downloading, 68), newProgress.currentText)
            assertNotSame(oldProgress, newProgress)
            ReflectionHelpers.setField(activity, "updateProgress", 79)
        }
        await { posts.any { it.first === newProgress.view } }
        val oldTask = posts.single { it.first === oldProgress.view }.second
        val newTask = posts.single { it.first === newProgress.view }.second
        compose.runOnIdle { oldTask.run() }
        assertEquals("The old detached label must not be rewritten", oldText, oldProgress.currentText)
        assertEquals("The old callback must not write the replacement label",
            activity.getString(R.string.update_downloading, 68), newProgress.currentText)
        compose.runOnIdle { newTask.run() }
        assertEquals("The current label catches up only through its own valid callback",
            activity.getString(R.string.update_downloading, 79), newProgress.currentText)
    }

    @Test fun realBackFinishingAboutRejectsLateProgress() {
        val (activity, progress) = beginCapturedAboutDownload()
        val original = progress.currentText
        // Uses the Activity's real system-back dispatcher, not a synthetic page value.
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        assertTrue("Phone About returns to the main host by finishing", activity.isFinishing)
        deliverProgress(activity, 79)
        assertEquals(original, progress.currentText)
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun downloadProgressGeometryIsReachableOnSmallScreen() = assertProgressGeometry(1f, false)

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun downloadProgressGeometryIsReachableAtLargeFont() = assertProgressGeometry(2f, false)

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "ar-w320dp-h240dp")
    fun downloadProgressGeometryIsReachableInRtlAtLargeFont() = assertProgressGeometry(2f, true)

    @Suppress("DEPRECATION")
    private fun assertProgressGeometry(fontScale: Float, rtl: Boolean) {
        val original = Configuration(app.resources.configuration)
        try {
            if (rtl) AppLocale.save(app, AppLocale.ARABIC)
            val config = Configuration(original).apply { this.fontScale = fontScale }
            app.resources.updateConfiguration(config, app.resources.displayMetrics)
            val (activity, progress) = beginCapturedAboutDownload()
            assertEquals(fontScale, activity.resources.configuration.fontScale, 0.01f)
            if (rtl) assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            val text = activity.getString(R.string.update_downloading_indeterminate)
            val node = compose.onNodeWithTag("about_download_progress", useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertEquals(text, layout.layoutInput.text.text)
            assertFalse("The entire localised progress message must be visible", layout.hasVisualOverflow)
            assertTrue(layout.size.width > 0 && layout.size.height > 0)
            assertTrue("Text must fit its actual viewport", layout.size.width <= progress.view.width)
            val reference = TiPlayNativeUi(activity).label(text)
            reference.measure(View.MeasureSpec.makeMeasureSpec(progress.view.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertTrue(reference.measuredHeight > 0)
            assertTrue("Progress must not clip compared with the previous native label",
                progress.view.height >= (reference.measuredHeight / 2))
            assertTrue("Progress must not use an unbounded height compared with the previous native label",
                progress.view.height <= reference.measuredHeight * 2 + 2)
            assertEquals("Use the same foreground as the previous native label", reference.currentTextColor,
                layout.layoutInput.style.color.toArgb())
            assertFalse(node.config.contains(SemanticsProperties.LiveRegion))
        } finally {
            app.resources.updateConfiguration(original, app.resources.displayMetrics)
        }
    }

    /** A fake Network returns only locally supplied connections; no request falls back to a socket. */
    @Implements(Network::class)
    class InMemoryUpdateNetwork : ShadowNetwork() {
        @Implementation fun openConnection(url: URL): URLConnection =
            requireNotNull(factory) { "Synthetic network is not configured" }.invoke(url)

        companion object {
            @Volatile var factory: ((URL) -> URLConnection)? = null
        }
    }

    private fun syntheticHttp(url: URL, source: InputStream, size: Long): HttpURLConnection =
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy(): Boolean = false
            override fun getResponseCode(): Int = HttpURLConnection.HTTP_OK
            override fun getContentLengthLong(): Long = size
            override fun getInputStream(): InputStream = source
        }

    @Test @Config(qualifiers = "en-w320dp-h240dp", shadows = [InMemoryUpdateNetwork::class])
    fun realWorkerShowsIncreasingSyntheticProgressWithoutRebuildingAbout() {
        val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val shadowConnectivity = shadowOf(connectivity)
        // Ensure select() has no path to any network other than our in-memory fake.
        shadowConnectivity.clearAllNetworks()
        val network = ShadowNetwork.newInstance(9371)
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowConnectivity.addNetwork(network, info)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowConnectivity.setNetworkCapabilities(network, capabilities)

        val afterFirst = CountDownLatch(1)
        val allowMore = CountDownLatch(1)
        val afterTenPercent = CountDownLatch(1)
        val allowFailure = CountDownLatch(1)
        val workerDone = CountDownLatch(1)
        val started = mutableListOf<Runnable>()
        var worker: Thread? = null
        val opened = CopyOnWriteArrayList<String>()
        val progressWrites = AtomicInteger()
        var progressWriteObserver: androidx.compose.runtime.snapshots.ObserverHandle? = null
        val body = object : InputStream() {
            private var readCount = 0
            override fun read(): Int = throw AssertionError("Expected buffered reads")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = when (readCount++) {
                0 -> { bytes[offset] = 1; 1 } // 0 percent
                1 -> {
                    afterFirst.countDown()
                    if (!allowMore.await(10, TimeUnit.SECONDS)) throw IOException("synthetic test timeout")
                    bytes[offset] = 2
                    1 // Still 0 percent; the user must not see a duplicate.
                }
                2 -> {
                    val count = minOf(length, 998)
                    java.util.Arrays.fill(bytes, offset, offset + count, 3.toByte())
                    count // 10 percent in total.
                }
                else -> {
                    afterTenPercent.countDown()
                    if (!allowFailure.await(10, TimeUnit.SECONDS)) throw IOException("synthetic test timeout")
                    // Intentionally stop mid-download after observing both updates.
                    // This test does not validate a successful APK or installation.
                    throw IOException("synthetic stop after observing progress")
                }
            }
        }
        InMemoryUpdateNetwork.factory = { url ->
            when (url.toString()) {
                release.checksumsUrl -> {
                    opened += "checksums"
                    val contents = byteArrayOf(1)
                    syntheticHttp(url, ByteArrayInputStream(contents), contents.size.toLong())
                }
                release.apkUrl -> {
                    opened += "apk"
                    syntheticHttp(url, body, 10_000L)
                }
                else -> throw IOException("Unexpected synthetic network request")
            }
        }
        try {
            UpdateAvailability.save(app, release)
            val activity = start(Probe())
            activity.updateDownloadWorker = { started += it }
            compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
            assertTrue("a foreground download requires the Activity window to have focus", activity.hasWindowFocus())
            await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("update_download_action").assertIsEnabled().performClick()
            await { started.size == 1 && stageName(activity) == "DOWNLOADING" }
            val progress = awaitProgress(activity, activity.getString(R.string.update_downloading_indeterminate))
            val originalRow = row(activity)
            val originalScroll = all(activity.window.decorView).filterIsInstance<ScrollView>().single()
            await { originalScroll.height > 0 && originalScroll.childCount == 1 && originalScroll.getChildAt(0).height > originalScroll.height }
            compose.runOnIdle {
                originalScroll.scrollTo(0, minOf(24, originalScroll.getChildAt(0).height - originalScroll.height))
                val state = ReflectionHelpers.getField<MutableState<String>>(progress, "currentText\$delegate")
                progressWriteObserver = Snapshot.registerGlobalWriteObserver { changed ->
                    if (changed === state) progressWrites.incrementAndGet()
                }
            }
            val originalY = originalScroll.scrollY
            assertTrue(originalY > 0)
            worker = Thread {
                try { started.single().run() } finally { workerDone.countDown() }
            }.apply { start() }
            assertTrue("The actual worker must finish its first read", afterFirst.await(5, TimeUnit.SECONDS))
            val zero = activity.getString(R.string.update_downloading, 0)
            assertVisibleProgress(activity, progress, zero)
            assertSame(originalScroll, all(activity.window.decorView).filterIsInstance<ScrollView>().single())
            assertSame(originalRow, row(activity))
            assertSame(progress, progressControl(activity))
            assertEquals(originalY, originalScroll.scrollY)
            val zeroWrites = progressWrites.get()
            assertEquals("The first progress must update its exact observed state once", 1, zeroWrites)
            allowMore.countDown()
            assertTrue("The actual worker must reach its next barrier", afterTenPercent.await(5, TimeUnit.SECONDS))
            val ten = activity.getString(R.string.update_downloading, 10)
            assertVisibleProgress(activity, progress, ten)
            assertSame(originalScroll, all(activity.window.decorView).filterIsInstance<ScrollView>().single())
            assertSame(originalRow, row(activity))
            assertSame(progress, progressControl(activity))
            assertEquals(originalY, originalScroll.scrollY)
            // Both UpdateProgressGate and the UI guard can filter duplicates; this
            // observation only establishes that the same percentage is not shown twice.
            assertEquals("The duplicate integer percentage must not write another visible state", zeroWrites + 1, progressWrites.get())
            assertEquals(listOf("checksums", "apk"), opened.toList())
            allowFailure.countDown()
            await { workerDone.count == 0L }
        } finally {
            progressWriteObserver?.dispose()
            allowMore.countDown()
            allowFailure.countDown()
            worker?.let {
                if (it.isAlive) it.interrupt()
                it.join(5_000)
            }
            shadowConnectivity.clearAllNetworks()
            ShadowConnectivityManager.reset()
            InMemoryUpdateNetwork.factory = null
        }
    }

    @Test fun activityRecreationDuringDownloadDoesNotReviveOldStaticSurface() {
        val probe = Probe()
        val first = start(probe)
        renderStage(first, "CHECKING")
        awaitText(first, first.getString(R.string.update_checking))
        ReflectionHelpers.setField(first, "updateProgress", 37)
        renderStage(first, "DOWNLOADING")
        awaitProgress(first, first.getString(R.string.update_downloading, 37))
        await { probe.exited.get() == 1 }
        val state = Bundle()
        compose.runOnIdle { requireNotNull(controller).saveInstanceState(state).pause().stop().destroy() }
        controller = newController(probe).create(state).start().resume().visible()
        val current = requireNotNull(controller).get()
        assertNotSame(first, current)
        assertEquals("IDLE", stageName(current)) // Download stage is not persisted by the existing Activity.
        assertEquals(0, compose.onAllNodes(hasTestTag("about_download_progress"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertNull(statusView(current, current.getString(R.string.update_checking)))
        renderStage(current, "VERIFYING")
        awaitText(current, current.getString(R.string.update_verifying))
        assertEquals(2, probe.processors.size)
        assertEquals(current.getString(R.string.update_verifying), data(probe, 1).value)
    }

    @Test fun pauseResumePreservesRenderedStatusAndStage() {
        val probe = Probe()
        val activity = start(probe)
        for ((index, pair) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying).withIndex()) {
            val (name, resource) = pair
            renderStage(activity, name)
            val original = awaitText(activity, activity.getString(resource))
            val originalNode = requireNotNull(statusSnapshot(activity, activity.getString(resource))).second
            await { probe.entered.get() == index + 1 && probe.exited.get() == index }
            compose.runOnIdle { requireNotNull(controller).pause().resume() }
            val current = awaitText(activity, activity.getString(resource))
            assertEquals(name, stageName(activity))
            assertSame("pause/resume does not replace an already rendered status", original, current)
            assertEquals(originalNode, requireNotNull(statusSnapshot(activity, activity.getString(resource))).second)
            assertEquals(index + 1, probe.processors.size)
            assertEquals(index, probe.exited.get())
            assertTrue(queuedChecks.isEmpty())
        }
    }

    @Test fun delayedOldConsumerStopsAfterDestroyAndCannotDisplayOnNewActivity() {
        val probe = DelayedFirstConsumerProbe()
        val firstController = newController(probe::create)
        controller = firstController.create().start().resume().visible()
        val oldActivity = firstController.get()
        try {
            renderStage(oldActivity, "CHECKING")
            // The consumer enters but is deliberately held before processing messages.
            await { probe.processors.size == 1 && probe.entered.get() == 1 &&
                probe.messages.any { it.first == 0 && it.second is A2uiUpdateDataModelMessage } }
            assertNull(statusView(oldActivity, oldActivity.getString(R.string.update_checking)))
            val oldProcessor = probe.processors[0]
            val oldData = probe.messages.filter { it.first == 0 }.map { it.second }
                .filterIsInstance<A2uiUpdateDataModelMessage>().first()
            val saved = Bundle()
            compose.runOnIdle { firstController.saveInstanceState(saved).pause().stop().destroy() }
            assertTrue(oldActivity.isDestroyed)
            assertEquals(0, probe.exited.get()) // held in the test's NonCancellable barrier
            val nextController = newController(probe::create)
            controller = nextController.create(saved).start().resume().visible()
            val current = nextController.get()
            assertNotSame(oldActivity, current)
            assertEquals("IDLE", stageName(current))
            renderStage(current, "VERIFYING")
            awaitText(current, current.getString(R.string.update_verifying))
            await { probe.processors.size == 2 && probe.entered.get() == 2 &&
                probe.messages.any { it.first == 1 && it.second is A2uiUpdateDataModelMessage } }
            val currentData = probe.messages.filter { it.first == 1 }.map { it.second }
                .filterIsInstance<A2uiUpdateDataModelMessage>().first()
            probe.releaseFirst.complete(Unit)
            await { probe.firstReleased.get() == 1 && probe.exited.get() == 1 }
            oldProcessor.processMessage(A2uiUpdateDataModelMessage(oldData.surfaceId, oldData.path, "synthetic late old status"))
            probe.processors[1].processMessage(A2uiUpdateDataModelMessage(currentData.surfaceId, currentData.path, "synthetic post-destroy barrier"))
            awaitText(current, "synthetic post-destroy barrier")
            assertNull(statusView(current, "synthetic late old status"))
            assertNull(statusView(current, current.getString(R.string.update_checking)))
            assertEquals("VERIFYING", stageName(current))
            assertTrue(queuedChecks.isEmpty())
        } finally { probe.releaseFirst.complete(Unit) }
    }

    @Test fun recreatedActivityStopsOldProcessorAndReadsNewActivityStage() {
        val probe = Probe()
        val activity = start(probe)
        renderStage(activity, "CHECKING")
        awaitText(activity, activity.getString(R.string.update_checking))
        await { probe.entered.get() == 1 && probe.messages.any { it.first == 0 && it.second is A2uiUpdateDataModelMessage } }
        val oldProcessor = probe.processors[0]
        val oldData = data(probe, 0)
        val saved = Bundle()
        compose.runOnIdle { requireNotNull(controller).saveInstanceState(saved).pause().stop().destroy() }
        await { probe.exited.get() == 1 }
        controller = newController(probe).create(saved).start().resume().visible()
        val current = requireNotNull(controller).get()
        assertNotSame(activity, current)
        assertEquals("IDLE", stageName(current)) // stage is Activity-owned and is not saved today
        renderStage(current, "VERIFYING")
        awaitText(current, current.getString(R.string.update_verifying))
        await { probe.entered.get() == 2 && probe.messages.any { it.first == 1 && it.second is A2uiUpdateDataModelMessage } }
        val currentData = data(probe, 1)
        oldProcessor.processMessage(A2uiUpdateDataModelMessage(oldData.surfaceId, oldData.path, "synthetic stale recreation"))
        probe.processors[1].processMessage(A2uiUpdateDataModelMessage(currentData.surfaceId, currentData.path, "synthetic recreation barrier"))
        awaitText(current, "synthetic recreation barrier")
        assertNull(statusView(current, "synthetic stale recreation"))
        assertEquals("VERIFYING", stageName(current))
    }

    private fun assertLocalizedPlainBody(language: String, expectedLanguage: String, expectedCountry: String? = null) {
        AppLocale.save(app, language)
        val probe = Probe()
        val activity = start(probe)
        val locale = activity.resources.configuration.locales[0]
        assertEquals(expectedLanguage, locale.language)
        if (expectedCountry != null) assertEquals(expectedCountry, locale.country)
        for ((stage, resource) in listOf("CHECKING" to R.string.update_checking, "VERIFYING" to R.string.update_verifying)) {
            renderStage(activity, stage)
            val text = activity.getString(resource)
            awaitText(activity, text)
            var node: SemanticsNode? = null
            compose.runOnIdle { node = statusNodes(requireNotNull(statusControl(activity)), text).single() }
            val statusNode = requireNotNull(node)
            assertFalse(statusNode.config.contains(SemanticsProperties.Heading))
            assertFalse(statusNode.config.contains(SemanticsProperties.LiveRegion))
            assertFalse(statusNode.config.contains(SemanticsActions.OnClick))
        }
    }
    @Test fun localizedEnglishUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.ENGLISH, "en")
    @Test fun localizedSimplifiedChineseUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.SIMPLIFIED_CHINESE, "zh", "CN")
    @Test fun localizedTraditionalChineseUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.TRADITIONAL_CHINESE, "zh", "TW")
    @Test fun localizedJapaneseUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.JAPANESE, "ja")
    @Test fun localizedArabicUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.ARABIC, "ar")
    @Test fun localizedSpanishUsesOrdinaryTextSemantics() = assertLocalizedPlainBody(AppLocale.SPANISH, "es")
    @Test fun localizedRussianHandlesIdenticalStageLabels() = assertLocalizedPlainBody(AppLocale.RUSSIAN, "ru")
    @Test fun localizedUkrainianHandlesIdenticalStageLabels() = assertLocalizedPlainBody(AppLocale.UKRAINIAN, "uk")
}
