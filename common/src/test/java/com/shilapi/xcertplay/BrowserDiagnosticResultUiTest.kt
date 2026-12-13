package com.shilapi.xcertplay

import android.app.Dialog
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import java.io.File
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
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserDiagnosticResultUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val dialogs = mutableListOf<Dialog>()
    private val publicPath get() = File(Environment.getExternalStorageDirectory(), "Download/TiPlay/report.zip").path
    private val saved get() = DiagnosticExportStore.SavedReport(Uri.parse("content://test/saved.zip"), savedPath = publicPath, mimeType = "application/zip")
    @Before fun setup() {
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        compose.runOnUiThread { activity.setContentView(FrameLayout(activity)); controller.windowFocusChanged(true) }
    }
    @After fun cleanup() {
        try {
            compose.runOnUiThread {
                dialogs.asReversed().forEach { if (it.isShowing) it.dismiss() }
                if (!activity.isDestroyed) {
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) controller.destroy()
                }
            }
        } finally { AirPlayPersistence.saveRunMode(app, previousMode) }
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun await(condition: () -> Boolean) = compose.waitUntil(8_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    private fun show(report: DiagnosticExportStore.SavedReport = saved, warning: Int? = null, offerShare: Boolean = false,
        acknowledged: () -> Unit = {}, dismissed: () -> Unit = {}): Dialog {
        lateinit var result: Dialog
        compose.runOnUiThread { result = BrowserDiagnosticResultUi.saved(activity, report, warning, offerShare, acknowledged, dismissed); dialogs += result }
        val decor = requireNotNull(result.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { result.isShowing && decor.hasWindowFocus() && count("diagnostic-result-dialog") == 1 }
        return result
    }
    /** Intersect the real Android window and visible display in Compose window coordinates. */
    private fun windowViewport(dialog: Dialog): RectF {
        var result = RectF()
        compose.runOnUiThread {
            val decor = requireNotNull(dialog.window).decorView
            assertTrue("dialog decor must be laid out", decor.width > 0 && decor.height > 0 && decor.isAttachedToWindow)
            val density = activity.resources.displayMetrics.density
            assertTrue("dialog must fit the 320dp viewport", decor.width <= 320f * density + 1f)
            assertTrue("dialog must fit the 480dp viewport", decor.height <= 480f * density + 1f)
            val inWindow = IntArray(2)
            val onScreen = IntArray(2)
            val display = Rect()
            decor.getLocationInWindow(inWindow)
            decor.getLocationOnScreen(onScreen)
            decor.getWindowVisibleDisplayFrame(display)
            assertFalse("visible display frame must exist", display.isEmpty)
            val frame = RectF(
                (display.left - onScreen[0] + inWindow[0]).toFloat(),
                (display.top - onScreen[1] + inWindow[1]).toFloat(),
                (display.right - onScreen[0] + inWindow[0]).toFloat(),
                (display.bottom - onScreen[1] + inWindow[1]).toFloat(),
            )
            result = RectF(inWindow[0].toFloat(), inWindow[1].toFloat(),
                (inWindow[0] + decor.width).toFloat(), (inWindow[1] + decor.height).toFloat())
            assertTrue("dialog and visible display must intersect", result.intersect(frame))
        }
        return result
    }
    private fun assertFullyVisible(label: String, node: SemanticsNode, viewport: RectF) {
        val pos = node.positionInWindow
        val size = node.size
        assertTrue("$label must have positive width", size.width > 0)
        assertTrue("$label must be at least 48dp high", size.height + 1f >= 48f * activity.resources.displayMetrics.density)
        assertTrue("$label must be fully visible horizontally in the actual window", pos.x >= viewport.left - 1f && pos.x + size.width <= viewport.right + 1f)
        assertTrue("$label must be fully visible vertically in the actual window", pos.y >= viewport.top - 1f && pos.y + size.height <= viewport.bottom + 1f)
        assertTrue("$label must not be clipped by Compose ancestors", node.boundsInWindow.width + 1f >= size.width && node.boundsInWindow.height + 1f >= size.height)
    }
    private fun click(action: String) {
        val tag = "diagnostic-result-$action"
        await { count(tag) == 1 }
        compose.onNodeWithTag(tag, useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
    }
    private fun nodeText(tag: String): String = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().config.toString()

    @Test fun exportedReportOffersCopyFolderAndCloseAndOpensOnlyItsParentDirectory() {
        val dialog = show()
        val expectedActions = listOf("copy" to R.string.settings_report_copy_path, "folder" to R.string.settings_report_open_folder, "close" to R.string.close)
        val positions = expectedActions.map { (name, label) ->
            assertEquals(1, count("diagnostic-result-$name"))
            compose.onNode(androidx.compose.ui.test.hasText(activity.getString(label)), useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("diagnostic-result-$name", useUnmergedTree = true).fetchSemanticsNode().positionInWindow.y
        }
        assertTrue("Copy, folder, and close must retain their order", positions.zipWithNext().all { (a, b) -> a < b })
        click("copy")
        await { count("diagnostic-result-copy-feedback") == 1 }
        assertEquals(publicPath, activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString())
        assertTrue(dialog.isShowing)
        click("folder")
        await { !dialog.isShowing }
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, opened.type)
        assertEquals("primary:Download/TiPlay", DocumentsContract.getDocumentId(opened.data!!))
        assertFalse(opened.data.toString().contains("report.zip"))
    }

    @Config(sdk = [33])
    @Test fun android13UsesSystemCopyConfirmationForSavedReport() {
        val dialog = show()
        click("copy")
        await { activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() == publicPath }
        assertEquals(0, count("diagnostic-result-copy-feedback"))
        assertTrue(dialog.isShowing)
    }
    @Test fun savedReportShowsCleanupFailureWithoutHidingThePath() {
        show(warning = R.string.settings_report_cleanup_failed)
        assertTrue(nodeText("diagnostic-result-path").contains(publicPath))
        compose.onNode(androidx.compose.ui.test.hasText(activity.getString(R.string.settings_report_cleanup_failed), substring = true), useUnmergedTree = true).assertExists()
        for (name in listOf("copy", "folder", "close")) assertEquals(1, count("diagnostic-result-$name"))
    }
    @Test fun inaccessiblePrivateFolderDoesNotFallBackToOpeningTheFile() {
        val privateReport = DiagnosticExportStore.SavedReport(Uri.parse("content://reports/private.zip"), savedPath = File(activity.filesDir, "diagnostic-reports/private.zip").path, mimeType = "application/zip")
        val dialog = show(privateReport)
        click("folder")
        await { count("diagnostic-result-folder-feedback") == 1 }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(dialog.isShowing)
    }
    @Config(sdk = [30]) @Test fun scopedStoragePrivateExternalFolderCannotBePresentedAsBrowsable() {
        val file = File(Environment.getExternalStorageDirectory(), "Android/data/com.ujzk.tiplay/files/diagnostic-reports/report.zip")
        assertNull(BrowserDiagnosticResultUi.folderUri(file.path))
    }
    @Test fun recoveredShareIsManualAndSystemDismissDoesNotAcknowledge() {
        var acknowledgements = 0
        var dismissals = 0
        val dialog = show(warning = R.string.settings_report_cleanup_failed, offerShare = true,
            acknowledged = { acknowledgements++ }, dismissed = { dismissals++ })
        assertNull(shadowOf(activity).nextStartedActivity)
        compose.onNode(androidx.compose.ui.test.hasText(activity.getString(R.string.settings_report_cleanup_failed), substring = true), useUnmergedTree = true).assertExists()
        click("copy")
        await { count("diagnostic-result-copy-feedback") == 1 }
        assertEquals(0, acknowledgements)
        click("share")
        await { shadowOf(activity).peekNextStartedActivity() != null }
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals(saved.uri, send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, acknowledgements)
        assertTrue(dialog.isShowing)
        compose.runOnUiThread { dialog.dismiss() }
        await { dismissals == 1 }
        assertEquals(0, acknowledgements)
    }
    @Test fun explicitCloseAcknowledgesButLifecycleDismissDoesNot() {
        var acknowledgements = 0
        val first = show(offerShare = true, acknowledged = { acknowledgements++ })
        compose.runOnUiThread { first.dismiss() }
        await { !first.isShowing }
        assertEquals(0, acknowledgements)
        val second = show(offerShare = true, acknowledged = { acknowledgements++ })
        click("close")
        await { !second.isShowing && acknowledgements == 1 }
    }
    @Test fun openingAFolderAcknowledgesOnlyAfterTheOpenSucceeds() {
        var acknowledgements = 0
        val privateReport = DiagnosticExportStore.SavedReport(Uri.parse("content://test/private.zip"), savedPath = File(activity.filesDir, "private.zip").path)
        val first = show(privateReport, acknowledged = { acknowledgements++ })
        click("folder")
        await { count("diagnostic-result-folder-feedback") == 1 }
        assertEquals(0, acknowledgements)
        assertTrue(first.isShowing)
        compose.runOnUiThread { first.dismiss() }
        await { !first.isShowing }
        val second = show(acknowledged = { acknowledgements++ })
        click("folder")
        await { !second.isShowing && acknowledgements == 1 }
    }
    @Config(qualifiers = "zh-rCN-w320dp-h480dp")
    @Test fun recoveredShareActionsRemainVisibleAtNarrowLargeText() {
        val original = activity.resources.configuration.fontScale
        try {
            activity.resources.configuration.fontScale = 1.5f
            val dialog = show(warning = R.string.settings_report_cleanup_failed, offerShare = true)
            val window = windowViewport(dialog)
            for ((name, label) in listOf("copy" to R.string.settings_report_copy_path, "folder" to R.string.settings_report_open_folder,
                "share" to R.string.share, "close" to R.string.close)) {
                val node = compose.onNodeWithTag("diagnostic-result-$name", useUnmergedTree = true)
                node.performScrollTo().assertIsDisplayed()
                val button = node.fetchSemanticsNode()
                assertFullyVisible(name, button, window)
                val viewport = compose.onNodeWithTag("diagnostic-result-actions-scroll", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
                val pos = button.positionInWindow
                assertTrue("$name must be fully reachable within the action scroll", pos.x >= viewport.left - 1f && pos.x + button.size.width <= viewport.right + 1f &&
                    pos.y >= viewport.top - 1f && pos.y + button.size.height <= viewport.bottom + 1f)
                val labelNode = compose.onNode(androidx.compose.ui.test.hasText(activity.getString(label)), useUnmergedTree = true).fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(requireNotNull(labelNode.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
                val layout = layouts.single()
                assertEquals("Compose must actually use 1.5x text", 1.5f, layout.layoutInput.density.fontScale, 0.01f)
                // Legacy Robolectric ShadowPaint measures glyphs by character count while the
                // paragraph retains maxWidth; didOverflowWidth may therefore be a false positive.
                // Test actual line bounds and full coverage as in BrowserSpacingTest instead.
                assertFalse("$name label must not overflow vertically", layout.didOverflowHeight)
                assertTrue("$name must contain a rendered line", layout.lineCount > 0)
                for (line in 0 until layout.lineCount) {
                    assertFalse("$name must not be ellipsized", layout.isLineEllipsized(line))
                    assertTrue("$name line starts outside its text box", layout.getLineLeft(line) >= -0.5f)
                    assertTrue("$name line ends outside its text box; lineRight=${layout.getLineRight(line)}, width=${layout.size.width}",
                        layout.getLineRight(line) <= layout.size.width + 0.5f)
                }
                assertEquals("$name must retain its complete label", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
                val textPos = labelNode.positionInWindow
                assertTrue("$name text must fit within its button", textPos.x >= pos.x - 1f && textPos.y >= pos.y - 1f &&
                    textPos.x + labelNode.size.width <= pos.x + button.size.width + 1f && textPos.y + labelNode.size.height <= pos.y + button.size.height + 1f)
            }
        } finally { activity.resources.configuration.fontScale = original }
    }
}
