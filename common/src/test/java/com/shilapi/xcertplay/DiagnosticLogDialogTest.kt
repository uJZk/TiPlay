package com.shilapi.xcertplay

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Tests use an actual ComponentDialog and SDK semantics with a simulated window focus. */
internal class DiagnosticLogComposeProbe(private val compose: ComposeTestRule) {
    private val saved = DiagnosticSavedComposeProbe(compose)
    private var current: Dialog? = null
    private fun inCurrentDialog() = SemanticsMatcher("belongs to current diagnostic dialog") { node ->
        val decor = current?.window?.decorView
        var view = node.root as? View
        var found = false
        while (view != null) {
            if (view === decor) { found = true; break }
            view = view.parent as? View
        }
        found
    }
    private fun tag(action: String) = hasTestTag("diagnostic-log-$action") and inCurrentDialog()
    fun startHost() = saved.startHost()
    fun close(logs: DiagnosticLogDialog) = compose.runOnUiThread { logs.close() }
    fun await(condition: () -> Boolean) = saved.await(condition)
    fun show(logs: DiagnosticLogDialog): Dialog {
        compose.runOnUiThread { logs.show() }
        await { ShadowDialog.getShownDialogs().any { it is ComponentDialog && it.isShowing } }
        val dialog = ShadowDialog.getShownDialogs().last { it is ComponentDialog && it.isShowing }
        attach(dialog)
        return dialog
    }
    fun attach(dialog: Dialog) {
        current = dialog
        val decor = requireNotNull(dialog.window).decorView
        val attached = AtomicBoolean()
        await {
            compose.runOnUiThread {
                attached.set(dialog.isShowing && decor.isAttachedToWindow &&
                    ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl") != null)
            }
            attached.get()
        }
        saved.focus(dialog)
        await { dialog.isShowing && count("dialog") == 1 }
    }
    fun count(action: String) = compose.onAllNodes(tag(action), useUnmergedTree = true).fetchSemanticsNodes().size
    fun textCount(value: String) = compose.onAllNodes(hasText(value) and inCurrentDialog(), useUnmergedTree = true).fetchSemanticsNodes().size
    fun click(action: String) {
        await { count(action) == 1 }
        compose.onNode(tag(action), useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
    }
    fun node(action: String): SemanticsNode = compose.onNode(tag(action), useUnmergedTree = true).fetchSemanticsNode()
    fun assertDisabled(action: String) = compose.onNode(tag(action), useUnmergedTree = true).assertIsNotEnabled()
    fun textNode(value: String): SemanticsNode = compose.onNode(hasText(value) and inCurrentDialog(), useUnmergedTree = true).fetchSemanticsNode()
    fun scrollTo(action: String) = compose.onNode(tag(action), useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    fun assertText(value: String) {
        await { textCount(value) == 1 }
        compose.onNode(hasText(value) and inCurrentDialog(), useUnmergedTree = true).assertExists()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticLogDialogTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val probe by lazy { DiagnosticLogComposeProbe(compose) }
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    @Before fun usePhoneMode() {
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
    }
    @After fun restoreMode() { AirPlayPersistence.saveRunMode(app, previousMode) }

    @Test fun ordinaryDialogOffersSaveShareAndCloseWithoutStartingCapture() {
        val controller = probe.startHost()
        val activity = controller.get()
        val actions = mutableListOf<DiagnosticLogAction>()
        val logs = DiagnosticLogDialog(activity, prepareShare = { action, _ -> actions.add(action) })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            probe.show(logs)
            assertEquals(0, probe.textCount(activity.getString(R.string.settings_debug_mode_description)))
            val names = listOf("clear", "save", "share", "close")
            val labels = listOf(activity.getString(R.string.settings_capture_clear_retained), "保存", "分享", "关闭")
            names.zip(labels).forEach { (tag, label) -> assertEquals(1, probe.count(tag)); probe.assertText(label) }
            val ys = names.map { probe.node(it).positionInWindow.y }
            assertTrue("controls retain order", ys.zipWithNext().all { it.first < it.second })
            probe.click("save")
            probe.await { actions.size == 1 }
            assertEquals(listOf(DiagnosticLogAction.SAVE), actions)
            assertFalse(RawTraffic.enabled)
        } finally { probe.close(logs); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy() }
    }

    @Test fun debugDialogClosesWithoutDiscardingTheCapture() {
        val controller = probe.startHost()
        val activity = controller.get()
        val actions = mutableListOf<DiagnosticLogAction>()
        val logs = DiagnosticLogDialog(activity, perform = { actions.add(it) },
            prepareShare = { action, _ -> actions.add(action) })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            var dialog = probe.show(logs)
            probe.assertText(activity.getString(R.string.settings_debug_mode_description))
            for (tag in listOf("stop-export", "stop-share", "close")) assertEquals(1, probe.count(tag))
            for (label in listOf("结束并导出", "结束并分享", "关闭")) probe.assertText(label)
            probe.click("close")
            probe.await { !dialog.isShowing }
            assertTrue(RawTraffic.enabled)
            assertTrue(actions.isEmpty())
            assertFalse(DiagnosticLogDialog.claimRestartPrompt())
            for ((tag, action) in listOf("stop-export" to DiagnosticLogAction.STOP_EXPORT,
                "stop-share" to DiagnosticLogAction.STOP_SHARE)) {
                dialog = probe.show(logs)
                probe.click(tag)
                probe.await { actions.lastOrNull() == action }
                assertEquals(action, actions.last())
                if (dialog.isShowing) compose.runOnUiThread { dialog.dismiss() }
            }
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Test fun sharingKeepsDialogAndReusesTheSameReport() {
        val controller = probe.startHost()
        val activity = controller.get()
        var preparations = 0
        var completed: ((Result<DiagnosticExportStore.SavedReport?>) -> Unit)? = null
        val shared = mutableListOf<DiagnosticExportStore.SavedReport>()
        val logs = DiagnosticLogDialog(activity,
            prepareShare = { action, callback -> assertEquals(DiagnosticLogAction.STOP_SHARE, action); preparations++; completed = callback; true },
            shareAgain = { shared.add(it) })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            val dialog = probe.show(logs)
            probe.click("stop-share")
            probe.await { preparations == 1 }
            probe.assertDisabled("stop-share")
            assertEquals("a pending share must not start a second preparation", 1, preparations)
            assertTrue(dialog.isShowing)
            val report = DiagnosticExportStore.SavedReport(Uri.parse("content://example/report"), mimeType = "application/zip")
            compose.runOnUiThread { completed!!(Result.success(report)) }
            probe.assertText("再次分享")
            probe.click("stop-share"); probe.await { shared.size == 1 }
            probe.click("stop-share"); probe.await { shared.size == 2 }
            assertEquals(listOf(report, report), shared)
            assertEquals(1, preparations)
            assertTrue(dialog.isShowing)
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Test fun failedReshareKeepsTheReportAndShowsFeedbackBelowItsButton() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            for ((level, action, tag) in listOf(
                Triple(DiagnosticLogLevel.STANDARD, DiagnosticLogAction.SHARE, "share"),
                Triple(DiagnosticLogLevel.DEBUG, DiagnosticLogAction.STOP_SHARE, "stop-share"),
            )) {
                val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/synthetic-report"),
                    mimeType = "application/zip")
                val attempts = mutableListOf<DiagnosticExportStore.SavedReport>()
                var preparations = 0
                val logs = DiagnosticLogDialog(activity, prepareShare = { selected, completed ->
                    assertEquals(action, selected)
                    preparations++
                    completed(Result.success(report))
                    true
                }, shareAgain = { saved ->
                    attempts.add(saved)
                    if (attempts.size == 1) throw ActivityNotFoundException("synthetic chooser failure")
                })
                try {
                    AirPlayPersistence.saveDiagnosticLogLevel(activity, level)
                    val dialog = probe.show(logs)
                    probe.click(tag)
                    probe.assertText(activity.getString(R.string.settings_report_share_again))
                    probe.click(tag)
                    probe.await { attempts.size == 1 && probe.count("$tag-feedback") == 1 }
                    probe.scrollTo("$tag-feedback")
                    val button = probe.node(tag)
                    val feedback = probe.node("$tag-feedback")
                    assertTrue("failure follows the action that opened the chooser",
                        feedback.positionInWindow.y >= button.positionInWindow.y + button.size.height - 1f)
                    probe.assertText(activity.getString(R.string.settings_logs_action_failed))
                    assertTrue(dialog.isShowing)
                    probe.click(tag)
                    probe.await { attempts.size == 2 }
                    assertEquals(listOf(report, report), attempts)
                    assertEquals("the saved report is reused", 1, preparations)
                } finally {
                    probe.close(logs)
                    AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
                    RawTraffic.clear()
                }
            }
        } finally {
            DiagnosticLogs.resetForTest()
            controller.pause().stop().destroy()
        }
    }

    @Test fun reshareCancellationAndErrorsPropagateAndReleaseTheActionTicket() {
        val controller = probe.startHost()
        val activity = controller.get()
        val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/synthetic-report"),
            mimeType = "text/plain")
        val nextFailure = AtomicReference<Throwable>(CancellationException("synthetic cancellation"))
        val logs = DiagnosticLogDialog(activity, prepareShare = { _, completed ->
            completed(Result.success(report))
            true
        }, shareAgain = { throw nextFailure.get() })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            probe.show(logs)
            probe.click("share")
            probe.assertText(activity.getString(R.string.settings_report_share_again))
            val presentation = DiagnosticLogDialog::class.java.getDeclaredField("phoneDialog")
                .apply { isAccessible = true }.get(logs) as A2uiDiagnosticLogDialog
            val deliver = A2uiDiagnosticLogDialog::class.java
                .getDeclaredMethod("deliver", LogAction::class.java, String::class.java)
                .apply { isAccessible = true }
            for (failure in listOf(CancellationException("synthetic cancellation"),
                AssertionError("synthetic fatal error"), InterruptedException("synthetic interrupt"))) {
                val observed = AtomicReference<Throwable?>()
                val ticketReleased = AtomicBoolean()
                val interruptRestored = AtomicBoolean()
                compose.runOnUiThread {
                    val alreadyInterrupted = Thread.currentThread().isInterrupted
                    nextFailure.set(failure)
                    val ticket = requireNotNull(presentation.claim(LogAction.SHARE))
                    try {
                        deliver.invoke(presentation, ticket.action, ticket.nonce)
                    } catch (wrapped: InvocationTargetException) {
                        observed.set(wrapped.targetException)
                    } finally {
                        if (failure is InterruptedException) {
                            interruptRestored.set(Thread.currentThread().isInterrupted)
                            if (!alreadyInterrupted) Thread.interrupted()
                        }
                    }
                    val next = presentation.claim(LogAction.SHARE)
                    ticketReleased.set(next != null)
                    if (next != null) presentation.cancel(next)
                }
                assertSame(failure, observed.get())
                assertTrue("a failed action must release its ticket", ticketReleased.get())
                if (failure is InterruptedException) assertTrue("the interrupt flag is restored", interruptRestored.get())
            }
        } finally {
            probe.close(logs)
            DiagnosticLogs.resetForTest()
            controller.pause().stop().destroy()
        }
    }

    @Test fun cleanupFailureKeepsSavedReportAvailableForSharingAgain() {
        val controller = probe.startHost()
        val activity = controller.get()
        var preparations = 0
        val shared = mutableListOf<DiagnosticExportStore.SavedReport>()
        val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/saved.zip"), mimeType = "application/zip")
        val logs = DiagnosticLogDialog(activity, prepareShare = { action, callback ->
            assertEquals(DiagnosticLogAction.STOP_SHARE, action); preparations++
            callback(Result.failure(DiagnosticCleanupAfterExportFailed(report, java.io.IOException("simulated")))); true
        }, shareAgain = { shared.add(it) })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            probe.show(logs); probe.click("stop-share")
            probe.await { preparations == 1 }
            probe.assertText("再次分享")
            probe.assertText(activity.getString(R.string.settings_report_cleanup_failed))
            val stopExport = probe.node("stop-export")
            assertTrue(stopExport.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled))
            probe.click("stop-share"); probe.await { shared.size == 1 }
            assertEquals(listOf(report), shared)
            assertEquals(1, preparations)
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Test fun shareCompletionIsRetainedOnlyWhileItsDialogIsOpen() {
        val controller = probe.startHost()
        val activity = controller.get()
        val completions = mutableListOf<(Result<DiagnosticExportStore.SavedReport?>) -> Unit>()
        val logs = DiagnosticLogDialog(activity, prepareShare = { _, callback -> completions.add(callback) })
        val field = DiagnosticLogDialog::class.java.getDeclaredField("shareCompletion").apply { isAccessible = true }
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            probe.show(logs); probe.click("stop-share"); probe.await { completions.size == 1 }
            assertSame(completions[0], field.get(logs))
            probe.close(logs)
            assertNull(field.get(logs))
            probe.show(logs); probe.click("stop-share"); probe.await { completions.size == 2 }
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(completions[1], field.get(logs))
            compose.runOnUiThread { completions[0](Result.failure(java.io.IOException("stale completion"))) }
            assertSame("stale completion must not clear the newer callback", completions[1], field.get(logs))
            val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/saved.zip"), mimeType = "application/zip")
            compose.runOnUiThread { completions[1](Result.success(report)) }
            assertNull(field.get(logs)); probe.assertText("再次分享")
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Test fun synchronousShareCompletionDoesNotLeaveAStaleCallback() {
        val controller = probe.startHost()
        val activity = controller.get()
        val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/saved.zip"), mimeType = "application/zip")
        val logs = DiagnosticLogDialog(activity, prepareShare = { _, callback -> callback(Result.success(report)); true })
        val field = DiagnosticLogDialog::class.java.getDeclaredField("shareCompletion").apply { isAccessible = true }
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            probe.show(logs); probe.click("stop-share"); probe.assertText("再次分享")
            assertNull(field.get(logs))
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Test fun failedPreparationAllowsRetryWithoutDiscardingCapture() {
        val controller = probe.startHost()
        val activity = controller.get()
        var attempts = 0
        val logs = DiagnosticLogDialog(activity, prepareShare = { _, callback ->
            attempts++; callback(Result.failure(java.io.IOException("storage unavailable"))); true
        })
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            val dialog = probe.show(logs)
            probe.click("stop-share"); probe.await { attempts == 1 }
            probe.click("stop-share"); probe.await { attempts == 2 }
            assertTrue(dialog.isShowing); assertTrue(RawTraffic.enabled)
            probe.click("close"); probe.await { !dialog.isShowing }; assertTrue(RawTraffic.enabled)
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }

    @Config(qualifiers = "zh-rCN-w320dp-h480dp")
    @Test fun bothModesUseTheSameBottomButtonBarAndFitNarrowLargeText() {
        val controller = probe.startHost()
        val activity = controller.get()
        activity.resources.configuration.fontScale = 1.5f
        val logs = DiagnosticLogDialog(activity, perform = {})
        val labelStyles = mutableListOf<TextStyle>()
        val actionWidths = mutableListOf<Int>()
        try {
            for (level in listOf(DiagnosticLogLevel.STANDARD, DiagnosticLogLevel.DEBUG)) {
                AirPlayPersistence.saveDiagnosticLogLevel(activity, level)
                val dialog = probe.show(logs)
                compose.runOnUiThread {
                    val decor = requireNotNull(dialog.window).decorView
                    assertTrue("dialog window must be laid out", decor.isAttachedToWindow && decor.width > 0 && decor.height > 0)
                    assertTrue("dialog must fit the 320dp viewport", decor.width <= 320f * activity.resources.displayMetrics.density + 1f)
                    assertTrue("dialog must fit the 480dp viewport", decor.height <= 480f * activity.resources.displayMetrics.density + 1f)
                }
                val controls = if (level == DiagnosticLogLevel.STANDARD) listOf(
                    "clear" to R.string.settings_capture_clear_retained, "save" to R.string.save,
                    "share" to R.string.share, "close" to R.string.close,
                ) else listOf("stop-export" to R.string.settings_capture_stop_export,
                    "stop-share" to R.string.settings_capture_stop_share, "close" to R.string.close)
                for ((tag, label) in controls) {
                    probe.scrollTo(tag)
                    val node = probe.node(tag)
                    assertTrue("$tag must be at least 48dp", node.size.height >= 48f * activity.resources.displayMetrics.density - 1f)
                    val decor = requireNotNull(dialog.window).decorView
                    val start = IntArray(2); compose.runOnUiThread { decor.getLocationInWindow(start) }
                    assertTrue("$tag is horizontally inside dialog", node.positionInWindow.x >= start[0] - 1f &&
                        node.positionInWindow.x + node.size.width <= start[0] + decor.width + 1f)
                    assertTrue("$tag is vertically inside dialog", node.positionInWindow.y >= start[1] - 1f &&
                        node.positionInWindow.y + node.size.height <= start[1] + decor.height + 1f)
                    assertTrue("$tag is not clipped", node.boundsInWindow.width + 1f >= node.size.width &&
                        node.boundsInWindow.height + 1f >= node.size.height)
                    val text = probe.textNode(activity.getString(label))
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(requireNotNull(text.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
                    val layout = layouts.single()
                    assertEquals("Compose must use large text", 1.5f, layout.layoutInput.density.fontScale, 0.01f)
                    assertFalse("$tag text must not overflow vertically", layout.didOverflowHeight)
                    assertTrue(layout.lineCount > 0)
                    for (line in 0 until layout.lineCount) {
                        assertFalse("$tag text must not be ellipsized", layout.isLineEllipsized(line))
                        assertTrue(layout.getLineLeft(line) >= -0.5f)
                        assertTrue(layout.getLineRight(line) <= layout.size.width + 0.5f)
                    }
                    assertEquals("$tag must retain its full label", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
                    if (tag == "save" || tag == "stop-export") {
                        labelStyles += layout.layoutInput.style
                        actionWidths += node.size.width
                    }
                }
                probe.close(logs)
            }
            assertEquals("standard and debug actions use the same text size", labelStyles[0].fontSize, labelStyles[1].fontSize)
            assertEquals("standard and debug actions use the same text color", labelStyles[0].color, labelStyles[1].color)
            assertEquals("standard and debug actions use the same font weight", labelStyles[0].fontWeight, labelStyles[1].fontWeight)
            assertEquals("standard and debug actions use the same letter spacing", labelStyles[0].letterSpacing, labelStyles[1].letterSpacing)
            assertEquals("standard and debug action widths match", actionWidths[0], actionWidths[1])
        } finally {
            probe.close(logs); AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear(); DiagnosticLogs.resetForTest(); controller.pause().stop().destroy()
        }
    }
}
