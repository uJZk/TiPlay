package com.shilapi.xcertplay

import android.app.Dialog
import android.os.Looper
import android.view.View
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performClick
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Scope assertions to the presented window, not another resumed host. */
internal class DiagnosticOutcomeComposeProbe(private val compose: ComposeTestRule) {
    private fun inDialog(dialog: Dialog) = SemanticsMatcher("belongs to the selected outcome dialog") { node ->
        val decor = dialog.window?.decorView
        var current = node.root as? View
        var found = false
        while (current != null) {
            if (current === decor) { found = true; break }
            current = current.parent as? View
        }
        found
    }

    private fun count(dialog: Dialog, tag: String) = compose.onAllNodes(
        hasTestTag(tag) and inDialog(dialog), useUnmergedTree = true,
    ).fetchSemanticsNodes().size

    fun await(condition: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    fun hasTag(dialog: Dialog, tag: String): Boolean = count(dialog, tag) > 0

    fun dialog(): ComponentDialog {
        await { ShadowDialog.getShownDialogs().any { it is ComponentDialog && it.isShowing && count(it, "diagnostic-error-dialog") == 1 } }
        return ShadowDialog.getShownDialogs().last { it is ComponentDialog && it.isShowing && count(it, "diagnostic-error-dialog") == 1 } as ComponentDialog
    }

    fun assertMessage(dialog: Dialog, text: String) {
        compose.onNode(hasTestTag("diagnostic-error-message") and inDialog(dialog), useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(text)
    }

    fun clickClose(dialog: Dialog) {
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { dialog.isShowing && decor.hasWindowFocus() && count(dialog, "diagnostic-error-close") == 1 }
        compose.onNode(hasTestTag("diagnostic-error-close") and inDialog(dialog), useUnmergedTree = true)
            .assertIsDisplayed().performClick()
    }

    fun close(dialog: Dialog) {
        clickClose(dialog)
        await { !dialog.isShowing }
    }
}
