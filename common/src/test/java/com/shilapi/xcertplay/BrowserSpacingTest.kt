package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class BrowserSpacingTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun advancedGroupsHaveSpaceAndDescriptionsStayWithTheirControlsAfterOptOut() {
        val controller = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        val page = BrowserAdvancedPage(activity, {}, {}, {})
        activity.setContentView(page.view)
        val audioLabel = activity.getString(R.string.settings_disable_carplay_audio)
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(audioLabel)).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(androidx.compose.ui.test.hasText(activity.getString(R.string.right_hand_drive)))
                    .fetchSemanticsNodes().isNotEmpty()
        }
        layout(page.view, activity)
        val toggles = views(page.view).filterIsInstance<Switch>().toList()
        for (control in toggles) {
            val group = control.parent as LinearLayout
            if (group.childCount > 1) assertEquals(dp(activity, 4), group.getChildAt(1).top - control.bottom)
        }
        val audio = org.robolectric.util.ReflectionHelpers.getField<A2uiBooleanSettingView>(page, "audioControl").view
        val rightHandDrive = org.robolectric.util.ReflectionHelpers
            .getField<A2uiBooleanSettingView>(page, "rightHandDriveControl").view
        assertSame(audio.parent, rightHandDrive.parent)
        assertEquals(dp(activity, 8), rightHandDrive.top - audio.bottom)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, true)
        page.refresh()
        layout(page.view, activity)
        assertFalse(views(page.view).filterIsInstance<TextView>().any {
            it.text == activity.getString(R.string.settings_browser_location_permission_reason)
        })
        val report = org.robolectric.util.ReflectionHelpers
            .getField<A2uiDiagnosticReportActionView>(page, "reportControl").view
        val parent = report.parent as ViewGroup
        val previous = (0 until parent.indexOfChild(report)).map(parent::getChildAt).last { it.visibility != View.GONE }
        assertEquals(dp(activity, 8), report.top - previous.bottom)
        controller.pause().stop().destroy()
    }

    @Test fun allProductPagesUseSameEdgesAndButtonsFitNarrowLargeText() {
        val controller = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        activity.resources.configuration.fontScale = 1.5f
        @Suppress("DEPRECATION")
        activity.resources.displayMetrics.scaledDensity = activity.resources.displayMetrics.density * 1.5f
        val main = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
        val advanced = BrowserAdvancedPage(activity, {}, {}, {})
        val about = BrowserAboutPage.build(activity, "test") {}
        for (page in listOf(main.view, advanced.view, about)) {
            activity.setContentView(page)
            if (page === main.view) compose.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasTestTag("network-source-LOCAL")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasTestTag("network-source-LAN")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasTestTag("network-ssid")).fetchSemanticsNodes().size == 1
            }
            layout(page, activity)
            val content = (page as ScrollView).getChildAt(0)
            assertEquals(dp(activity, 16), content.paddingLeft)
            assertEquals(dp(activity, 16), content.paddingRight)
            if (page === main.view) {
                compose.waitForIdle()
                val local = compose.onNodeWithTag("network-source-LOCAL").fetchSemanticsNode().boundsInRoot
                val lan = compose.onNodeWithTag("network-source-LAN").fetchSemanticsNode().boundsInRoot
                val mode = compose.onNodeWithTag("carplay-mode-button").fetchSemanticsNode()
                assertEquals(androidx.compose.ui.semantics.Role.Button,
                    mode.config[androidx.compose.ui.semantics.SemanticsProperties.Role])
                assertTrue("Mode needs a 48dp touch target", mode.size.height >= dp(activity, 48))
                assertTrue("Mode must fit the content width", mode.size.width <= content.width - content.paddingLeft - content.paddingRight)
                val textNodes = compose.onAllNodes(androidx.compose.ui.test.hasText(
                    activity.getString(R.string.settings_browser_carplay_connection_mode), substring = true),
                    useUnmergedTree = true).fetchSemanticsNodes()
                val text = textNodes.single { it.config.contains(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) }
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                val readLayouts = requireNotNull(text.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action)
                assertTrue(readLayouts(layouts))
                assertTrue("Mode label should have a text layout", layouts.isNotEmpty())
                // Robolectric's legacy ShadowPaint reports widths by character count,
                // while Compose lays the paragraph out at maxWidth. didOverflowWidth
                // compares those two boxes and can be true even when all glyphs fit.
                // Check actual line bounds, ellipsis, and full text coverage instead.
                val textBounds = text.boundsInRoot
                val buttonBounds = mode.boundsInRoot
                assertTrue("Mode text must remain within its button", textBounds.left >= buttonBounds.left &&
                    textBounds.right <= buttonBounds.right && textBounds.top >= buttonBounds.top &&
                    textBounds.bottom <= buttonBounds.bottom)
                for (layout in layouts) {
                    assertFalse("Mode label height must not overflow", layout.didOverflowHeight)
                    assertTrue("Mode label must have at least one line", layout.lineCount > 0)
                    for (line in 0 until layout.lineCount) {
                        assertFalse("Mode label must not be ellipsized", layout.isLineEllipsized(line))
                        assertTrue("Mode line starts outside its text box", layout.getLineLeft(line) >= -0.5f)
                        assertTrue("Mode line extends outside its text box", layout.getLineRight(line) <= layout.size.width + 0.5f)
                    }
                    assertEquals("Mode label must retain every character", layout.layoutInput.text.length,
                        layout.getLineEnd(layout.lineCount - 1))
                }
                assertTrue("Source choices must be vertically separated", lan.top >= local.bottom)
                assertTrue("Local source needs a 48dp touch target", local.height >= dp(activity, 48))
                assertTrue("LAN source needs a 48dp touch target", lan.height >= dp(activity, 48))
            }
            for (button in views(page).filterIsInstance<Button>().filter { it.isShown }) {
                assertTrue(button.text.toString(), button.height >= dp(activity, 48))
                assertFalse(button.text.toString(), button.layout.getEllipsisCount(button.layout.lineCount - 1) > 0)
                assertTrue(button.text.toString(), button.width <= content.width - content.paddingLeft - content.paddingRight)
            }
        }
        main.dispose()
        controller.pause().stop().destroy()
    }

    @Test fun setupConnectionHasNoGapFromEmptyStatusOrMethodGroups() {
        val controller = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val activity = controller.get()
        val page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, setupOnly = true)
        activity.setContentView(page.view)
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1
        }
        layout(page.view, activity)
        val modeContainer = org.robolectric.util.ReflectionHelpers
            .getField<A2uiCarPlayModeView>(page, "connectionMode").view
        assertEquals(0, modeContainer.top)
        page.refresh()
        layout(page.view, activity)
        assertEquals(0, modeContainer.top)
        page.dispose()
        controller.pause().stop().destroy()
    }

    private fun dp(activity: Activity, value: Int) = (activity.resources.displayMetrics.density * value).toInt()
    private fun layout(view: View, activity: Activity) {
        val width = dp(activity, 320)
        val height = dp(activity, 480)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }
}
