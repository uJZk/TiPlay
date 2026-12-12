package com.shilapi.xcertplay

import android.app.Dialog
import android.content.ClipboardManager
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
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

/** Synthetic paths only; no report contents or real paths are read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w320dp-h480dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticSavedReportScrollTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val dialogs = mutableListOf<Dialog>()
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
    private fun show(path: String): Dialog {
        lateinit var result: Dialog
        compose.runOnUiThread {
            result = BrowserDiagnosticResultUi.saved(activity,
                DiagnosticExportStore.SavedReport(Uri.parse("content://synthetic.example/report.zip"), savedPath = path, mimeType = "application/zip"),
                R.string.settings_report_cleanup_failed)
            dialogs += result
        }
        val decor = requireNotNull(result.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { result.isShowing && decor.hasWindowFocus() && count("diagnostic-result-path") == 1 }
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
        compose.onNodeWithTag("diagnostic-result-$action", useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
    }
    @Test fun longSavedReportScrollsWhileBottomActionsStayVisibleAndWork() {
        val original = activity.resources.configuration.fontScale
        try {
            activity.resources.configuration.fontScale = 1.5f
            val path = "/synthetic/\n" + "long-segment/\n".repeat(80) + "report.zip"
            val dialog = show(path)
            val window = windowViewport(dialog)
            val labels = listOf("copy" to R.string.settings_report_copy_path, "folder" to R.string.settings_report_open_folder, "close" to R.string.close)
            val positions = labels.map { (name, label) ->
                val interaction = compose.onNodeWithTag("diagnostic-result-$name", useUnmergedTree = true).assertIsDisplayed()
                val button = interaction.fetchSemanticsNode()
                assertFullyVisible(name, button, window)
                val textNode = compose.onNode(androidx.compose.ui.test.hasText(activity.getString(label)), useUnmergedTree = true).fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(requireNotNull(textNode.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
                val layout = layouts.single()
                assertEquals("Compose must actually use 1.5x text", 1.5f, layout.layoutInput.density.fontScale, 0.01f)
                // See BrowserSpacingTest: Robolectric paragraph width may exceed the measured
                // character-width box even when every actual line fits without clipping.
                assertFalse("$name label must not overflow vertically", layout.didOverflowHeight)
                assertTrue("$name must contain a rendered line", layout.lineCount > 0)
                for (line in 0 until layout.lineCount) {
                    assertFalse("$name must not be ellipsized", layout.isLineEllipsized(line))
                    assertTrue("$name line starts outside its text box", layout.getLineLeft(line) >= -0.5f)
                    assertTrue("$name line ends outside its text box; lineRight=${layout.getLineRight(line)}, width=${layout.size.width}",
                        layout.getLineRight(line) <= layout.size.width + 0.5f)
                }
                assertEquals("$name must retain its complete label", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
                val textPos = textNode.positionInWindow
                val buttonPos = button.positionInWindow
                assertTrue("$name text must fit within its button", textPos.x >= buttonPos.x - 1f && textPos.y >= buttonPos.y - 1f &&
                    textPos.x + textNode.size.width <= buttonPos.x + button.size.width + 1f && textPos.y + textNode.size.height <= buttonPos.y + button.size.height + 1f)
                button.positionInWindow.y
            }
            assertTrue("Copy, folder, and close must retain their order", positions.zipWithNext().all { (a, b) -> a < b })
            val warning = compose.onNode(androidx.compose.ui.test.hasText(activity.getString(R.string.settings_report_cleanup_failed), substring = true), useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
            val warningBounds = warning.boundsInWindow
            assertTrue("warning must initially be visible in the real dialog", warningBounds.right > window.left && warningBounds.left < window.right && warningBounds.bottom > window.top && warningBounds.top < window.bottom)
            val scroll = compose.onNodeWithTag("diagnostic-result-path-scroll", useUnmergedTree = true)
            val before = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue("long report must require scrolling", before.maxValue() > before.value())
            val action = requireNotNull(scroll.fetchSemanticsNode().config[SemanticsActions.ScrollBy].action)
            compose.runOnIdle { assertTrue(action(0f, before.maxValue())) }
            await {
                val range = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                range.value() > 0f && range.value() >= range.maxValue() - 1f
            }
            val text = compose.onNodeWithTag("diagnostic-result-path", useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(text.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue(layout.lineCount >= 82)
            val viewport = scroll.fetchSemanticsNode().boundsInWindow
            val bottom = text.positionInWindow.y + layout.getLineBottom(layout.lineCount - 1)
            val top = text.positionInWindow.y + layout.getLineTop(layout.lineCount - 1)
            assertTrue("final line top must be reachable", top >= viewport.top - 1f && top >= window.top - 1f)
            assertTrue("final line bottom must be reachable", bottom <= viewport.bottom + 1f && bottom <= window.bottom + 1f)
            assertTrue("final line must be horizontally reachable", text.positionInWindow.x >= viewport.left - 1f &&
                text.positionInWindow.x + layout.size.width <= viewport.right + 1f && text.positionInWindow.x >= window.left - 1f &&
                text.positionInWindow.x + layout.size.width <= window.right + 1f)
            for (name in listOf("copy", "folder", "close")) {
                val button = compose.onNodeWithTag("diagnostic-result-$name", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
                assertFullyVisible(name, button, window)
            }
            click("copy")
            await { count("diagnostic-result-copy-feedback") == 1 }
            assertEquals(path, activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString())
            assertTrue(dialog.isShowing)
            click("close")
            await { !dialog.isShowing }
        } finally { activity.resources.configuration.fontScale = original }
    }
    @Test fun longUnbrokenPathIsDisplayedAndCopiedWithoutModification() {
        val path = "/synthetic/" + "x".repeat(600) + "/report.zip"
        val dialog = show(path)
        val text = compose.onNodeWithTag("diagnostic-result-path", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(text.config.toString().contains(path))
        click("copy")
        await { count("diagnostic-result-copy-feedback") == 1 }
        assertEquals(path, activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString())
        assertTrue(dialog.isShowing)
        click("close")
        await { !dialog.isShowing }
    }
}
