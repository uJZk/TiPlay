package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.content.ContextWrapper
import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog

/** Wait for the actual dialog produced by an asynchronous A2UI action. */
internal fun awaitNewA2uiDialog(
    compose: ComposeTestRule,
    owner: Activity,
    matches: (AlertDialog) -> Boolean,
    click: () -> Unit,
): AlertDialog {
    val previous = ShadowAlertDialog.getLatestAlertDialog()
    click()
    var matched: AlertDialog? = null
    compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val candidate = ShadowAlertDialog.getLatestAlertDialog()
        var context = candidate?.context
        while (context is ContextWrapper && context !== owner) {
            val base = context.baseContext
            if (base === context) break
            context = base
        }
        if (candidate != null && candidate !== previous && candidate.isShowing && context === owner && matches(candidate)) {
            matched = candidate
        }
        matched != null
    }
    return requireNotNull(matched)
}
