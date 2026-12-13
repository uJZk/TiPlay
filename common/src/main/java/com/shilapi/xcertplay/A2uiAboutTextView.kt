package com.shilapi.xcertplay

import android.app.Activity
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Public product copy; no update paths, credentials or private host state enter this surface. */
internal data class AboutTextLine(val text: String, val variant: String)

internal class A2uiAboutTextView(
    private val activity: Activity,
    private val surfaceId: String,
    private val lines: List<AboutTextLine>,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    private val bodyTopPaddingDp: Int = 8,
    private val bodyBold: Boolean = false,
    private val bodyCentered: Boolean = false,
    private val card: Boolean = false,
) {
    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            val catalog = remember(activity, bodyTopPaddingDp, bodyBold, bodyCentered, card) {
                aboutTextCatalog(activity, bodyTopPaddingDp, bodyBold, bodyCentered, card)
            }
            val processor = remember(catalog) { processorFactory(catalog) }
            LaunchedEffect(processor) {
                launch(Dispatchers.Default) { processor.collectMessages() }
                processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id))
                lines.forEachIndexed { index, line ->
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/copy$index", line.text))
                }
                val children = lines.mapIndexed { index, line ->
                    A2uiComponentPayload(id = "text-$index", type = "Text", properties = mapOf(
                        "text" to mapOf("path" to "/copy$index"), "variant" to line.variant,
                    ))
                }
                processor.processMessage(A2uiUpdateComponentsMessage(surfaceId,
                    listOf(A2uiComponentPayload(id = "root", type = "Column", properties = mapOf(
                        "children" to children.map { it.id },
                    ))) + children))
            }
            val surfaces by processor.activeSurfaces.collectAsState()
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                surfaces.firstOrNull()?.let {
                    if (card) {
                        Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceVariant) {
                            androidx.compose.foundation.layout.Box(Modifier.padding(20.dp)) { A2uiSurface(it) }
                        }
                    } else A2uiSurface(it)
                }
            }
        }
    }
}

/** Text consumes the A2UI value and variant; only headings receive heading semantics. */
internal fun aboutTextCatalog(activity: Activity, bodyTopPaddingDp: Int = 8,
    bodyBold: Boolean = false, bodyCentered: Boolean = false, card: Boolean = false): A2uiCatalog {
    val ui = TiPlayNativeUi(activity)
    val body = ui.label("")
    val headingView = ui.label("", heading = true)
    val density = activity.resources.displayMetrics.scaledDensity
    val bodySize = body.textSize / density
    val headingSize = headingView.textSize / density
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
                val isHeading = variant == A2uiBasicCatalogV1.Text.Variant.H1 ||
                    variant == A2uiBasicCatalogV1.Text.Variant.H2 ||
                    variant == A2uiBasicCatalogV1.Text.Variant.H3
                val top = when (variant) {
                    A2uiBasicCatalogV1.Text.Variant.H1, A2uiBasicCatalogV1.Text.Variant.H3 -> 0.dp
                    A2uiBasicCatalogV1.Text.Variant.H2 -> 24.dp
                    else -> bodyTopPaddingDp.dp
                }
                val semantics = if (isHeading) Modifier.semantics { heading() } else Modifier
                val uiMode = LocalConfiguration.current.uiMode
                val colors = remember(activity, uiMode) {
                    val currentUi = TiPlayNativeUi(activity)
                    Color(currentUi.label("").currentTextColor) to Color(currentUi.label("", heading = true).currentTextColor)
                }
                Text(text, modifier = modifier.fillMaxWidth().padding(top = top).then(semantics),
                    fontSize = (if (card && variant == A2uiBasicCatalogV1.Text.Variant.H1) 26f
                        else if (isHeading) headingSize else bodySize).sp,
                    color = if (card) MaterialTheme.colorScheme.onSurfaceVariant
                        else if (isHeading) colors.second else colors.first,
                    fontWeight = if (variant == A2uiBasicCatalogV1.Text.Variant.H1 || (!isHeading && bodyBold))
                        FontWeight.Bold else FontWeight.Normal,
                    textAlign = if (!isHeading && bodyCentered) TextAlign.Center else null)
            }
        },
    )
}
