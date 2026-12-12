package com.shilapi.xcertplay

import android.app.Activity
import android.widget.TextView
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Renders the host's count of missing runtime permissions, never permission decisions. */
internal class A2uiPermissionSummaryView(
    private val activity: Activity,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    var text by mutableStateOf("")

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            val catalog = remember(activity) { permissionSummaryCatalog(activity) }
            val processor = remember(catalog) { processorFactory(catalog) }
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage("permission-summary", catalog.id))
                processor.processMessage(A2uiUpdateDataModelMessage("permission-summary", "/summary", text))
                processor.processMessage(A2uiUpdateComponentsMessage("permission-summary", listOf(
                    A2uiComponentPayload(id = "root", type = "Text", properties = mapOf(
                        "text" to mapOf("path" to "/summary"),
                    )),
                )))
                snapshotFlow { text }.collect { current ->
                    processor.processMessage(A2uiUpdateDataModelMessage("permission-summary", "/summary", current))
                }
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                surfaces.firstOrNull()?.let { A2uiSurface(it) }
            }
        }
    }
}

/** Match the existing native summary's body style and ordinary text semantics. */
internal fun permissionSummaryCatalog(activity: Activity): A2uiCatalog {
    val native = TextView(activity)
    val bodySize = native.textSize / activity.resources.displayMetrics.scaledDensity
    val bodyColor = Color(native.currentTextColor)
    return materialA2uiBasicCatalogV1(
        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
        functions = A2uiBasicCatalogV1.Functions(activity),
        text = object : A2uiBasicCatalogV1.Text {
            @Composable override fun A2uiComponentScope.TypedContent(
                text: String, variant: A2uiBasicCatalogV1.Text.Variant,
                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?, modifier: Modifier,
            ) {
                Text(text, modifier = modifier, fontSize = bodySize.sp, color = bodyColor)
            }
        },
    )
}
