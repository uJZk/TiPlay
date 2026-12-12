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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Read-only progress owned by the host. Updates never enter the A2UI data model. */
internal class A2uiDownloadProgressView(
    private val activity: Activity,
    initialText: String,
    private val processorFactory: (A2uiCatalog) -> Processor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var disposed by mutableStateOf(false)
    var currentText: String by mutableStateOf(initialText)
        private set

    val view: ComposeView = ComposeView(activity).apply {
        tag = "about_download_progress"
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            if (!disposed) {
                // The state belongs to this composition, so a late callback from a
                // detached surface cannot mark its replacement as ready.
                val laidOutComponent = remember { mutableStateOf<Any?>(null) }
                val currentComponent = remember { mutableStateOf<Any?>(null) }
                val catalog = remember(activity, currentComponent, laidOutComponent) {
                    val base = materialA2uiBasicCatalogV1(
                        image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                        video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                        functions = A2uiBasicCatalogV1.Functions(activity),
                    )
                    val component = object : A2uiComponent {
                        override val name = "DownloadProgress"
                        override val description = "Local update download progress"
                        override val properties: List<A2uiProperty<*>> = emptyList()
                        @Composable override fun A2uiComponentScope.Content(
                            properties: A2uiComponentProperties, modifier: Modifier,
                        ) {
                            if (!disposed) {
                                val instance = remember { Any() }
                                DisposableEffect(instance) {
                                    currentComponent.value = instance
                                    laidOutComponent.value = null
                                    onDispose {
                                        if (currentComponent.value === instance) {
                                            currentComponent.value = null
                                            laidOutComponent.value = null
                                        }
                                    }
                                }
                                val contentModifier = if (laidOutComponent.value === instance) Modifier.testTag("about_download_progress")
                                    else Modifier.alpha(0f).clearAndSetSemantics {}
                                Text(currentText,
                                    modifier = modifier.fillMaxWidth().then(contentModifier).onGloballyPositioned {
                                        if (!disposed && currentComponent.value === instance) laidOutComponent.value = instance
                                    },
                                    color = progressForeground(activity), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    A2uiCatalog(catalogId = "urn:tiplay:download-progress:v1", components = listOf(component),
                        functions = emptyList(), themeSchema = base.themeSchema, isInline = false)
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("download-progress", catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateComponentsMessage("download-progress", listOf(
                        A2uiComponentPayload(id = "root", type = "DownloadProgress", properties = emptyMap()),
                    )))
                }
                key(processor) {
                    val surfaces by processor.activeSurfaces.collectAsState()
                    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                        Box(Modifier.fillMaxWidth()) {
                            // While the surface is loading, show the same state and one
                            // accessible label. Keep an invisible measured copy after it
                            // is ready to avoid a height change during the handoff.
                            val fallbackModifier = if (laidOutComponent.value != null) Modifier.alpha(0f).clearAndSetSemantics {}
                                else Modifier.testTag("about_download_progress")
                            Text(currentText, modifier = Modifier.fillMaxWidth().then(fallbackModifier),
                                color = progressForeground(activity), style = MaterialTheme.typography.bodyMedium)
                            surfaces.firstOrNull()?.let { A2uiSurface(it, loadingContent = {}) }
                        }
                    }
                }
            }
        }
    }

    fun update(text: String) {
        if (!disposed && currentText != text) currentText = text
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        view.visibility = View.GONE
        view.disposeComposition()
    }
}

/** Match the previous phone label's theme foreground, including day/night changes. */
@Composable
private fun progressForeground(activity: Activity): Color {
    val uiMode = LocalConfiguration.current.uiMode
    return remember(activity, uiMode) { Color(TiPlayNativeUi(activity).label("").currentTextColor) }
}
