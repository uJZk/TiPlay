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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiFirstUsePrimaryMultilingualTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private lateinit var oldConfiguration: Configuration
    private var oldScaledDensity = 0f
    private var oldFlags = 0
    private var oldLocales: LocaleList? = null

    @Suppress("DEPRECATION")
    @Before fun setup() {
        oldConfiguration = Configuration(app.resources.configuration)
        oldScaledDensity = app.resources.displayMetrics.scaledDensity
        oldFlags = app.applicationInfo.flags
        app.applicationInfo.flags = oldFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
        val locales = app.getSystemService(LocaleManager::class.java)
        oldLocales = locales.applicationLocales
        locales.applicationLocales = LocaleList.getEmptyLocaleList()
        AppLocale.save(app, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        val all = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }.distinct()
        shadowOf(app).grantPermissions(*all.toTypedArray())
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        app.getSharedPreferences("tiplay_permission_requests", 0).edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        app.resources.updateConfiguration(Configuration(app.resources.configuration).apply { fontScale = 2f }, app.resources.displayMetrics)
        app.resources.displayMetrics.scaledDensity = app.resources.displayMetrics.density * 2f
    }

    @Suppress("DEPRECATION")
    @After fun cleanup() {
        controller?.let { if (!it.get().isDestroyed) compose.runOnUiThread { it.pause().stop().destroy() } }
        if (::oldConfiguration.isInitialized) {
            app.resources.updateConfiguration(oldConfiguration, app.resources.displayMetrics)
            app.resources.displayMetrics.scaledDensity = oldScaledDensity
            app.applicationInfo.flags = oldFlags
        }
        oldLocales?.let { app.getSystemService(LocaleManager::class.java).applicationLocales = it }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun assertCompleteText(tag: String, text: String, expectedDirection: LayoutDirection, centered: Boolean) {
        val matcher = hasText(text, substring = true) and hasAnyAncestor(hasTestTag(tag)) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val node = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().single()
        val action = requireNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle { assertTrue(action(layouts)) }
        assertEquals(1, layouts.size)
        val layout = layouts.single()
        assertEquals(expectedDirection, layout.layoutInput.layoutDirection)
        assertTrue(kotlin.math.abs(layout.layoutInput.density.fontScale - 2f) < 0.01f)
        try {
            assertFalse(layout.hasVisualOverflow)
        } catch (failure: AssertionError) {
            val constraints = layout.layoutInput.constraints
            val widths = (0 until layout.lineCount).map { layout.getLineRight(it) - layout.getLineLeft(it) }
            throw AssertionError("RTL text metrics: size=${layout.size.width}x${layout.size.height}, " +
                "constraints=${constraints.minWidth},${constraints.maxWidth},${constraints.minHeight},${constraints.maxHeight}, " +
                "lines=${layout.lineCount}, widths=$widths, direction=${layout.layoutInput.layoutDirection}, " +
                "fontScale=${layout.layoutInput.density.fontScale}, " +
                "overflowWidth=${layout.didOverflowWidth}, overflowHeight=${layout.didOverflowHeight}", failure)
        }
        assertTrue(layout.lineCount > 0 && (0 until layout.lineCount).none(layout::isLineEllipsized))
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
        val root = compose.onNodeWithTag(tag).fetchSemanticsNode()
        val textBounds = node.boundsInWindow
        val rootBounds = root.boundsInWindow
        assertTrue("The actual text node must remain fully visible", textBounds.width + 1f >= node.size.width &&
            textBounds.height + 1f >= node.size.height)
        assertTrue("The complete text node must remain inside its actual control", textBounds.left >= rootBounds.left - 1f &&
            textBounds.top >= rootBounds.top - 1f && textBounds.right <= rootBounds.right + 1f &&
            textBounds.bottom <= rootBounds.bottom + 1f)
        for (line in 0 until layout.lineCount) {
            val left = layout.getLineLeft(line)
            val right = layout.getLineRight(line)
            assertTrue("Every rendered line must remain within text bounds", left >= -1f && right <= layout.size.width + 1f)
            if (centered) assertTrue("Every primary-button line must be centered",
                kotlin.math.abs((left + right) / 2f - layout.size.width / 2f) <= 1.5f)
        }
    }

    private fun assertLocalizedPrimary(language: String, expectedDirection: LayoutDirection) {
        val attempts = AtomicInteger()
        val correctOrder = AtomicBoolean(true)
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            it.get().openPermissionSettings = { intent ->
                val n = attempts.incrementAndGet()
                if (!((n == 1 && intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) ||
                    (n == 2 && intent.action == Settings.ACTION_SETTINGS))) correctOrder.set(false)
                throw ActivityNotFoundException()
            }
        }.setup()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus() &&
            compose.onAllNodes(hasTestTag("onboarding-primary-action")).fetchSemanticsNodes().size == 1 }
        assertEquals(language, activity.resources.configuration.locales[0].language)
        assertEquals(if (expectedDirection == LayoutDirection.Rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR,
            activity.resources.configuration.layoutDirection)
        assertTrue(kotlin.math.abs(activity.resources.configuration.fontScale - 2f) < 0.01f)
        val decor = activity.window.decorView
        val host = requireNotNull(decor.findViewWithTag<View>("onboarding_primary_action"))
        assertTrue(host.isAttachedToWindow && host.isShown && host.windowToken == decor.windowToken)
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        await { attempts.get() == 2 && compose.onAllNodes(hasTestTag("onboarding-primary-error")).fetchSemanticsNodes().size == 1 }
        assertTrue(correctOrder.get())
        compose.waitForIdle()
        val button = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("onboarding-primary-error").fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue("The real primary action must expose a click", button.config.contains(SemanticsActions.OnClick))
        assertTrue("The real primary action must be at least 48dp tall",
            button.size.height >= (48f * activity.resources.displayMetrics.density).toInt())
        val visible = Rect()
        assertTrue(decor.getGlobalVisibleRect(visible))
        val screen = IntArray(2); val window = IntArray(2)
        decor.getLocationOnScreen(screen); decor.getLocationInWindow(window)
        visible.offset(window[0] - screen[0], window[1] - screen[1])
        for (node in listOf(button, feedback)) {
            val bounds = node.boundsInWindow
            assertTrue(bounds.width + 1f >= node.size.width && bounds.height + 1f >= node.size.height)
            assertTrue(bounds.left >= visible.left && bounds.top >= visible.top && bounds.right <= visible.right && bounds.bottom <= visible.bottom)
        }
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertCompleteText("onboarding-primary-action", activity.getString(R.string.onboarding_grant_missing), expectedDirection, centered = true)
        assertCompleteText("onboarding-primary-error", activity.getString(R.string.settings_system_settings_unavailable), expectedDirection, centered = false)
        // A real permission change publishes the other primary action without replacing its semantics node.
        val buttonId = button.id
        compose.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh")
        }
        val finish = activity.getString(R.string.onboarding_finish)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and hasText(finish)).fetchSemanticsNodes().size == 1 }
        val finishButton = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        assertEquals("Changing permission state must retain the actual button node", buttonId, finishButton.id)
        assertTrue(finishButton.size.height >= (48f * activity.resources.displayMetrics.density).toInt())
        val finishBounds = finishButton.boundsInWindow
        assertTrue(finishBounds.width + 1f >= finishButton.size.width && finishBounds.height + 1f >= finishButton.size.height &&
            finishBounds.left >= visible.left && finishBounds.top >= visible.top && finishBounds.right <= visible.right && finishBounds.bottom <= visible.bottom)
        assertCompleteText("onboarding-primary-action", finish, expectedDirection, centered = true)
    }

    @Test @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun arabicPrimaryAndFeedbackFitAtTwoTimesText() = assertLocalizedPrimary("ar", LayoutDirection.Rtl)

    @Test @Config(qualifiers = "en-rUS-ldltr-w320dp-h480dp")
    fun englishPrimaryAndFeedbackFitAtTwoTimesText() = assertLocalizedPrimary("en", LayoutDirection.Ltr)

    @Test @Config(qualifiers = "zh-rCN-ldltr-w320dp-h480dp")
    fun chinesePrimaryAndFeedbackFitAtTwoTimesText() = assertLocalizedPrimary("zh", LayoutDirection.Ltr)
}
