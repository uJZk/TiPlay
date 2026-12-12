package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Each surface accepts only its own host-selected, non-sensitive role. */
internal enum class NetworkFieldsRole(val surfaceId: String, val catalogId: String, val componentType: String) {
    LOCAL_FIELDS("local-network-fields", "urn:tiplay:local-network-fields:v1", "LocalNetworkFields"),
    LAN_FIELDS("lan-network-fields", "urn:tiplay:lan-network-fields:v1", "LanNetworkFields"),
}

/** Describes a host-local slot only; input values never enter these messages. */
internal fun networkFieldsMessages(role: NetworkFieldsRole): List<A2uiServerToClientMessage> = listOf(
    A2uiCreateSurfaceMessage(role.surfaceId, role.catalogId, shouldSendDataModel = false),
    A2uiUpdateComponentsMessage(role.surfaceId, listOf(
        A2uiComponentPayload(id = "root", type = role.componentType,
            properties = mapOf("role" to role.name)),
    )),
)

/** Mounts one host-owned native fields group without serializing its contents. */
internal class A2uiNetworkFieldsView(
    private val activity: Activity,
    private val role: NetworkFieldsRole,
    private val fields: LinearLayout,
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var disposed by mutableStateOf(false)
    val view = ComposeView(activity).apply {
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
                    val allowedRole = A2uiProperty.stringEnum(
                        key = "role", enumValues = listOf(role.name), required = true,
                        description = "Allowlisted host-local field group",
                    )
                    val fieldsComponent = object : A2uiComponent {
                        override val name = role.componentType
                        override val description = "Host-local network fields"
                        override val properties: List<A2uiProperty<*>> = listOf(allowedRole)
                        @Composable override fun A2uiComponentScope.Content(
                            properties: A2uiComponentProperties, modifier: Modifier,
                        ) {
                            if (properties[allowedRole] != role.name || disposed) return
                            AndroidView(factory = {
                                // A prior detached composition may still own the native view.
                                // Never steal it from an attached parent or echo its contents.
                                val oldParent = fields.parent
                                if (oldParent != null) {
                                    check(!fields.isAttachedToWindow) { "Network fields are still attached" }
                                    check(oldParent is ViewGroup) { "Unexpected network fields parent" }
                                    oldParent.removeView(fields)
                                }
                                BrowserNativeSettingsUi(activity).normalizeSpacing(fields, recursive = true)
                                fields
                            }, modifier = modifier.fillMaxWidth())
                        }
                    }
                    A2uiCatalog(catalogId = role.catalogId,
                        components = listOf(fieldsComponent), functions = emptyList(),
                        themeSchema = base.themeSchema, isInline = false)
                }
                val processor = remember(catalog) { processorFactory(catalog) }
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    networkFieldsMessages(role).forEach(processor::processMessage)
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    surfaces.firstOrNull()?.let { A2uiSurface(it) }
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        view.visibility = View.GONE
        view.disposeComposition()
    }
}
