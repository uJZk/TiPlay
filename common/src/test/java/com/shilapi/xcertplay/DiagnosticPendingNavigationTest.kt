package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w360dp-h640dp")
class DiagnosticPendingNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun pendingEntryOpensRealAdvancedActivityAndClaimsResult() {
        val firstController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val first = firstController.get()
        first.setTheme(R.style.Theme_TiPlayNative)
        DiagnosticLogActions.hostResumed(first)
        assertTrue(DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP,
            target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> null })
        await { !DiagnosticLogActions.busy && DiagnosticLogActions.hasPendingSwitchOutcome() }
        val page = BrowserMainSettingsMenu(first, BrowserConnectionDraft.load(first), {}, {}, {},
            openPendingDiagnostic = { id -> first.startActivity(CarPlaySettingsNavigation.pendingDiagnosticIntent(first, id)) })
        var nextController: org.robolectric.android.controller.ActivityController<DiPlayActivity>? = null
        try {
            first.setContentView(page.view)
            val label = first.getString(R.string.settings_diagnostic_pending)
            await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            val entry = compose.onNodeWithText(label).fetchSemanticsNode()
            assertEquals(Role.Button, entry.config[SemanticsProperties.Role])
            assertTrue("The pending entry must be at the page top", entry.positionInWindow.y < first.resources.displayMetrics.heightPixels / 2f)
            compose.onNodeWithText(label).performClick()
            // A2UI dispatches the action asynchronously through its processor.
            await { shadowOf(first).peekNextStartedActivity() != null }
            val intent = shadowOf(first).nextStartedActivity
            assertEquals(DiPlayActivity::class.java.name, intent.component!!.className)
            assertEquals(SettingsCategory.ADVANCED, CarPlaySettingsNavigation.category(intent))
            assertEquals(DiagnosticLogActions.pendingSwitchOutcomeId(), intent.getLongExtra(CarPlaySettingsNavigation.SHOW_PENDING_DIAGNOSTIC, -1L))
            DiagnosticLogActions.hostPaused(first)
            firstController.pause()
            val next = Robolectric.buildActivity(DiPlayActivity::class.java, intent).setup()
            nextController = next
            await { compose.onAllNodes(hasText(next.get().getString(R.string.settings_capture_cleared))).fetchSemanticsNodes().size == 1 }
            val result = compose.onNodeWithTag("diagnostic-capture-feedback").fetchSemanticsNode()
            val top = result.positionInWindow.y
            assertTrue("The requested result should be in the new viewport", top >= 0 && top + result.size.height <= next.get().window.decorView.height)
            compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
            await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
        } finally {
            nextController?.let { it.get().finish(); it.pause().stop().destroy() }
            page.dispose()
            DiagnosticLogActions.hostPaused(first)
            first.finish()
        }
    }
}
