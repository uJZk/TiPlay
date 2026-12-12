package com.shilapi.xcertplay

import android.app.Dialog
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

private fun belongsToActivity(dialog: Dialog, expected: ComponentActivity): Boolean {
    var context = dialog.context
    repeat(16) {
        if (context === expected) return true
        val base = (context as? ContextWrapper)?.baseContext ?: return false
        if (base === context) return false
        context = base
    }
    return false
}

/** Synthetic reports and an injected system-launch failure; no real log contents are read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiDiagnosticOriginShareIntegrationTest {
    class Host : ComponentActivity() {
        @Volatile var rejectChooser = false
        val chooserAttempts = AtomicInteger()
        val intentAtChooser = AtomicReference<Intent>()
        val originForChooser = AtomicReference<Dialog>()
        val sourceVisibleAtChooser = AtomicBoolean()
        val savedAtChooser = AtomicReference<Dialog>()
        var beforeRejectedChooser: (() -> Unit)? = null

        override fun startActivity(intent: Intent) {
            if (intent.action == Intent.ACTION_CHOOSER) {
                chooserAttempts.incrementAndGet()
                intentAtChooser.set(intent)
                val origin = originForChooser.get()
                sourceVisibleAtChooser.set(origin != null && origin.isShowing && belongsToActivity(origin, this))
                savedAtChooser.set(ShadowDialog.getShownDialogs().filter {
                    it is ComponentDialog && it.isShowing && it !== origin && belongsToActivity(it, this)
                }.singleOrNull())
                if (rejectChooser) {
                    val before = beforeRejectedChooser
                    beforeRejectedChooser = null
                    before?.invoke()
                    throw ActivityNotFoundException("synthetic")
                }
            }
            super.startActivity(intent)
        }
    }

    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    private lateinit var previousLevel: DiagnosticLogLevel
    private lateinit var controller: ActivityController<Host>
    private val activity get() = controller.get()
    private val logs = mutableListOf<DiagnosticLogDialog>()
    private val releases = mutableListOf<CountDownLatch>()
    private val saved = DiagnosticExportStore.SavedReport(
        Uri.parse("content://fixture.invalid/synthetic-report"), mimeType = "application/zip",
    )

    @Before fun setup() {
        previousMode = AirPlayPersistence.loadRunMode(app)
        previousLevel = AirPlayPersistence.loadDiagnosticLogLevel(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        controller = Robolectric.buildActivity(Host::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        compose.runOnUiThread {
            activity.setContentView(FrameLayout(activity))
            controller.windowFocusChanged(true)
            DiagnosticLogActions.hostResumed(activity)
        }
        await { activity.window.decorView.hasWindowFocus() }
    }

    @After fun cleanup() {
        try {
            releases.forEach { it.countDown() }
            await { !DiagnosticLogActions.busy }
            compose.runOnUiThread {
                logs.asReversed().forEach { it.close() }
            }
            if (!activity.isDestroyed) try {
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    compose.runOnUiThread { controller.resume() }
                }
                compose.runOnUiThread { DiagnosticLogActions.hostResumed(activity) }
                var pending = false
                compose.runOnUiThread { pending = DiagnosticLogActions.presentPending(activity) }
                if (pending) {
                    await {
                        ShadowDialog.getShownDialogs().any {
                            it.isShowing && belongsToActivity(it, activity) && (it is AlertDialog ||
                                (it is ComponentDialog && (count(it, "diagnostic-result-dialog") == 1 ||
                                    count(it, "diagnostic-error-dialog") == 1)))
                        }
                    }
                    val result = ShadowDialog.getShownDialogs().last {
                        it.isShowing && belongsToActivity(it, activity) && (it is AlertDialog ||
                            (it is ComponentDialog && (count(it, "diagnostic-result-dialog") == 1 ||
                                    count(it, "diagnostic-error-dialog") == 1)))
                    }
                    if (result is ComponentDialog) {
                        focus(result)
                        click(result, if (count(result, "diagnostic-error-dialog") == 1)
                            "diagnostic-error-close" else "diagnostic-result-close")
                    } else {
                        compose.runOnUiThread {
                            requireNotNull(result.window?.decorView?.findViewWithTag<Button>(R.string.close)).performClick()
                        }
                    }
                    await { !result.isShowing }
                }
            } finally {
                compose.runOnUiThread {
                    DiagnosticLogActions.hostPaused(activity)
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) controller.destroy()
                }
            }
        } finally {
            try {
                RawTraffic.clear()
                DiagnosticLogs.resetForTest()
            } finally {
                try {
                    if (::previousLevel.isInitialized) AirPlayPersistence.saveDiagnosticLogLevel(app, previousLevel)
                } finally {
                    if (::previousMode.isInitialized) AirPlayPersistence.saveRunMode(app, previousMode)
                }
            }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun inDialog(dialog: Dialog) = SemanticsMatcher("belongs to selected dialog") { node ->
        val decor = dialog.window?.decorView
        var current = node.root as? View
        var found = false
        while (current != null) {
            if (current === decor) { found = true; break }
            current = current.parent as? View
        }
        found
    }

    private fun count(dialog: Dialog, tag: String): Int = compose.onAllNodes(
        hasTestTag(tag) and inDialog(dialog), useUnmergedTree = true,
    ).fetchSemanticsNodes().size

    private fun focus(dialog: Dialog) {
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { dialog.isShowing && decor.hasWindowFocus() }
    }

    private fun click(dialog: Dialog, tag: String) {
        await { dialog.isShowing && count(dialog, tag) == 1 }
        val node = compose.onNode(hasTestTag(tag) and inDialog(dialog), useUnmergedTree = true)
        // The outcome dialog's close control is fixed outside its scrollable message.
        if (tag == "diagnostic-error-close") node.assertIsDisplayed().performClick()
        else node.performScrollTo().assertIsDisplayed().performClick()
    }

    private fun dialogWithTag(tag: String): Dialog {
        await { ShadowDialog.getShownDialogs().any { it is ComponentDialog && it.isShowing && count(it, tag) == 1 } }
        return ShadowDialog.getShownDialogs().last { it is ComponentDialog && it.isShowing && count(it, tag) == 1 }
    }

    private fun savedDialog() = dialogWithTag("diagnostic-result-dialog")

    private fun showLogs(
        level: DiagnosticLogLevel = DiagnosticLogLevel.STANDARD,
        entered: CountDownLatch? = null,
        release: CountDownLatch? = null,
        cleanupFailure: Boolean = false,
        failWithoutReport: Boolean = false,
        postReportFailure: Exception? = null,
        actionSeen: AtomicReference<DiagnosticLogAction> = AtomicReference(),
        operations: AtomicInteger = AtomicInteger(),
    ): Dialog {
        lateinit var log: DiagnosticLogDialog
        compose.runOnUiThread {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, level)
            log = DiagnosticLogDialog(activity, prepareShare = { action, callback ->
                actionSeen.set(action)
                DiagnosticLogActions.performTrackedForTest(activity, action, sharePrepared = callback) { _, _, checkpoint ->
                    operations.incrementAndGet()
                    entered?.countDown()
                    if (release != null) check(release.await(5, TimeUnit.SECONDS))
                    if (failWithoutReport) throw IOException("synthetic")
                    checkpoint(saved)
                    if (postReportFailure != null) throw postReportFailure
                    if (cleanupFailure) throw DiagnosticCleanupAfterExportFailed(saved, IOException("synthetic"))
                    saved
                }
            })
            logs += log
            log.show()
        }
        if (release != null) releases += release
        val source = dialogWithTag("diagnostic-log-dialog")
        focus(source)
        activity.originForChooser.set(source)
        return source
    }

    private fun feedbackBelow(source: Dialog, actionTag: String) {
        val feedbackTag = "$actionTag-feedback"
        await { source.isShowing && count(source, feedbackTag) == 1 }
        val button = compose.onNode(hasTestTag(actionTag) and inDialog(source), useUnmergedTree = true)
        val feedback = compose.onNode(hasTestTag(feedbackTag) and inDialog(source), useUnmergedTree = true)
        feedback.performScrollTo().assertIsDisplayed()
            .assertTextEquals(activity.getString(R.string.settings_logs_action_failed))
        val a = button.fetchSemanticsNode().boundsInWindow
        val b = feedback.fetchSemanticsNode().boundsInWindow
        assertTrue("failure must follow the actual source action", b.top >= a.bottom - 1f)
    }

    private fun assertChooser(intent: Intent) {
        assertEquals(Intent.ACTION_CHOOSER, intent.action)
        val send = requireNotNull(intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals(saved.mimeType, send.type)
        assertEquals(saved.uri, send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(saved.uri, send.clipData?.getItemAt(0)?.uri)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test(timeout = 25_000) fun failedSaveAndStopExportStayBelowTheirActionsUntilAcknowledged() {
        for ((level, actionTag) in listOf(
            DiagnosticLogLevel.STANDARD to "diagnostic-log-save",
            DiagnosticLogLevel.DEBUG to "diagnostic-log-stop-export",
        )) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val operations = AtomicInteger()
            val source = showLogs(level = level, entered = entered, release = release,
                failWithoutReport = true, operations = operations)
            try {
                click(source, actionTag)
                await { entered.count == 0L && DiagnosticLogActions.busy }
                compose.onNode(hasTestTag(actionTag) and inDialog(source), useUnmergedTree = true).assertIsNotEnabled()
                assertEquals("one accepted operation while busy", 1, operations.get())
                assertTrue("the source remains available", source.isShowing)
                release.countDown()
                feedbackBelow(source, actionTag)
                assertFalse("a failure must remain pending", DiagnosticLogActions.runWhenIdle {})
                click(source, "$actionTag-feedback-close")
                await { count(source, "$actionTag-feedback") == 0 && DiagnosticLogActions.runWhenIdle {} }
                assertTrue(source.isShowing)
                click(source, actionTag)
                await { operations.get() == 2 && count(source, "$actionTag-feedback") == 1 }
                assertFalse(DiagnosticLogActions.runWhenIdle {})
                click(source, "$actionTag-feedback-close")
                await { count(source, "$actionTag-feedback") == 0 && DiagnosticLogActions.runWhenIdle {} }
                compose.runOnUiThread { logs.last().close() }
                await { !source.isShowing }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 25_000) fun saveAndCleanupFailedStopExportRetireSourceBeforeSavedResult() {
        for ((level, actionTag, cleanupFailure) in listOf(
            Triple(DiagnosticLogLevel.STANDARD, "diagnostic-log-save", false),
            Triple(DiagnosticLogLevel.DEBUG, "diagnostic-log-stop-export", true),
        )) {
            val actions = AtomicReference<DiagnosticLogAction>()
            val operations = AtomicInteger()
            val source = showLogs(level = level, cleanupFailure = cleanupFailure,
                actionSeen = actions, operations = operations)
            click(source, actionTag)
            val result = savedDialog()
            assertFalse("the original source closes before the saved result", source.isShowing)
            assertTrue("the result belongs to the origin host", belongsToActivity(result, activity))
            assertEquals(if (cleanupFailure) DiagnosticLogAction.STOP_EXPORT else DiagnosticLogAction.SAVE, actions.get())
            assertEquals(1, operations.get())
            assertEquals("export does not launch a share chooser", 0, activity.chooserAttempts.get())
            compose.onNode(hasTestTag("diagnostic-result-path") and inDialog(result), useUnmergedTree = true)
                .assertTextEquals(saved.uri.toString())
            if (cleanupFailure) compose.onNode(hasText(activity.getString(R.string.settings_report_cleanup_failed)) and inDialog(result),
                useUnmergedTree = true).assertIsDisplayed()
            assertFalse("saved report remains pending before Close", DiagnosticLogActions.runWhenIdle {})
            focus(result)
            click(result, "diagnostic-result-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
        }
    }

    @Test(timeout = 25_000) fun checkpointedCancellationAndFailureRetireSourceBeforeSavedWarning() {
        for ((failure, warning) in listOf(
            CancellationException("synthetic cancellation") to R.string.settings_report_saved_cancelled,
            IOException("synthetic failure") to R.string.settings_report_saved_incomplete,
        )) {
            val operations = AtomicInteger()
            val source = showLogs(postReportFailure = failure, operations = operations)
            click(source, "diagnostic-log-save")
            val result = savedDialog()
            assertFalse("a saved checkpoint retires the source before its result", source.isShowing)
            assertTrue(belongsToActivity(result, activity))
            assertEquals(1, operations.get())
            assertEquals(0, activity.chooserAttempts.get())
            compose.onNode(hasText(activity.getString(warning)) and inDialog(result), useUnmergedTree = true)
                .assertIsDisplayed()
            compose.onNode(hasTestTag("diagnostic-result-path") and inDialog(result), useUnmergedTree = true)
                .assertTextEquals(saved.uri.toString())
            assertFalse("saved checkpoint remains pending until Close", DiagnosticLogActions.runWhenIdle {})
            focus(result)
            click(result, "diagnostic-result-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
        }
    }

    @Test(timeout = 25_000) fun closedSaveSourceStillRecoversSavedReport() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = showLogs(entered = entered, release = release)
        try {
            click(source, "diagnostic-log-save")
            await { entered.count == 0L && DiagnosticLogActions.busy }
            compose.runOnUiThread { logs.last().close() }
            await { !source.isShowing }
            release.countDown()
            val result = savedDialog()
            assertTrue(belongsToActivity(result, activity))
            assertFalse("the report is retained until explicit Close", DiagnosticLogActions.runWhenIdle {})
            assertEquals(0, activity.chooserAttempts.get())
            focus(result)
            click(result, "diagnostic-result-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
        } finally { release.countDown() }
    }

    @Test(timeout = 25_000) fun failedStopExportMovesToNewHostWithoutConsumingTheOutcome() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val operations = AtomicInteger()
        val source = showLogs(level = DiagnosticLogLevel.DEBUG, entered = entered, release = release,
            failWithoutReport = true, operations = operations)
        var next: ActivityController<Host>? = null
        var paused = false
        try {
            click(source, "diagnostic-log-stop-export")
            await { entered.count == 0L && DiagnosticLogActions.busy }
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(activity); controller.pause() }
            paused = true
            next = Robolectric.buildActivity(Host::class.java)
            val other = requireNotNull(next).get()
            other.setTheme(R.style.Theme_TiPlayNative)
            requireNotNull(next).setup().visible()
            compose.runOnUiThread {
                other.setContentView(FrameLayout(other))
                requireNotNull(next).windowFocusChanged(true)
                DiagnosticLogActions.hostResumed(other)
            }
            release.countDown()
            await { ShadowDialog.getShownDialogs().any { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                belongsToActivity(dialog, other) && count(dialog, "diagnostic-error-dialog") == 1 } }
            val result = ShadowDialog.getShownDialogs().last { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                belongsToActivity(dialog, other) && count(dialog, "diagnostic-error-dialog") == 1 }
            assertFalse("recovery must not acknowledge the error", DiagnosticLogActions.runWhenIdle {})
            compose.onNode(hasTestTag("diagnostic-error-message") and inDialog(result), useUnmergedTree = true)
                .assertTextEquals(other.getString(R.string.settings_logs_action_failed))
            focus(result)
            click(result, "diagnostic-error-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
            assertTrue("the original source remains available", source.isShowing)
            compose.runOnUiThread {
                DiagnosticLogActions.hostPaused(other)
                requireNotNull(next).pause().stop().destroy()
                controller.resume()
                DiagnosticLogActions.hostResumed(activity)
            }
            next = null
            paused = false
            focus(source)
            click(source, "diagnostic-log-stop-export")
            await { operations.get() == 2 && count(source, "diagnostic-log-stop-export-feedback") == 1 }
            assertFalse("the new failure remains pending", DiagnosticLogActions.runWhenIdle {})
            click(source, "diagnostic-log-stop-export-feedback-close")
            await { DiagnosticLogActions.runWhenIdle {} }
        } finally {
            release.countDown()
            next?.let { host -> compose.runOnUiThread { DiagnosticLogActions.hostPaused(host.get()); host.pause().stop().destroy() } }
            if (paused) compose.runOnUiThread { controller.resume(); DiagnosticLogActions.hostResumed(activity) }
        }
    }

    private fun anotherHostBusyShowsActionLocalFeedback(
        level: DiagnosticLogLevel,
        actionTag: String,
        recordStage: (String) -> Unit = {},
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sourceOperations = AtomicInteger()
        val receivingAttempts = AtomicInteger()
        val receivingOperations = AtomicInteger()
        recordStage("open-source")
        val source = showLogs(level = level, entered = entered, release = release, operations = sourceOperations)
        recordStage("create-receiver")
        val next = Robolectric.buildActivity(Host::class.java)
        val other = next.get()
        other.setTheme(R.style.Theme_TiPlayNative)
        next.setup().visible()
        var receivingLog: DiagnosticLogDialog? = null
        fun dialogsSnapshot(): List<Dialog> {
            var snapshot: List<Dialog> = emptyList()
            compose.runOnUiThread { snapshot = ShadowDialog.getShownDialogs().toList() }
            return snapshot
        }
        try {
            recordStage("show-receiver")
            compose.runOnUiThread {
                other.setContentView(FrameLayout(other))
                next.windowFocusChanged(true)
                DiagnosticLogActions.hostResumed(other)
                receivingLog = DiagnosticLogDialog(other, prepareShare = { action, callback ->
                    receivingAttempts.incrementAndGet()
                    DiagnosticLogActions.performTrackedForTest(other, action, sharePrepared = callback) { _, _, checkpoint ->
                        receivingOperations.incrementAndGet()
                        checkpoint(saved)
                        saved
                    }
                })
                requireNotNull(receivingLog).show()
            }
            recordStage("wait-receiver")
            await { dialogsSnapshot().any { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                belongsToActivity(dialog, other) && count(dialog, "diagnostic-log-dialog") == 1 } }
            val receiving = dialogsSnapshot().last { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                belongsToActivity(dialog, other) && count(dialog, "diagnostic-log-dialog") == 1 }
            assertTrue("source host is resumed", activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            assertTrue("receiving host is resumed", other.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            recordStage("start-source-action")
            focus(source)
            click(source, if (level == DiagnosticLogLevel.DEBUG) "diagnostic-log-stop-export" else "diagnostic-log-save")
            recordStage("wait-source-busy")
            await { entered.count == 0L && DiagnosticLogActions.busy }
            val toastCount = ShadowToast.shownToastCount()
            recordStage("start-receiver-action")
            focus(receiving)
            click(receiving, actionTag)
            val feedbackTag = "$actionTag-feedback"
            recordStage("wait-receiver-feedback")
            await { count(receiving, feedbackTag) == 1 }
            val trigger = compose.onNode(hasTestTag(actionTag) and inDialog(receiving), useUnmergedTree = true)
            val feedback = compose.onNode(hasTestTag(feedbackTag) and inDialog(receiving), useUnmergedTree = true)
            feedback.performScrollTo().assertIsDisplayed()
                .assertTextEquals(other.getString(R.string.settings_capture_clear_retained_busy))
            assertTrue("busy feedback follows the actual action", feedback.fetchSemanticsNode().boundsInWindow.top >=
                trigger.fetchSemanticsNode().boundsInWindow.bottom - 1f)
            assertTrue(receiving.isShowing)
            assertEquals(1, sourceOperations.get())
            assertEquals("a busy rejection must not start the second worker", 0, receivingOperations.get())
            assertEquals(toastCount, ShadowToast.shownToastCount())
            assertFalse("the first operation must remain busy", DiagnosticLogActions.runWhenIdle {})
            recordStage("wait-first-result")
            release.countDown()
            await { dialogsSnapshot().any { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                dialog !== source && belongsToActivity(dialog, activity) } }
            val firstResult = dialogsSnapshot().last { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                dialog !== source && belongsToActivity(dialog, activity) }
            await { count(firstResult, "diagnostic-result-dialog") == 1 }
            assertFalse("the busy rejection must not acknowledge the first result", DiagnosticLogActions.runWhenIdle {})
            recordStage("acknowledge-first-result")
            focus(firstResult)
            click(firstResult, "diagnostic-result-close")
            await { !firstResult.isShowing && DiagnosticLogActions.runWhenIdle {} }
            compose.runOnUiThread { DiagnosticLogActions.hostResumed(other) }
            val attemptsBeforeRetry = receivingAttempts.get()
            recordStage("retry-receiver-action")
            focus(receiving)
            click(receiving, actionTag)
            await { receivingAttempts.get() == attemptsBeforeRetry + 1 && receivingOperations.get() == 1 }
            recordStage("wait-retry-result")
            await { dialogsSnapshot().any { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                dialog !== receiving && belongsToActivity(dialog, other) } }
            val secondResult = dialogsSnapshot().last { dialog -> dialog is ComponentDialog && dialog.isShowing &&
                dialog !== receiving && belongsToActivity(dialog, other) }
            await { count(secondResult, "diagnostic-result-dialog") == 1 }
            assertFalse("the retry result remains pending", DiagnosticLogActions.runWhenIdle {})
            recordStage("acknowledge-retry-result")
            focus(secondResult)
            click(secondResult, "diagnostic-result-close")
            await { !secondResult.isShowing && DiagnosticLogActions.runWhenIdle {} }
        } finally {
            release.countDown()
            try {
                await { !DiagnosticLogActions.busy }
            } finally {
                try {
                    compose.runOnUiThread { receivingLog?.close() }
                } finally {
                    try {
                        compose.runOnUiThread { DiagnosticLogActions.hostPaused(other); next.pause().stop().destroy() }
                    } finally {
                        compose.runOnUiThread { DiagnosticLogActions.hostResumed(activity) }
                    }
                }
            }
        }
    }

    @Test(timeout = 25_000) fun busyFromAnotherHostAppearsBelowSave() =
        anotherHostBusyShowsActionLocalFeedback(DiagnosticLogLevel.STANDARD, "diagnostic-log-save")

    @Test(timeout = 25_000) fun busyFromAnotherHostAppearsBelowShare() =
        anotherHostBusyShowsActionLocalFeedback(DiagnosticLogLevel.STANDARD, "diagnostic-log-share")

    @Test(timeout = 25_000) fun busyFromAnotherHostAppearsBelowStopExport() {
        var stage = "before-test"
        try {
            anotherHostBusyShowsActionLocalFeedback(DiagnosticLogLevel.DEBUG, "diagnostic-log-stop-export") {
                stage = it
            }
        } catch (failure: OutOfMemoryError) {
            // Best effort only: no diagnostic failure may replace the original OOM.
            try {
                System.err.print("diagnostic-stop-export-oom-stage: ")
                System.err.println(stage)
            } catch (_: Throwable) {
                // The heap may already be exhausted.
            }
            throw failure
        }
    }

    @Test(timeout = 25_000) fun busyFromAnotherHostAppearsBelowStopShare() =
        anotherHostBusyShowsActionLocalFeedback(DiagnosticLogLevel.DEBUG, "diagnostic-log-stop-share")

    @Test(timeout = 25_000) fun rejectedPreparationShowsBusyBelowItsActionAndCanBeRetried() {
        val attempts = AtomicInteger()
        lateinit var log: DiagnosticLogDialog
        compose.runOnUiThread {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            log = DiagnosticLogDialog(activity, prepareShare = { _, _ -> attempts.incrementAndGet(); false })
            logs += log
            log.show()
        }
        val source = dialogWithTag("diagnostic-log-dialog")
        focus(source)
        val toastCount = ShadowToast.shownToastCount()
        repeat(2) { index ->
            click(source, "diagnostic-log-save")
            await { attempts.get() == index + 1 && count(source, "diagnostic-log-save-feedback") == 1 }
            val feedback = compose.onNode(hasTestTag("diagnostic-log-save-feedback") and inDialog(source), useUnmergedTree = true)
            feedback.performScrollTo().assertIsDisplayed()
                .assertTextEquals(activity.getString(R.string.settings_capture_clear_retained_busy))
            val trigger = compose.onNode(hasTestTag("diagnostic-log-save") and inDialog(source), useUnmergedTree = true)
            assertTrue(feedback.fetchSemanticsNode().boundsInWindow.top >= trigger.fetchSemanticsNode().boundsInWindow.bottom - 1f)
            assertTrue("a rejected admission has no outcome to acknowledge", DiagnosticLogActions.runWhenIdle {})
            assertEquals(toastCount, ShadowToast.shownToastCount())
            assertTrue(source.isShowing)
        }
    }

    @Test(timeout = 25_000) fun failedShareWithoutReportStaysBelowSourceUntilAcknowledged() {
        for ((level, actionTag) in listOf(
            DiagnosticLogLevel.STANDARD to "diagnostic-log-share",
            DiagnosticLogLevel.DEBUG to "diagnostic-log-stop-share",
        )) {
            val operations = AtomicInteger()
            val toastCount = ShadowToast.shownToastCount()
            val source = showLogs(level = level, failWithoutReport = true, operations = operations)
            click(source, actionTag)
            feedbackBelow(source, actionTag)
            assertEquals(1, operations.get())
            assertEquals("no chooser starts without a saved report", 0, activity.chooserAttempts.get())
            assertEquals("the visible source owns the error, not a Toast", toastCount, ShadowToast.shownToastCount())
            assertFalse("unacknowledged error must retain the outcome", DiagnosticLogActions.runWhenIdle {})
            assertTrue("source remains visible until the user acts", source.isShowing)
            click(source, "$actionTag-feedback-close")
            await { count(source, "$actionTag-feedback") == 0 && DiagnosticLogActions.runWhenIdle {} }
            assertTrue("acknowledging the error must not close its source", source.isShowing)
            compose.runOnUiThread { logs.last().close() }
            await { !source.isShowing }
        }
    }

    @Test(timeout = 25_000) fun alreadyShownInlineFailureMovesWithoutClosingSourceWindow() {
        val source = showLogs(failWithoutReport = true)
        click(source, "diagnostic-log-share")
        feedbackBelow(source, "diagnostic-log-share")
        assertFalse(DiagnosticLogActions.runWhenIdle {})
        val next = Robolectric.buildActivity(Host::class.java)
        next.get().setTheme(R.style.Theme_TiPlayNative)
        next.setup().visible()
        try {
            compose.runOnUiThread {
                next.get().setContentView(FrameLayout(next.get()))
                next.windowFocusChanged(true)
                DiagnosticLogActions.hostResumed(next.get())
                // Host code notifies the coordinator before super.onPause().
                DiagnosticLogActions.hostPaused(activity)
                controller.pause()
            }
            await { ShadowDialog.getShownDialogs().any { dialog -> dialog.isShowing && belongsToActivity(dialog, next.get()) &&
                dialog is ComponentDialog && count(dialog, "diagnostic-error-dialog") == 1 } }
            val result = ShadowDialog.getShownDialogs().last { dialog -> dialog.isShowing && belongsToActivity(dialog, next.get()) &&
                dialog is ComponentDialog && count(dialog, "diagnostic-error-dialog") == 1 }
            assertTrue("handoff must leave the source window open", source.isShowing)
            assertEquals("the old inline message must be retired", 0, count(source, "diagnostic-log-share-feedback"))
            assertFalse("handoff must not acknowledge the error", DiagnosticLogActions.runWhenIdle {})
            compose.onNode(hasTestTag("diagnostic-error-message") and inDialog(result), useUnmergedTree = true)
                .assertTextEquals(next.get().getString(R.string.settings_logs_action_failed))
            focus(result)
            click(result, "diagnostic-error-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
        } finally {
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(next.get()); next.pause().stop().destroy() }
            compose.runOnUiThread { controller.resume(); DiagnosticLogActions.hostResumed(activity) }
        }
    }

    @Test(timeout = 25_000) fun failedShareWithoutReportMovesToResumedHostWithoutAcknowledgement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = showLogs(entered = entered, release = release, failWithoutReport = true)
        click(source, "diagnostic-log-share")
        await { entered.count == 0L }
        compose.runOnUiThread { DiagnosticLogActions.hostPaused(activity); controller.pause() }
        val next = Robolectric.buildActivity(Host::class.java)
        next.get().setTheme(R.style.Theme_TiPlayNative)
        next.setup().visible()
        try {
            compose.runOnUiThread {
                next.get().setContentView(FrameLayout(next.get()))
                next.windowFocusChanged(true)
                DiagnosticLogActions.hostResumed(next.get())
            }
            release.countDown()
            await { !DiagnosticLogActions.busy }
            await { ShadowDialog.getShownDialogs().any { dialog -> dialog.isShowing && belongsToActivity(dialog, next.get()) &&
                (dialog is ComponentDialog && count(dialog, "diagnostic-error-dialog") == 1) } }
            val result = ShadowDialog.getShownDialogs().last { dialog -> dialog.isShowing && belongsToActivity(dialog, next.get()) &&
                (dialog is ComponentDialog && count(dialog, "diagnostic-error-dialog") == 1) }
            assertFalse("the old host must not consume the retained error", DiagnosticLogActions.runWhenIdle {})
            assertEquals("an error without a report cannot start a chooser", 0, activity.chooserAttempts.get())
            assertEquals(0, next.get().chooserAttempts.get())
            compose.onNode(hasTestTag("diagnostic-error-message") and inDialog(result), useUnmergedTree = true)
                .assertTextEquals(next.get().getString(R.string.settings_logs_action_failed))
            focus(result)
            click(result, "diagnostic-error-close")
            await { !result.isShowing && DiagnosticLogActions.runWhenIdle {} }
        } finally {
            release.countDown()
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(next.get()); next.pause().stop().destroy() }
            compose.runOnUiThread { controller.resume(); DiagnosticLogActions.hostResumed(activity) }
        }
    }


    @Test(timeout = 25_000) fun failedAutomaticShareStaysBelowOriginAndRetryUsesSameSavedReport() {
        val actions = AtomicReference<DiagnosticLogAction>()
        val operations = AtomicInteger()
        val toastCount = ShadowToast.shownToastCount()
        val source = showLogs(actionSeen = actions, operations = operations)
        compose.runOnUiThread { activity.rejectChooser = true }
        click(source, "diagnostic-log-share")
        await { activity.chooserAttempts.get() == 1 }
        await { ShadowDialog.getShownDialogs().none { it is ComponentDialog && it !== source && it.isShowing } }
        assertTrue("source must be visible after failed chooser", requireNotNull(source.window).decorView.isShown)
        feedbackBelow(source, "diagnostic-log-share")
        assertEquals(DiagnosticLogAction.SHARE, actions.get())
        assertEquals(1, operations.get())
        assertTrue("actual source must remain visible before chooser", activity.sourceVisibleAtChooser.get())
        val resultAtLaunch = requireNotNull(activity.savedAtChooser.get())
        assertTrue("saved dialog must belong to source host", belongsToActivity(resultAtLaunch, activity))
        assertFalse("failed chooser must release the saved dialog", resultAtLaunch.isShowing)
        assertChooser(requireNotNull(activity.intentAtChooser.get()))
        assertEquals(toastCount, ShadowToast.shownToastCount())
        var replaced = false
        compose.runOnUiThread { replaced = DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.SAVE) { _, _ -> null } }
        assertFalse("failed share must not acknowledge or overwrite saved result", replaced)
        focus(source)
        click(source, "diagnostic-log-share")
        await { activity.chooserAttempts.get() == 2 }
        feedbackBelow(source, "diagnostic-log-share")
        assertEquals("repeated failure must stay local to the action", toastCount, ShadowToast.shownToastCount())
        assertEquals("retry must reuse the saved report", 1, operations.get())
        compose.runOnUiThread { activity.rejectChooser = false }
        focus(source)
        click(source, "diagnostic-log-share")
        await { activity.chooserAttempts.get() == 3 }
        assertEquals("retry must reuse the saved report", 1, operations.get())
        assertChooser(requireNotNull(activity.intentAtChooser.get()))
    }

    @Test(timeout = 25_000) fun successfulAutomaticShareRetainsOriginalOrderingAndGrant() {
        val source = showLogs()
        click(source, "diagnostic-log-share")
        await { activity.chooserAttempts.get() == 1 }
        assertTrue("actual source must remain visible before chooser", activity.sourceVisibleAtChooser.get())
        assertChooser(requireNotNull(activity.intentAtChooser.get()))
        val result = savedDialog()
        assertSame("actual saved dialog must already be displayed before chooser", result, activity.savedAtChooser.get())
        assertTrue("saved dialog must belong to source host", belongsToActivity(result, activity))
        focus(result)
        click(result, "diagnostic-result-close")
        await { !result.isShowing }
        assertEquals(1, activity.chooserAttempts.get())
    }

    @Test(timeout = 25_000) fun sourceClosedDuringRejectedLaunchKeepsPageErrorAndRetryClearsIt() {
        val operations = AtomicInteger()
        val source = showLogs(operations = operations)
        compose.runOnUiThread {
            activity.rejectChooser = true
            activity.beforeRejectedChooser = { logs.last().close() }
        }
        click(source, "diagnostic-log-share")
        await { activity.chooserAttempts.get() == 1 && !source.isShowing }
        val result = savedDialog()
        val pageError = "diagnostic-result-page-failure"
        await { count(result, pageError) == 1 }
        compose.onNode(hasTestTag(pageError) and inDialog(result), useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(activity.getString(R.string.settings_logs_action_failed))
        val notice = compose.onNode(hasTestTag(pageError) and inDialog(result), useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val title = compose.onNode(hasText(activity.getString(R.string.diagnostic_report_saved)) and inDialog(result), useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val reportPath = compose.onNode(hasTestTag("diagnostic-result-path") and inDialog(result), useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        assertTrue("page-wide fallback must precede the result title", notice.bottom <= title.top + 1f)
        assertTrue("page-wide fallback must precede the report content", notice.bottom <= reportPath.top + 1f)
        var replaced = false
        compose.runOnUiThread { replaced = DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.SAVE) { _, _ -> null } }
        assertFalse("failed launch must not acknowledge the retained report", replaced)
        compose.runOnUiThread { activity.rejectChooser = false }
        focus(result)
        click(result, "diagnostic-result-share")
        await { activity.chooserAttempts.get() == 2 && count(result, pageError) == 0 }
        assertEquals("retry must reuse the saved report", 1, operations.get())
        assertChooser(requireNotNull(activity.intentAtChooser.get()))
        focus(result)
        click(result, "diagnostic-result-close")
        await { !result.isShowing }
    }

    @Test(timeout = 25_000) fun closingSourceBeforeSaveNeverAutoSharesAndResultRemainsRecoverable() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = showLogs(entered = entered, release = release)
        click(source, "diagnostic-log-share")
        await { entered.count == 0L }
        compose.runOnUiThread { logs.last().close() }
        release.countDown()
        await { !DiagnosticLogActions.busy }
        assertEquals(0, activity.chooserAttempts.get())
        var pending = false
        compose.runOnUiThread { pending = DiagnosticLogActions.presentPending(activity) }
        assertTrue("closing source must release, not acknowledge, saved outcome", pending)
        val result = savedDialog()
        assertEquals(0, activity.chooserAttempts.get())
        focus(result)
        click(result, "diagnostic-result-close")
        await { !result.isShowing }
    }

    @Test(timeout = 25_000) fun pausedSourceDoesNotAutoShareAndNewHostCanRecover() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = showLogs(entered = entered, release = release)
        click(source, "diagnostic-log-share")
        await { entered.count == 0L }
        compose.runOnUiThread { DiagnosticLogActions.hostPaused(activity); controller.pause() }
        release.countDown()
        await { !DiagnosticLogActions.busy }
        assertEquals(0, activity.chooserAttempts.get())
        val next = Robolectric.buildActivity(Host::class.java)
        next.get().setTheme(R.style.Theme_TiPlayNative)
        next.setup().visible()
        try {
            compose.runOnUiThread {
                next.get().setContentView(FrameLayout(next.get()))
                next.windowFocusChanged(true)
                DiagnosticLogActions.hostResumed(next.get())
            }
            val result = savedDialog()
            assertTrue("saved result must belong to the resumed host", belongsToActivity(result, next.get()))
            assertFalse("saved result must not remain owned by the paused host", belongsToActivity(result, activity))
            assertEquals(0, activity.chooserAttempts.get())
            assertEquals(0, next.get().chooserAttempts.get())
            focus(result)
            click(result, "diagnostic-result-close")
            await { !result.isShowing }
        } finally {
            compose.runOnUiThread { DiagnosticLogActions.hostPaused(next.get()); next.pause().stop().destroy() }
        }
    }

    @Test(timeout = 25_000) fun stopShareCleanupFailureRetainsReportAndShowsLaunchFailureUnderStopShare() {
        val operations = AtomicInteger()
        val actions = AtomicReference<DiagnosticLogAction>()
        val source = showLogs(DiagnosticLogLevel.DEBUG, cleanupFailure = true, actionSeen = actions, operations = operations)
        val toastCount = ShadowToast.shownToastCount()
        compose.runOnUiThread { activity.rejectChooser = true }
        click(source, "diagnostic-log-stop-share")
        await { activity.chooserAttempts.get() == 1 }
        await { ShadowDialog.getShownDialogs().none { it is ComponentDialog && it !== source && it.isShowing } }
        assertTrue("source must be visible after failed chooser", requireNotNull(source.window).decorView.isShown)
        feedbackBelow(source, "diagnostic-log-stop-share")
        val trigger = compose.onNode(hasTestTag("diagnostic-log-stop-share") and inDialog(source), useUnmergedTree = true)
        val warning = compose.onNode(hasTestTag("diagnostic-log-stop-share-cleanup-warning") and inDialog(source), useUnmergedTree = true)
        val launchFailure = compose.onNode(hasTestTag("diagnostic-log-stop-share-feedback") and inDialog(source), useUnmergedTree = true)
        warning.performScrollTo().assertIsDisplayed()
            .assertTextEquals(activity.getString(R.string.settings_report_cleanup_failed))
        assertTrue("cleanup warning must follow its trigger", warning.fetchSemanticsNode().boundsInWindow.top >= trigger.fetchSemanticsNode().boundsInWindow.bottom - 1f)
        assertTrue("launch failure must not overwrite the cleanup warning", launchFailure.fetchSemanticsNode().boundsInWindow.top >= warning.fetchSemanticsNode().boundsInWindow.bottom - 1f)
        assertEquals(DiagnosticLogAction.STOP_SHARE, actions.get())
        assertEquals(1, operations.get())
        assertEquals(toastCount, ShadowToast.shownToastCount())
        assertTrue("cleanup failure must not silently discard active capture", RawTraffic.enabled)
        var replaced = false
        compose.runOnUiThread { replaced = DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.SAVE) { _, _ -> null } }
        assertFalse("cleanup-failed report remains pending", replaced)
        compose.runOnUiThread { activity.rejectChooser = false }
        focus(source)
        click(source, "diagnostic-log-stop-share")
        await { activity.chooserAttempts.get() == 2 }
        assertEquals(1, operations.get())
        assertChooser(requireNotNull(activity.intentAtChooser.get()))
    }
}
