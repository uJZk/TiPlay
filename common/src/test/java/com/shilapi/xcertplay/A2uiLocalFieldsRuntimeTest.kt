package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiLocalFieldsRuntimeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val messages = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val errors = CopyOnWriteArrayList<A2uiClientErrorMessage>()
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        ShadowLog.clear()
    }
    @After fun cleanup() { scope.cancel(); activity.finish() }

    private fun processor(catalog: A2uiCatalog): Processor {
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
        scope.launch(start = CoroutineStart.UNDISPATCHED) { actual.outboundEvents.collect { outbound.add(it) } }
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) {
                messages.add(message)
                actual.processMessage(message)
            }
            override fun processError(error: A2uiClientErrorMessage) {
                errors.add(error)
                actual.processError(error)
            }
        }
    }

    @Test fun nativeCredentialEditsNeverEnterTheObservedA2uiChannel() {
        val secrets = listOf("private-ssid-843", "private-password-952", "private-ssid-next-217", "private-password-next-396")
        val ssid = EditText(activity).apply { setText(secrets[0]) }
        val password = EditText(activity).apply { setText(secrets[1]) }
        val fields = LinearLayout(activity).apply { addView(ssid); addView(password) }
        val surface = A2uiNetworkFieldsView(activity, NetworkFieldsRole.LOCAL_FIELDS, fields, processorFactory = ::processor)
        try {
            compose.runOnIdle { activity.setContentView(surface.view) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                fields.isAttachedToWindow && messages.size == 2
            }
            assertTrue(ssid.isAttachedToWindow)
            compose.runOnIdle { ssid.setText(secrets[2]); password.setText(secrets[3]) }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, messages.size)
            assertTrue(errors.isEmpty())
            assertTrue(outbound.isEmpty())
            val observed = messages.map(Any::toString) + errors.map(Any::toString) + outbound.map(Any::toString) +
                ShadowLog.getLogs().map { it.msg.orEmpty() + (it.throwable?.message ?: "") }
            for (secret in secrets) assertFalse(observed.any { secret in it })
        } finally { compose.runOnIdle { surface.dispose() } }
    }
    @Test fun unapprovedRoleCannotMountNativeFields() {
        val secrets = listOf("invalid-role-ssid-843", "invalid-role-password-952")
        val fields = LinearLayout(activity).apply {
            addView(EditText(activity).apply { setText(secrets[0]) })
            addView(EditText(activity).apply { setText(secrets[1]) })
        }
        val surface = A2uiNetworkFieldsView(activity, NetworkFieldsRole.LOCAL_FIELDS, fields, processorFactory = { catalog ->
            val observed = processor(catalog)
            object : Processor by observed {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    if (message is A2uiUpdateComponentsMessage) {
                        observed.processMessage(A2uiUpdateComponentsMessage(message.surfaceId, listOf(
                            A2uiComponentPayload("root", "LocalNetworkFields", mapOf("role" to "UNAPPROVED")),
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
            assertFalse(fields.isAttachedToWindow)
            assertTrue(outbound.any { it is A2uiClientErrorMessage })
            val observed = messages.map(Any::toString) + outbound.map(Any::toString) +
                ShadowLog.getLogs().map { it.msg.orEmpty() + (it.throwable?.message ?: "") }
            for (secret in secrets) assertFalse(observed.any { secret in it })
        } finally { compose.runOnIdle { surface.dispose() } }
    }

}
