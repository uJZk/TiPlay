package com.shilapi.xcertplay

import android.Manifest
import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewParent
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicBoolean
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

/** One real page, one RTL locale and 2x font scale; not a device or keyboard acceptance test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiFirstUseNotificationRtlLargeTextTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private lateinit var oldConfiguration: Configuration
    private var oldScaledDensity = 0f
    private var oldApplicationFlags = 0
    private var oldLocales: LocaleList? = null
    private val attempts = AtomicInteger()
    private val correctOrder = AtomicBoolean(true)
    private val buttonTag = "onboarding-notification-action"
    private val errorTag = "notification-permission-error"

    @Suppress("DEPRECATION")
    @Before fun setup() {
        val resources = app.resources
        oldConfiguration = Configuration(resources.configuration)
        oldScaledDensity = resources.displayMetrics.scaledDensity
        oldApplicationFlags = app.applicationInfo.flags
        // The common-module test manifest omits this; the real mobile manifest enables RTL.
        app.applicationInfo.flags = oldApplicationFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
        val locales = app.getSystemService(LocaleManager::class.java)
        oldLocales = locales.applicationLocales
        locales.applicationLocales = LocaleList.getEmptyLocaleList()
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        resources.updateConfiguration(Configuration(resources.configuration).apply { fontScale = 2f }, resources.displayMetrics)
        resources.displayMetrics.scaledDensity = resources.displayMetrics.density * 2f
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Suppress("DEPRECATION")
    @After fun cleanup() {
        controller?.let { if (!it.get().isDestroyed) compose.runOnUiThread { it.pause().stop().destroy() } }
        if (::oldConfiguration.isInitialized) {
            app.resources.updateConfiguration(oldConfiguration, app.resources.displayMetrics)
            app.resources.displayMetrics.scaledDensity = oldScaledDensity
            app.applicationInfo.flags = oldApplicationFlags
        }
        oldLocales?.let { app.getSystemService(LocaleManager::class.java).applicationLocales = it }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun scrollAncestor(view: View): ScrollView? {
        var current: ViewParent? = view.parent
        while (current != null) {
            if (current is ScrollView) return current
            current = current.parent
        }
        return null
    }

    private fun viewport(scroll: ScrollView): Rect {
        val location = IntArray(2)
        scroll.getLocationInWindow(location)
        return Rect(location[0], location[1], location[0] + scroll.width, location[1] + scroll.height)
    }

    private fun assertViewportNotClipped(scroll: ScrollView, decor: View) {
        var visible = false
        var matches = false
        compose.runOnUiThread {
            val global = Rect()
            visible = scroll.getGlobalVisibleRect(global)
            val screen = IntArray(2)
            val window = IntArray(2)
            decor.getLocationOnScreen(screen)
            decor.getLocationInWindow(window)
            global.offset(window[0] - screen[0], window[1] - screen[1])
            matches = global == viewport(scroll)
        }
        assertTrue("The real scroll viewport must have a global visible rect", visible)
        assertTrue("The global visible rect must equal the viewport in window coordinates", matches)
    }

    private fun drainLayoutAndPostedReveal() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    private fun assertCompleteText(tag: String, text: String) {
        val matcher = hasText(text, substring = true) and hasAnyAncestor(hasTestTag(tag)) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val node = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().single()
        val action = requireNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle { assertTrue("The actual text layout action must succeed", action(layouts)) }
        assertTrue("Exactly one actual text layout must be available", layouts.size == 1)
        val layout = layouts.single()
        assertTrue("The text must use the configured 2x font scale", kotlin.math.abs(layout.layoutInput.density.fontScale - 2f) < 0.01f)
        assertTrue("The actual text layout must be RTL", layout.layoutInput.layoutDirection == LayoutDirection.Rtl)
        assertTrue("The actual text layout must have nonzero bounds", layout.size.width > 0 && layout.size.height > 0)
        assertFalse("Text must not overflow horizontally", layout.didOverflowWidth)
        assertFalse("Text must not overflow vertically", layout.didOverflowHeight)
        assertFalse("Text must not have visual overflow", layout.hasVisualOverflow)
        assertTrue("Text must have at least one line", layout.lineCount > 0)
        assertTrue("No line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
        assertTrue("All text must be laid out", layout.getLineEnd(layout.lineCount - 1, visibleEnd = false) == layout.layoutInput.text.length)
    }

    @Test fun notificationButtonAndRealErrorFitInTheSameRtlWindowAtTwoTimesTextSize() {
        assertTrue("The test locale must use RTL layout", app.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        assertTrue("The test must use 320dp width", app.resources.configuration.screenWidthDp == 320)
        assertTrue("The test font scale must be 2x", kotlin.math.abs(app.resources.configuration.fontScale - 2f) < 0.01f)
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().launchAppPermissionSettings = { intent, _ -> builder.get().openPermissionSettings(intent) }
            builder.get().openPermissionSettings = { intent ->
                val number = attempts.incrementAndGet()
                if (!((number == 1 && intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) ||
                        (number == 2 && intent.action == Settings.ACTION_SETTINGS))) correctOrder.set(false)
                throw ActivityNotFoundException()
            }
        }.setup()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus() &&
            compose.onAllNodes(hasTestTag(buttonTag)).fetchSemanticsNodes().size == 1 }
        assertTrue("The Activity must actually use RTL layout", activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        assertTrue("The Activity must actually use the configured font scale", kotlin.math.abs(activity.resources.configuration.fontScale - 2f) < 0.01f)
        assertTrue("The test application must match the mobile manifest RTL flag",
            activity.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL != 0)
        val decor = activity.window.decorView
        val row = requireNotNull(decor.findViewWithTag<View>("notification_permission_row"))
        val scroll = requireNotNull(scrollAncestor(row))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 &&
            scroll.isAttachedToWindow && scroll.isShown && scroll.width > 0 && scroll.height > 0 }
        val group = row as ViewGroup
        val composeHost = (0 until group.childCount).map(group::getChildAt).filterIsInstance<ComposeView>().single()
        assertTrue("The actual decor must resolve RTL", decor.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        assertTrue("The actual notification row must resolve RTL", row.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        assertTrue("The actual Compose host must resolve RTL", composeHost.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        assertNotNull("The actual Activity window must have a token", decor.windowToken)
        assertTrue("The actual row and viewport must belong to the same Activity window", row.windowToken == decor.windowToken &&
            scroll.windowToken == decor.windowToken)
        assertViewportNotClipped(scroll, decor)
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        await {
            val button = compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
            button.boundsInWindow.width + 1f >= button.size.width && button.boundsInWindow.height + 1f >= button.size.height
        }
        compose.onNodeWithTag(buttonTag).performClick()
        await { attempts.get() == 2 && compose.onAllNodes(hasTestTag(errorTag)).fetchSemanticsNodes().size == 1 }
        assertTrue("The two system-setting attempts must retain their original order", correctOrder.get())
        drainLayoutAndPostedReveal()
        var settledX = 0
        var settledY = 0
        compose.runOnUiThread { settledX = scroll.scrollX; settledY = scroll.scrollY }
        assertViewportNotClipped(scroll, decor)
        val trigger = compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag(errorTag).fetchSemanticsNode()
        val visible = viewport(scroll)
        val windowToken = decor.windowToken
        val buttonBounds = trigger.boundsInWindow
        val feedbackBounds = feedback.boundsInWindow
        assertTrue("The trigger must remain fully visible in the viewport", buttonBounds.width + 1f >= trigger.size.width &&
            buttonBounds.height + 1f >= trigger.size.height && buttonBounds.left >= visible.left &&
            buttonBounds.right <= visible.right && buttonBounds.top >= visible.top && buttonBounds.bottom <= visible.bottom)
        assertTrue("The feedback must follow its actual triggering button", feedbackBounds.top >= buttonBounds.bottom)
        assertTrue("The feedback must remain fully visible in the same viewport", feedbackBounds.width + 1f >= feedback.size.width &&
            feedbackBounds.height + 1f >= feedback.size.height && feedbackBounds.left >= visible.left &&
            feedbackBounds.right <= visible.right && feedbackBounds.top >= visible.top && feedbackBounds.bottom <= visible.bottom)
        assertCompleteText(buttonTag, activity.getString(R.string.settings_permission_notifications))
        assertCompleteText(errorTag, activity.getString(R.string.settings_system_settings_unavailable))
        drainLayoutAndPostedReveal()
        var afterDrainX = 0
        var afterDrainY = 0
        compose.runOnUiThread { afterDrainX = scroll.scrollX; afterDrainY = scroll.scrollY }
        assertTrue("No further posted reveal may move the viewport horizontally after geometry was sampled", settledX == afterDrainX)
        assertTrue("No further posted reveal may move the viewport after geometry was sampled", settledY == afterDrainY)
        assertTrue("The same attached row must remain in the same Activity window", row.isAttachedToWindow &&
            decor.findViewWithTag<View>("notification_permission_row") === row && decor.windowToken == windowToken &&
            row.windowToken == windowToken && scroll.windowToken == windowToken)
        assertViewportNotClipped(scroll, decor)
        val laterViewport = viewport(scroll)
        val laterTrigger = compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
        val laterFeedback = compose.onNodeWithTag(errorTag).fetchSemanticsNode()
        assertTrue("The same notification button semantics node must remain mounted", laterTrigger.id == trigger.id)
        assertTrue("The same feedback semantics node must remain mounted", laterFeedback.id == feedback.id)
        assertTrue("The actual scroll viewport must keep the same window bounds", laterViewport == visible)
        val laterButtonBounds = laterTrigger.boundsInWindow
        val laterFeedbackBounds = laterFeedback.boundsInWindow
        assertTrue("The trigger must remain fully visible after the second drain", laterButtonBounds.width + 1f >= laterTrigger.size.width &&
            laterButtonBounds.height + 1f >= laterTrigger.size.height && laterButtonBounds.left >= laterViewport.left &&
            laterButtonBounds.right <= laterViewport.right && laterButtonBounds.top >= laterViewport.top &&
            laterButtonBounds.bottom <= laterViewport.bottom)
        assertTrue("The feedback must still follow its actual trigger after the second drain", laterFeedbackBounds.top >= laterButtonBounds.bottom)
        assertTrue("The feedback must remain fully visible after the second drain", laterFeedbackBounds.width + 1f >= laterFeedback.size.width &&
            laterFeedbackBounds.height + 1f >= laterFeedback.size.height && laterFeedbackBounds.left >= laterViewport.left &&
            laterFeedbackBounds.right <= laterViewport.right && laterFeedbackBounds.top >= laterViewport.top &&
            laterFeedbackBounds.bottom <= laterViewport.bottom)
        var afterGeometryX = 0
        var afterGeometryY = 0
        compose.runOnUiThread { afterGeometryX = scroll.scrollX; afterGeometryY = scroll.scrollY }
        assertTrue("Reading the later geometry must not move either scroll coordinate", afterGeometryX == settledX && afterGeometryY == settledY)
    }
}
