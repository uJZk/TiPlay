package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Local, read-only A2UI surface. The custom component reads the host's Compose
 * state; notice text is not duplicated into an A2UI data model or sent remotely.
 */
internal class A2uiPageHintsView(
    activity: Activity,
    private val processorFactory: (A2uiCatalog) -> Processor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    private val onLayoutReady: (Long) -> Unit = {},
) {
    private var disposed by mutableStateOf(false)
    // Kept by the host across composition disposal on detach, so a delayed
    // reattachment does not shrink the page and clamp the user's scroll.
    private var measuredHeight by mutableStateOf(0)
    private var revision by mutableStateOf(0L)
    private var committedRevision = -1L

    fun currentRevision(): Long = revision
    fun isLayoutReady(expectedRevision: Long): Boolean = !disposed && revision == expectedRevision &&
        if (messages.isEmpty()) view.visibility == View.GONE else
            committedRevision == expectedRevision && view.isAttachedToWindow && view.isShown && view.height > 0
    var messages: List<Pair<String, String>> by mutableStateOf(emptyList())
        private set

    val view = ComposeView(activity).apply {
        tag = "connection_hints"
        visibility = View.GONE
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            if (!disposed) {
                val catalog = remember(activity) {
                    val base = materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                    )
                    val component = object : A2uiComponent {
                        override val name = "PageHints"
                        override val description = "Ordered page notices"
                        override val properties: List<A2uiProperty<*>> = emptyList()
                        @Composable override fun A2uiComponentScope.Content(
                            properties: A2uiComponentProperties, modifier: Modifier,
                        ) {
                            if (disposed) return
                            // The host owns this read-only state. A retired processor cannot
                            // substitute a delayed data model for the latest notice list.
                            val current = messages
                            val currentRevision = revision
                            // The enclosing page uses the Android theme background; use
                            // the matching theme text color and re-resolve on config changes.
                            val uiMode = LocalConfiguration.current.uiMode
                            val foreground = remember(activity, uiMode) {
                                Color(TiPlayNativeUi(activity).label("").currentTextColor)
                            }
                            Column(modifier.fillMaxWidth().onSizeChanged {
                                if (!disposed && messages.isNotEmpty()) this@A2uiPageHintsView.measuredHeight = it.height
                            }.onGloballyPositioned {
                                if (!disposed && current.isNotEmpty() && revision == currentRevision && messages == current) {
                                    committedRevision = currentRevision
                                    onLayoutReady(currentRevision)
                                }
                            }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((cause, message) in current) {
                                    Text(message, modifier = Modifier.testTag("connection_hint:$cause")
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                        color = foreground, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    A2uiCatalog(catalogId = "urn:tiplay:page-hints:v1", components = listOf(component),
                        functions = emptyList(), themeSchema = base.themeSchema, isInline = false)
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("page-hints", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("page-hints", listOf(
                        A2uiComponentPayload(id = "root", type = "PageHints", properties = emptyMap()),
                    )))
                }
                // Every processor owns an independent surface stream.
                // Recreate the observation and UI when the processor changes.
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        // Reattachment can measure before the processor has recreated its
                        // surface. Keep the previous height from the very first frame;
                        // the placeholder adds no semantics or stale text.
                        val retained = with(LocalDensity.current) { this@A2uiPageHintsView.measuredHeight.toDp() }
                        Box(Modifier.fillMaxWidth()) {
                            Box(Modifier.fillMaxWidth().height(retained))
                            // The retained placeholder owns the interim height. The SDK's
                            // default loading indicator could otherwise enlarge the page.
                            surfaces.firstOrNull()?.let { A2uiSurface(it, loadingContent = {}) }
                        }
                    }
                }
            }
        }
    }

    fun update(messages: List<Pair<String, String>>) {
        if (disposed) return
        val next = messages.toList()
        if (this.messages != next) revision++
        this.messages = next
        if (messages.isEmpty()) measuredHeight = 0
        view.visibility = if (messages.isEmpty()) View.GONE else View.VISIBLE
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        measuredHeight = 0
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
