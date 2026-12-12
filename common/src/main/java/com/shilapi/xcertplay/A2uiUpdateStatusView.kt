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
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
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
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Fixed, localized update states. */
internal enum class UpdateStaticStatus {
    CHECKING,
    VERIFYING,
}

internal class A2uiUpdateStatusView private constructor(
    private val activity: Activity,
    private val localizedText: String,
    private val surfaceId: String,
    private val textTag: String,
    private val processorFactory: (A2uiCatalog) -> Processor,
    private val onReady: (() -> Unit)?,
) {
    constructor(
        activity: Activity,
        status: UpdateStaticStatus,
        processorFactory: (A2uiCatalog) -> Processor = { A2uiMessageProcessor(catalogs = listOf(it)) },
        onReady: (() -> Unit)? = null,
    ) : this(
        activity,
        activity.getString(when (status) {
            UpdateStaticStatus.CHECKING -> R.string.update_checking
            UpdateStaticStatus.VERIFYING -> R.string.update_verifying
        }),
        STATUS_SURFACE_ID,
        STATUS_SURFACE_ID,
        processorFactory,
        onReady,
    )

    private var disposed by mutableStateOf(false)

    val view: ComposeView = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            // A terminal dispose also prevents a later attach/createComposition from
            // recreating the processor or restarting its message consumer.
            if (!disposed) {
                val catalog = remember(activity) { updateStatusCatalog(activity, onReady, textTag) }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage(surfaceId, catalog.id, shouldSendDataModel = false))
                    processor.processMessage(A2uiUpdateDataModelMessage(surfaceId, "/status", localizedText))
                    processor.processMessage(A2uiUpdateComponentsMessage(surfaceId, listOf(
                        A2uiComponentPayload(id = "root", type = "Text", properties = mapOf(
                            "text" to mapOf("path" to "/status"),
                        )),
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

    companion object {
        private const val STATUS_SURFACE_ID = "about-update-status"
        private const val SAVED_PATH_SURFACE_ID = "about-update-saved-path"

        /** Local-only path display: this surface contains no action and never sends its model. */
        fun savedPath(
            activity: Activity,
            path: String,
            processorFactory: (A2uiCatalog) -> Processor = { A2uiMessageProcessor(catalogs = listOf(it)) },
        ): A2uiUpdateStatusView = A2uiUpdateStatusView(
            activity, activity.getString(R.string.update_saved_to, path),
            SAVED_PATH_SURFACE_ID, SAVED_PATH_SURFACE_ID, processorFactory, null,
        )
    }
}

/** Render the A2UI-resolved status with the Material 3 catalog. */
private fun updateStatusCatalog(activity: Activity, onReady: (() -> Unit)?, textTag: String): A2uiCatalog =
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
                with(MaterialA2uiBasicCatalogV1Defaults.text) {
                    this@TypedContent.TypedContent(
                        text, variant, accessibility,
                        modifier.testTag(textTag).onGloballyPositioned { onReady?.invoke() },
                    )
                }
            }
        },
    )
