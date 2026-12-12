package com.shilapi.xcertplay

import android.app.Activity
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Displays the host's already-resolved status; the host remains the source of truth. */
internal class A2uiReceiverStatusView(activity: Activity) {
    var text by mutableStateOf("")

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            val catalog = remember(activity) { receiverStatusCatalog(activity) }
            val processor = remember(catalog) { A2uiMessageProcessor(catalogs = listOf(catalog)) }
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage("receiver-status", catalog.id))
                processor.processMessage(A2uiUpdateDataModelMessage("receiver-status", "/status", text))
                processor.processMessage(A2uiUpdateComponentsMessage("receiver-status", listOf(
                    A2uiComponentPayload(id = "root", type = "Text", properties = mapOf(
                        "text" to mapOf("path" to "/status"),
                    )),
                )))
                snapshotFlow { text }.collect { value ->
                    processor.processMessage(A2uiUpdateDataModelMessage("receiver-status", "/status", value))
                }
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                surfaces.firstOrNull()?.let { A2uiSurface(it) }
            }
        }
    }
}

/** The catalog renders the resolved A2UI Text value, not a second copy of host state. */
internal fun receiverStatusCatalog(activity: Activity): A2uiCatalog =
    materialA2uiBasicCatalogV1(
        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
        functions = A2uiBasicCatalogV1.Functions(activity),
        text = object : A2uiBasicCatalogV1.Text {
            @Composable override fun A2uiComponentScope.TypedContent(
                text: String, variant: A2uiBasicCatalogV1.Text.Variant,
                accessibility: A2uiBasicCatalogV1.AccessibilityAttributes?, modifier: Modifier,
            ) {
                Text(text, modifier = modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                    fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        },
    )
