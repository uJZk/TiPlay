package com.shilapi.xcertplay

import android.app.Activity
import android.widget.TextView
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** A private browser address stays in local state and is never an A2UI value or event. */
internal class A2uiBrowserSelectableText(activity: Activity, private val id: String, initial: String,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) }) {
    private var value by mutableStateOf(initial)
    private val reference = TextView(activity)
    private val textColor = Color(reference.currentTextColor)
    private val textSize = (reference.textSize / activity.resources.displayMetrics.scaledDensity).sp

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            BrowserLocalSurface(activity.applicationContext, this@A2uiBrowserSelectableText.id, "LocalBrowserSelectableText", processorFactory) {
                SelectionContainer {
                    Text(value, modifier = Modifier.fillMaxWidth().testTag(this@A2uiBrowserSelectableText.id),
                        color = textColor, fontSize = textSize, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    fun update(text: String) { value = text }
}
