package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.activity.ComponentDialog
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
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotExtraAddress
import java.net.Inet4Address
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A stable page owns the editor; addresses stay in local state, not the A2UI model. */
internal class A2uiHotspotEndpointEditor(
    private val activity: Activity,
    private val page: View,
    private val notifyPortChanged: () -> Unit = TeslaBrowserLink::onPortChanged,
    private val refreshCard: () -> Unit,
) {
    private val app = activity.applicationContext
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private var label by mutableStateOf("")
    private var entryFeedback by mutableStateOf<Int?>(null)
    private var dialog: ComponentDialog? = null
    private var session: Session? = null
    private var disposed = false
    // Pending work stays with the page, not a dialog. It is only retried by Save.
    private var addressSyncPending = false
    private var portNotificationPending = false
    private var unresolvedPartial = false
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) dispose()
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            // A detached page no longer owns this dialog, even while the Activity is paused.
            dialog?.dismiss()
        }
    }

    init {
        lifecycle?.addObserver(lifecycleObserver)
        page.addOnAttachStateChangeListener(attachment)
    }

    private class Session(address: Inet4Address, port: Int, initiallyInvalid: Boolean,
        partialFailure: Boolean, initialPortMismatch: Boolean) {
        var baselineAddress = address
        var baselinePort = port
        var text by mutableStateOf(TextFieldValue("${address.hostAddress}:$port"))
        var invalid by mutableStateOf(initiallyInvalid)
        var feedback by mutableStateOf<Int?>(when {
            partialFailure -> R.string.settings_hotspot_endpoint_partial_failure
            initialPortMismatch -> R.string.settings_hotspot_endpoint_port_mismatch
            else -> null
        })
        var hadPartialFailure by mutableStateOf(partialFailure)
    }

    fun row(text: String): View {
        label = text
        return ComposeView(activity).apply {
            tag = "hotspot_endpoint_entry"
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                BrowserLocalSurface(app, "hotspot-endpoint-entry", "LocalHotspotEndpointEntry") {
                    Column {
                        Button(onClick = ::open, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("hotspot-endpoint-entry")) { Text(label) }
                        entryFeedback?.let { message ->
                            Text(activity.getString(message), modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                                .testTag("hotspot-endpoint-entry-feedback")
                                .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    fun updateLabel(text: String) { label = text }

    private fun active() = !disposed && page.isAttachedToWindow && page.isShown && !activity.isFinishing &&
        !activity.isDestroyed && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    fun leavePage() { dialog?.dismiss() }

    fun dispose() {
        if (disposed) return
        disposed = true
        dialog?.dismiss()
        page.removeOnAttachStateChangeListener(attachment)
        lifecycle?.removeObserver(lifecycleObserver)
    }

    private fun open() {
        if (!active() || !activity.hasWindowFocus() || dialog != null) return
        if (!unresolvedPartial) entryFeedback = null
        var window: ComponentDialog? = null
        try {
            val address = HotspotExtraAddressSettings.address(app)
            val port = BrowserEndpointSettings.port(app)
            val method = HotspotExtraAddressSettings.method(app)
            val listeningPort = (TeslaBrowserLink.state as? TeslaBrowserLink.State.Listening)?.port
            val current = Session(address, port,
                BrowserEndpointSettings.parse("${address.hostAddress}:$port", port, method) == null,
                unresolvedPartial, listeningPort != null && listeningPort != port)
            val created = ComponentDialog(activity)
            window = created
            session = current
            dialog = created
            val content = ComposeView(activity).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent {
                    BrowserLocalSurface(app, "hotspot-endpoint-editor", "LocalHotspotEndpointEditor") {
                        Editor(current, created)
                    }
                }
            }
            created.setContentView(content)
            created.setOnDismissListener {
                if (dialog === created) {
                    if (unresolvedPartial) entryFeedback = R.string.settings_hotspot_endpoint_partial_failure
                    dialog = null; session = null
                }
            }
            created.show()
            created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        } catch (failure: Exception) {
            if (dialog === window) { dialog = null; session = null }
            try { window?.dismiss() } catch (dismissFailure: Exception) {
                if (dismissFailure is CancellationException) throw dismissFailure
            }
            if (failure is CancellationException) throw failure
            entryFeedback = if (unresolvedPartial) R.string.settings_hotspot_endpoint_partial_failure
                else R.string.settings_logs_action_failed
        }
    }

    @Composable private fun Editor(current: Session, window: ComponentDialog) {
        val method = HotspotExtraAddressSettings.method(app)
        val hint = if (method == HotspotAddressMethod.VPN) R.string.settings_browser_vpn_endpoint_hint
            else R.string.settings_browser_endpoint_hint
        val maxHeight = (LocalConfiguration.current.screenHeightDp - 64).coerceAtLeast(160).dp
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().testTag("hotspot-endpoint-dialog")) {
            Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()).padding(24.dp)) {
                Text(activity.getString(R.string.settings_hotspot_extra_address_value),
                    modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                Text(activity.getString(hint), Modifier.padding(top = 8.dp))
                OutlinedTextField(value = current.text, onValueChange = { next ->
                    if (session === current && dialog === window && active()) {
                        current.text = next
                        current.invalid = false
                        current.feedback = if (current.hadPartialFailure)
                            R.string.settings_hotspot_endpoint_partial_failure else null
                    }
                }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("hotspot-endpoint-input"),
                    label = { Text(activity.getString(R.string.settings_hotspot_extra_address_value)) },
                    placeholder = { Text("${HotspotExtraAddress.DEFAULT}:${current.baselinePort}") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true, isError = current.invalid)
                Button(onClick = { save(current, window) }, modifier = Modifier.fillMaxWidth()
                    .padding(top = 12.dp).heightIn(min = 48.dp).testTag("hotspot-endpoint-save")) {
                    Text(activity.getString(R.string.save))
                }
                current.feedback?.let { message -> Text(activity.getString(message),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("hotspot-endpoint-feedback")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (current.invalid || message == R.string.settings_hotspot_endpoint_partial_failure)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
                if (current.hadPartialFailure && current.feedback != R.string.settings_hotspot_endpoint_partial_failure) {
                    Text(activity.getString(R.string.settings_hotspot_endpoint_partial_failure),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                            .testTag("hotspot-endpoint-partial-warning")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { window.dismiss() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(activity.getString(if (current.hadPartialFailure) R.string.close else R.string.cancel))
                }
            }
        }
    }

    private fun save(current: Session, window: ComponentDialog) {
        if (!active() || session !== current || dialog !== window || !window.isShowing ||
            window.window?.decorView?.hasWindowFocus() != true) return
        try {
            val method = HotspotExtraAddressSettings.method(app)
            val endpoint = BrowserEndpointSettings.parse(current.text.text, current.baselinePort, method)
            if (endpoint == null) {
                current.invalid = true
                current.feedback = if (method == HotspotAddressMethod.VPN) R.string.settings_browser_vpn_endpoint_invalid
                    else R.string.settings_browser_endpoint_invalid
                return
            }
            // Unedited fields never overwrite an external update. Pending side effects
            // survive an error while this editor remains open for an explicit retry.
            if (endpoint.address != current.baselineAddress) {
                addressSyncPending = true
                HotspotExtraAddressSettings.saveAddress(app, endpoint.address)
            }
            if (endpoint.port != current.baselinePort) {
                val wasPending = portNotificationPending
                portNotificationPending = true
                if (!BrowserEndpointSettings.savePort(app, endpoint.port)) portNotificationPending = wasPending
            }
            if (addressSyncPending) {
                HotspotExtraAddressSettings.sync(app)
                addressSyncPending = false
            }
            // A previous editor may have closed after a partial save. A live
            // listener reporting a different port is enough to retry on Save.
            val listening = (TeslaBrowserLink.state as? TeslaBrowserLink.State.Listening)?.port
            val savedPort = BrowserEndpointSettings.port(app)
            if (listening != null && listening != savedPort) portNotificationPending = true
            if (portNotificationPending) {
                // A failed attempt might not have written a new port. Do not
                // restart a listener already using the actual saved value.
                if (listening != savedPort) notifyPortChanged()
                portNotificationPending = false
            }
            current.baselineAddress = HotspotExtraAddressSettings.address(app)
            current.baselinePort = BrowserEndpointSettings.port(app)
            current.text = TextFieldValue("${current.baselineAddress.hostAddress}:${current.baselinePort}")
            current.invalid = false
            refreshCard()
            unresolvedPartial = false
            entryFeedback = null
            current.hadPartialFailure = false
            current.feedback = R.string.settings_hotspot_endpoint_saved
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // A previous write may already have applied. Do not roll it back over
            // another writer; rebase against what is actually saved before retry.
            var canRefresh = false
            try {
                val savedAddress = HotspotExtraAddressSettings.address(app)
                val savedPort = BrowserEndpointSettings.port(app)
                current.baselineAddress = savedAddress
                current.baselinePort = savedPort
                canRefresh = true
            } catch (readFailure: Exception) {
                if (readFailure is CancellationException) throw readFailure
            }
            current.invalid = false
            unresolvedPartial = true
            current.hadPartialFailure = true
            current.feedback = R.string.settings_hotspot_endpoint_partial_failure
            if (canRefresh) {
                try { refreshCard() } catch (refreshFailure: Exception) {
                    if (refreshFailure is CancellationException) throw refreshFailure
                }
            }
        }
    }

}

/** Host-only browser content: values in the content never enter the A2UI model. */
@Composable internal fun BrowserLocalSurface(app: Context, id: String, type: String,
    processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
    content: @Composable () -> Unit) {
        val catalog = remember(id) {
            val defaults = materialA2uiBasicCatalogV1(
                image = MaterialA2uiBasicCatalogV1Defaults.image { _, _, _, _, _ -> },
                video = MaterialA2uiBasicCatalogV1Defaults.video { _, _, _ -> },
                audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer { _, _, _, _ -> },
                functions = A2uiBasicCatalogV1.Functions(app),
            )
            val component = object : A2uiComponent {
                override val name = type
                override val description = "Host-local browser control"
                override val properties: List<A2uiProperty<*>> = emptyList()
                @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
                    content()
                }
            }
            A2uiCatalog(catalogId = "urn:tiplay:$id:v1", components = listOf(component),
                functions = emptyList(), themeSchema = defaults.themeSchema, isInline = false)
        }
        val processor = remember(catalog) { processorFactory(catalog) }
        LaunchedEffect(processor) {
            launch(Dispatchers.Default) { processor.collectMessages() }
            processor.processMessage(A2uiCreateSurfaceMessage(id, catalog.id, shouldSendDataModel = false))
            processor.processMessage(A2uiUpdateComponentsMessage(id, listOf(A2uiComponentPayload("root", type, emptyMap()))))
        }
        val surfaces by processor.activeSurfaces.collectAsState()
        MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
            surfaces.firstOrNull()?.let { A2uiSurface(it) }
        }
}
