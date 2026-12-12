package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiComposeNetworkFieldsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val messages = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val errors = CopyOnWriteArrayList<A2uiClientErrorMessage>()
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private val focusLost = mutableListOf<NetworkInput>()
    private var nameChanges = 0
    private var passwordChanges = 0
    private var securityChanges = 0

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        ShadowLog.clear()
    }
    @After fun cleanup() {
        compose.runOnIdle { activity.setContentView(TextView(activity)); activity.finish(); controller.pause().stop().destroy() }
        scope.cancel()
    }

    private fun processor(catalog: A2uiCatalog): Processor {
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
        scope.launch(start = CoroutineStart.UNDISPATCHED) { actual.outboundEvents.collect { outbound.add(it) } }
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) { messages.add(message); actual.processMessage(message) }
            override fun processError(error: A2uiClientErrorMessage) { errors.add(error); actual.processError(error) }
        }
    }
    private fun fields() = ComposeNetworkFieldsState("fixture-name", "fixture-pass", ManualHotspotSecurity.WPA2,
        nameChanged = { nameChanges++ }, passwordChanged = { passwordChanges++ }, securityChanged = { securityChanges++ },
        focusLost = { focusLost.add(it) })
    private fun awaitTag(tag: String) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1
    }

    @Test fun bothRolesRenderEditAndSwitchSecurityWithoutExportingCredentials() {
        for (role in NetworkFieldsRole.entries) {
            val fields = fields()
            val surface = A2uiComposeNetworkFields(activity, role, fields, processorFactory = ::processor)
            compose.runOnIdle { activity.setContentView(surface.view) }
            awaitTag("network-ssid")
            awaitTag("network-password")
            val password = compose.onNodeWithTag("network-password").fetchSemanticsNode()
            assertTrue(password.config.contains(SemanticsProperties.Password))
            compose.onNodeWithTag("network-ssid").performTextReplacement("replacement-name")
            val priorFocusLosses = focusLost.count { it == NetworkInput.SSID }
            compose.onNodeWithTag("network-ssid").performClick()
            compose.onNodeWithTag("network-password").performClick()
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); focusLost.count { it == NetworkInput.SSID } > priorFocusLosses }
            compose.onNodeWithTag("network-password").performTextReplacement("replacement-pass")
            assertEquals("replacement-name", fields.ssid())
            assertEquals("replacement-pass", fields.password())
            compose.onNodeWithTag("network-security").performClick()
            awaitTag("network-security-OPEN")
            compose.onNodeWithTag("network-security-OPEN").performClick()
            compose.onNodeWithTag("network-password").assertDoesNotExist()
            assertEquals("replacement-pass", fields.password())
            compose.onNodeWithTag("network-security").performClick()
            awaitTag("network-security-WPA2")
            compose.onNodeWithTag("network-security-WPA2").performClick()
            awaitTag("network-password")
            assertEquals("replacement-pass", fields.password())
            compose.runOnIdle { fields.showErrors("fixture error", null) }
            compose.onNodeWithText("fixture error").assertExists()
            compose.onNodeWithTag("network-ssid").performTextReplacement("final-name")
            compose.onNodeWithText("fixture error").assertDoesNotExist()
            compose.runOnIdle { surface.dispose() }
        }
        assertEquals(4, nameChanges)
        assertEquals(2, passwordChanges)
        assertEquals(4, securityChanges)
        assertEquals(4, messages.size)
        assertTrue(errors.isEmpty())
        assertTrue(outbound.isEmpty())
        val observed = messages.map(Any::toString) + errors.map(Any::toString) + outbound.map(Any::toString) +
            ShadowLog.getLogs().map { it.msg.orEmpty() + (it.throwable?.message ?: "") }
        for (value in listOf("fixture-name", "fixture-pass", "replacement-name", "replacement-pass", "final-name"))
            assertFalse(observed.any { value in it })
    }

    @Test fun rejectedRoleNeverMountsTheHostFields() {
        val fields = fields()
        val surface = A2uiComposeNetworkFields(activity, NetworkFieldsRole.LOCAL_FIELDS, fields, processorFactory = { catalog ->
            val observed = processor(catalog)
            object : Processor by observed {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    if (message is A2uiUpdateComponentsMessage) {
                        observed.processMessage(A2uiUpdateComponentsMessage(message.surfaceId, listOf(
                            A2uiComponentPayload("root", "LocalNetworkFields", mapOf("role" to "LAN_FIELDS")),
                        )))
                    } else observed.processMessage(message)
                }
            }
        })
        try {
            compose.runOnIdle { activity.setContentView(surface.view) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                outbound.any { it is A2uiClientErrorMessage }
            }
            compose.onNodeWithTag("network-ssid").assertDoesNotExist()
            assertEquals(0, nameChanges)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun detachReattachAndTerminalDisposeFollowTheLiveSurface() {
        val fields = fields()
        val surface = A2uiComposeNetworkFields(activity, NetworkFieldsRole.LAN_FIELDS, fields)
        compose.runOnIdle { activity.setContentView(surface.view) }
        awaitTag("network-ssid")
        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        compose.onNodeWithTag("network-ssid").assertDoesNotExist()
        compose.runOnIdle { activity.setContentView(surface.view) }
        awaitTag("network-ssid")
        compose.onNodeWithTag("network-ssid").performTextReplacement("reattached")
        assertEquals("reattached", fields.ssid())
        compose.runOnIdle { surface.dispose() }
        compose.onNodeWithTag("network-ssid").assertDoesNotExist()
        compose.runOnIdle { activity.setContentView(TextView(activity)); activity.setContentView(surface.view) }
        compose.onNodeWithTag("network-ssid").assertDoesNotExist()
        assertEquals(1, nameChanges)
    }
}
