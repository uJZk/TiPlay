package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserMainEntryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var originalFlags = 0

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        app.getSharedPreferences("diplay", 0).edit().clear().commit()
        app.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        CarPlayBackgroundSession.clear()
    }

    @After fun cleanup() {
        try {
            controller?.let {
                // Some cases stop at create(), while others resume the real Activity.
                DiagnosticLogActions.hostPaused(it.get())
                it.destroy()
            }
            CarPlayBackgroundSession.clear()
        } finally {
            RuntimeEnvironment.getApplication().applicationInfo.flags = originalFlags
        }
    }

    @Test fun legacyHomeIntentOpensTheUnifiedMainPageAndFinishesItsActivity() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "home")).create()
        assertMainEntry()
    }

    @Test fun restoredLegacyHomeCannotBringBackTheThreeButtonPage() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "home")).create(Bundle().apply { putString("page", "home") })
        assertMainEntry()
    }

    @Test fun phoneAboutShowsChannelAndManualUpdateCheck() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "about")).create().start().resume().visible()
        val screen = controller!!.get()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(screen.getString(R.string.settings_update_channel))).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText(screen.getString(R.string.settings_update_explanation))).fetchSemanticsNodes().size == 1
        }
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        val title = compose.onNodeWithText(screen.getString(R.string.settings_update_channel)).fetchSemanticsNode()
        val explanation = compose.onNodeWithText(screen.getString(R.string.settings_update_explanation)).fetchSemanticsNode()
        assertTrue(hasText(screen.getString(R.string.settings_update_channel) + " · ", substring = true).matches(channel))
        assertTrue(title.config.contains(SemanticsProperties.Heading))
        assertFalse(explanation.config.contains(SemanticsProperties.Heading))
        assertTrue(title.boundsInWindow.bottom <= channel.boundsInWindow.top)
        assertTrue(channel.boundsInWindow.bottom <= explanation.boundsInWindow.top)
        compose.onNodeWithText(screen.getString(R.string.update_check)).assertExists()
    }

    @Test fun phoneAboutShowsLocalizedUpdateGuidanceAndManualCheck() {
        val app = RuntimeEnvironment.getApplication()
        AppLocale.save(app, AppLocale.SIMPLIFIED_CHINESE)
        try {
            controller = Robolectric.buildActivity(DiPlayActivity::class.java,
                Intent().putExtra("page", "about")).create().start().resume().visible()
            val screen = controller!!.get()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasText(screen.getString(R.string.settings_update_explanation))).fetchSemanticsNodes().size == 1
            }
            val guidance = screen.getString(R.string.settings_update_explanation)
            assertTrue(guidance.contains("连接互联网"))
            assertTrue(guidance.contains("稍后重试"))
            compose.onNodeWithText(guidance).assertExists()
            compose.onNodeWithText(screen.getString(R.string.update_check)).assertExists()
        } finally { AppLocale.save(app, AppLocale.SYSTEM) }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    @Test fun returningFromAboutGoesToTheUnifiedMainPage() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "about")).create()
        assertFalse(controller!!.get().isFinishing)
        ReflectionHelpers.callInstanceMethod<Unit>(controller!!.get(), "navigateBack")
        assertMainEntry()
    }

    @Test fun launcherDeliveredToABrowserPageDoesNotLeaveAnExtraActivity() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "about")).create()
        ReflectionHelpers.callInstanceMethod<Unit>(controller!!.get(), "onNewIntent",
            ReflectionHelpers.ClassParameter(Intent::class.java,
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)))
        assertMainEntry()
    }

    private fun assertMainEntry() {
        val screen = controller!!.get()
        assertTrue(screen.isFinishing)
        val next = shadowOf(screen).nextStartedActivity
        assertEquals(CarPlayHostActivity::class.java.name, next.component!!.className)
        assertTrue(next.getBooleanExtra(CarPlaySettingsNavigation.MAIN, false))
    }
}
