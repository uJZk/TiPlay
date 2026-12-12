package com.shilapi.xcertplay

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiDiagnosticFeedbackLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var surface: A2uiDiagnosticSwitchView
    private var checked = false
    private var changes = 0
    private val label get() = activity.getString(R.string.settings_debug_logging)
    private val message get() = activity.getString(R.string.settings_logs_action_failed)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        surface = A2uiDiagnosticSwitchView(activity, read = { checked }, isBusy = { false }, change = {
            checked = it
            changes++
            surface.showFeedback(R.string.settings_logs_action_failed)
        })
        activity.setContentView(surface.view)
        await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 && token() != null }
    }

    @After fun cleanup() { compose.runOnIdle { surface.dispose(); controller.pause().stop().destroy() } }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        // Synchronize Compose recomposition as well as Android main-loop work.
        runCatching { compose.onAllNodes(hasText("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }
    private fun token() = A2uiDiagnosticSwitchView::class.java.getDeclaredField("activeToken")
        .apply { isAccessible = true }.get(surface)
    private fun oldToggle(): () -> Unit {
        val oldToken = requireNotNull(token())
        val updater = A2uiDiagnosticSwitchView::class.java.getDeclaredField("activeUpdater")
            .apply { isAccessible = true }.get(surface)
        val method = A2uiDiagnosticSwitchView::class.java.declaredMethods.single { it.name == "toggle" }
            .apply { isAccessible = true }
        return { method.invoke(surface, oldToken, updater, false, surface.view); Unit }
    }

    private fun assertRetired(transition: () -> Unit) {
        val oldToken = requireNotNull(token())
        val old = oldToggle()
        compose.onNodeWithText(label).performClick()
        await { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { checked = false; changes = 0; transition() }
        await { token() != null && token() !== oldToken }
        assertTrue(compose.onAllNodes(hasText(message)).fetchSemanticsNodes().isEmpty())
        compose.runOnIdle { old() }
        assertFalse(checked)
        assertEquals(0, changes)
        compose.onNodeWithText(label).performClick()
        await { checked && changes == 1 }
    }

    @Test fun hiddenAndReshownRetiresFeedbackAndOldToggle() = assertRetired {
        surface.visibilityLost()
        surface.view.visibility = View.GONE
        surface.view.visibility = View.VISIBLE
    }

    @Test fun pauseAndResumeRetiresFeedbackAndOldToggle() = assertRetired {
        controller.pause()
        controller.resume()
    }
}
