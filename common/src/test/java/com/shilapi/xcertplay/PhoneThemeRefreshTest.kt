package com.shilapi.xcertplay

import android.app.Activity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import com.shilapi.xcertplay.host.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "notnight")
class PhoneThemeRefreshTest {
    @Test fun recoloringKeepsTheCurrentEditorAndAppliesTheNewTheme() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setTheme(R.style.Theme_TiPlayNative)
            val ui = TiPlayNativeUi(activity)
            val scroll = ScrollView(activity)
            val content = LinearLayout(activity)
            val editor = EditText(activity).apply { setText("unfinished draft"); setSelection(4) }
            content.addView(editor)
            scroll.addView(content)
            ui.refreshColors(scroll)
            val lightBackground = ui.background
            RuntimeEnvironment.setQualifiers("+night")
            activity.theme.applyStyle(R.style.Theme_TiPlayNative, true)
            ui.refreshColors(scroll)
            assertNotEquals(lightBackground, ui.background)
            assertEquals(EditText(activity).currentTextColor, editor.currentTextColor)
            assertEquals("unfinished draft", editor.text.toString())
            assertEquals(4, editor.selectionStart)
            assertEquals(editor, content.getChildAt(0))
        } finally {
            controller.pause().stop().destroy()
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }
}
