package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal enum class UpdateCheckFeedback { UP_TO_DATE, FAILED, AVAILABLE }

/** Fixed, local check result displayed immediately after its initiating button. */
internal class A2uiUpdateFeedbackView(
    activity: Activity,
    feedback: UpdateCheckFeedback,
    versionTag: String?,
    processorFactory: (A2uiCatalog) -> Processor,
    private val feedbackTag: String = "update-check-feedback",
    private val onReady: (() -> Unit)? = null,
) {
    private var disposed by mutableStateOf(false)
    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            if (!disposed) {
                val catalog = remember(activity) {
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
                                Surface(modifier = modifier.fillMaxWidth().padding(top = 8.dp)
                                    .testTag(feedbackTag).semantics { liveRegion = LiveRegionMode.Polite }
                                    .onGloballyPositioned { onReady?.invoke() },
                                    color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                                    Text(text, modifier = Modifier.padding(12.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        },
                    )
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(feedbackTag, catalog.id, shouldSendDataModel = false))
                    val message = when (feedback) {
                        UpdateCheckFeedback.UP_TO_DATE -> activity.getString(R.string.settings_update_no_available)
                        UpdateCheckFeedback.FAILED -> activity.getString(R.string.settings_update_check_failed)
                        UpdateCheckFeedback.AVAILABLE -> activity.getString(R.string.settings_update_available_version, requireNotNull(versionTag))
                    }
                    processor.processMessage(A2uiUpdateComponentsMessage(feedbackTag, listOf(
                        A2uiComponentPayload(id = "root", type = "Text", properties = mapOf("text" to message)),
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }
    fun dispose() {
        if (disposed) return
        disposed = true
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
