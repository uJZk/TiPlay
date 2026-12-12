package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class UpdateDevelopmentUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var originalFlags = 0
    private lateinit var originalRunMode: CarPlayRunMode
    private var controller: ActivityController<DiPlayActivity>? = null

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        originalRunMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
    }
    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        app.applicationInfo.flags = originalFlags
        AirPlayPersistence.saveRunMode(app, originalRunMode)
    }

    private fun texts(view: View): Sequence<String> = sequence {
        if (view is TextView) yield(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(texts(view.getChildAt(i)))
    }

    @Test fun developmentAboutPageExplainsWhyUpdateControlsAreUnavailable() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about")).create().start().resume().visible()
        val screen = controller!!.get()
        var visible = texts(screen.window.decorView).toList()
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(screen.getString(R.string.settings_update_development_build))).fetchSemanticsNodes().size == 1
        }
        assertTrue(compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasText(screen.getString(R.string.update_check))).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasText(screen.getString(R.string.update_download))).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasText(screen.getString(R.string.update_install, ""))).fetchSemanticsNodes().isEmpty())
        assertFalse(visible.contains(screen.getString(R.string.update_check)))
        assertFalse(visible.contains(screen.getString(R.string.update_download)))
        assertFalse(visible.contains(screen.getString(R.string.update_install, "")))
        ReflectionHelpers.callInstanceMethod<Unit>(screen, "checkForUpdates")
        visible = texts(screen.window.decorView).toList()
        assertFalse(visible.contains(screen.getString(R.string.update_checking)))
        assertTrue(compose.onAllNodes(hasText(screen.getString(R.string.update_checking))).fetchSemanticsNodes().isEmpty())
    }
}
