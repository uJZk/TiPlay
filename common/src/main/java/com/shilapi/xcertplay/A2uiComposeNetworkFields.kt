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
import androidx.a2ui.model.processor.A2uiMessageProcessor as CoreMessageProcessor
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal enum class NetworkInput { SSID, PASSWORD }

/** Only local action state and resource identifiers; credentials never enter the A2UI model. */
internal class ComposeLocalHotspotAction(val label: Int, val onClick: () -> Unit) {
    var busy by mutableStateOf(false)
    var status by mutableStateOf<Int?>(null)
}

/** Host-owned, observable draft. Never serialise or log this object. */
internal class ComposeNetworkFieldsState(
    ssid: String,
    password: String,
    security: ManualHotspotSecurity,
    private val nameChanged: (String) -> Unit,
    private val passwordChanged: (String) -> Unit,
    private val securityChanged: (ManualHotspotSecurity) -> Unit,
    val focusLost: (NetworkInput) -> Unit,
    private val acceptInput: () -> Boolean = { true },
    private val credentialsChanged: ((String, String) -> Unit)? = null,
) : HotspotEditableFields {
    var name by mutableStateOf(TextFieldValue(ssid))
        private set
    var passphrase by mutableStateOf(TextFieldValue(password))
        private set
    var security by mutableStateOf(security)
        private set
    var nameError by mutableStateOf<String?>(null)
        private set
    var passwordError by mutableStateOf<String?>(null)
        private set
    var editRevision = 0L
        private set

    override fun ssid() = name.text
    override fun password() = passphrase.text
    override fun setSsid(value: String) = editName(TextFieldValue(value, TextRange(value.length)))
    override fun setPassword(value: String) = editPassword(TextFieldValue(value, TextRange(value.length)))

    fun editName(value: TextFieldValue) {
        if (!acceptInput()) return
        val changed = name.text != value.text
        name = value
        if (changed) { editRevision++; nameError = null; nameChanged(value.text) }
    }
    fun editPassword(value: TextFieldValue) {
        if (!acceptInput()) return
        val changed = passphrase.text != value.text
        passphrase = value
        if (changed) { editRevision++; passwordError = null; passwordChanged(value.text) }
    }
    /** Apply one complete local read as a pair, using a single host callback. */
    fun applyCredentials(ssid: String, password: String) {
        if (!acceptInput()) return
        val nameChanged = name.text != ssid
        val passwordChanged = passphrase.text != password
        if (!nameChanged && !passwordChanged) return
        name = TextFieldValue(ssid, TextRange(ssid.length))
        passphrase = TextFieldValue(password, TextRange(password.length))
        editRevision++
        nameError = null
        passwordError = null
        val applyPair = credentialsChanged
        if (applyPair != null) applyPair(ssid, password)
        else {
            if (nameChanged) this.nameChanged(ssid)
            if (passwordChanged) this.passwordChanged(password)
        }
    }

    fun chooseSecurity(value: ManualHotspotSecurity) {
        if (!acceptInput()) return
        security = value
        // Re-selecting the current mode also lets the host flush a valid pending edit.
        securityChanged(value)
    }
    fun showErrors(name: String?, password: String?) {
        nameError = name
        passwordError = password
    }
}

/** Local A2UI slot: credentials are rendered from host state, never from A2UI messages. */
internal class A2uiComposeNetworkFields(
    private val activity: Activity,
    private val role: NetworkFieldsRole,
    private val fields: ComposeNetworkFieldsState,
    private val localAction: ComposeLocalHotspotAction? = null,
    private val onReadyChanged: (Boolean) -> Unit = {},
    private val processorFactory: (A2uiCatalog) -> CoreMessageProcessor = { A2uiMessageProcessor(catalogs = listOf(it)) },
) {
    private var disposed by mutableStateOf(false)
    private var visibilityEpoch by mutableStateOf(0L)
    private var activeBinding: Any? = null
    val view: ComposeView = ComposeView(activity).apply {
        val host = this
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                if (activeBinding != null) { activeBinding = null; onReadyChanged(false) }
            }
        })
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
                    val allowedRole = A2uiProperty.stringEnum(key = "role", enumValues = listOf(role.name), required = true,
                        description = "Allowlisted host-local field group")
                    val component = object : A2uiComponent {
                        override val name = role.componentType
                        override val description = "Host-local Compose network fields"
                        override val properties: List<A2uiProperty<*>> = listOf(allowedRole)
                        @Composable override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
                            if (properties[allowedRole] != role.name || disposed) return
                            val binding = remember(visibilityEpoch) { Any() }
                            DisposableEffect(binding) {
                                activeBinding = binding
                                if (host.isAttachedToWindow) onReadyChanged(true)
                                onDispose {
                                    if (activeBinding === binding) { activeBinding = null; onReadyChanged(false) }
                                }
                            }
                            NetworkFieldsForm(activity, role, fields, localAction, modifier) {
                                !disposed && activeBinding === binding && host.isAttachedToWindow && host.isShown &&
                                    !activity.isFinishing && !activity.isDestroyed
                            }
                        }
                    }
                    A2uiCatalog(catalogId = role.catalogId, components = listOf(component), functions = emptyList(),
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

    fun canAcceptInput(): Boolean = !disposed && activeBinding != null && view.isAttachedToWindow && view.isShown &&
        !activity.isFinishing && !activity.isDestroyed

    /** Retire callbacks immediately when this surface or an ancestor becomes invisible. */
    fun visibilityLost() {
        if (disposed || activeBinding == null) return
        activeBinding = null
        onReadyChanged(false)
        visibilityEpoch++
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        if (activeBinding != null) { activeBinding = null; onReadyChanged(false) }
        view.visibility = View.GONE
        view.disposeComposition()
    }
}

@Composable
private fun NetworkFieldsForm(activity: Activity, role: NetworkFieldsRole, fields: ComposeNetworkFieldsState,
    localAction: ComposeLocalHotspotAction?, modifier: Modifier, canInteract: () -> Boolean) {
    var nameFocused by remember { mutableStateOf(false) }
    var passwordFocused by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    val options = listOf(
        ManualHotspotSecurity.OPEN to R.string.open,
        ManualHotspotSecurity.WPA2 to R.string.wpa2,
        ManualHotspotSecurity.WPA3_TRANSITION to R.string.wpa3_transition,
        ManualHotspotSecurity.WPA3 to R.string.wpa3,
    )
    Column(modifier.fillMaxWidth()) {
        if (role == NetworkFieldsRole.LOCAL_FIELDS && localAction != null) {
            Button(onClick = { if (canInteract()) localAction.onClick() }, enabled = !localAction.busy,
                modifier = Modifier.testTag("network-hotspot-read")) {
                Text(activity.getString(localAction.label))
            }
            localAction.status?.let { Text(activity.getString(it)) }
        }
        OutlinedTextField(value = fields.name, onValueChange = { if (canInteract()) fields.editName(it) },
            label = { Text(activity.getString(if (role == NetworkFieldsRole.LOCAL_FIELDS) R.string.hotspot_ssid else R.string.existing_wifi_ssid)) },
            singleLine = true, isError = fields.nameError != null,
            supportingText = { fields.nameError?.let { Text(it) } },
            modifier = Modifier.fillMaxWidth().testTag("network-ssid").onFocusChanged {
                if (nameFocused && !it.isFocused && canInteract()) fields.focusLost(NetworkInput.SSID)
                nameFocused = it.isFocused
            })
        Box {
            Button(onClick = { if (canInteract()) menuExpanded = true }, modifier = Modifier.testTag("network-security")) {
                Text(activity.getString(R.string.security) + " · " + activity.getString(options.first { it.first == fields.security }.second))
            }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                options.forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(activity.getString(label)) }, onClick = {
                        menuExpanded = false
                        if (canInteract()) fields.chooseSecurity(value)
                    }, modifier = Modifier.testTag("network-security-${value.name}"))
                }
            }
        }
        if (fields.security != ManualHotspotSecurity.OPEN) {
            OutlinedTextField(value = fields.passphrase, onValueChange = { if (canInteract()) fields.editPassword(it) },
                label = { Text(activity.getString(R.string.hotspot_password)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(), isError = fields.passwordError != null,
                supportingText = { fields.passwordError?.let { Text(it) } },
                modifier = Modifier.fillMaxWidth().testTag("network-password").onFocusChanged {
                    if (passwordFocused && !it.isFocused && canInteract()) fields.focusLost(NetworkInput.PASSWORD)
                    passwordFocused = it.isFocused
                })
        }
    }
}
