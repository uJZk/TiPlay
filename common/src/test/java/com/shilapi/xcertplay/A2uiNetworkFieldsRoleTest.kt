package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

/** The only A2UI data is an allowlisted slot role; credential views remain host-owned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiNetworkFieldsRoleTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inbound = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val errors = CopyOnWriteArrayList<A2uiClientErrorMessage>()
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private val created = AtomicInteger()
    private val collectorEntered = AtomicInteger()
    private val collectorExited = AtomicInteger()

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        ShadowLog.clear()
    }

    @After fun cleanup() { scope.cancel(); activity.finish() }

    private fun processor(catalog: A2uiCatalog): Processor {
        created.incrementAndGet()
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
        scope.launch(start = CoroutineStart.UNDISPATCHED) { actual.outboundEvents.collect { outbound.add(it) } }
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) {
                inbound.add(message)
                actual.processMessage(message)
            }
            override fun processError(error: A2uiClientErrorMessage) {
                errors.add(error)
                actual.processError(error)
            }
            override suspend fun collectMessages() {
                collectorEntered.incrementAndGet()
                try { actual.collectMessages() } finally { collectorExited.incrementAndGet() }
            }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun assertNoSecrets(secrets: List<String>) {
        val observed = inbound.map(Any::toString) + errors.map(Any::toString) + outbound.map(Any::toString) +
            ShadowLog.getLogs().map { it.msg.orEmpty() + (it.throwable?.message ?: "") }
        secrets.forEach { secret -> assertFalse("Credential appeared in an A2UI channel or log", observed.any { secret in it }) }
    }

    private fun checkRole(role: NetworkFieldsRole) {
        val sentinels = listOf("initial-ssid-431", "initial-password-752", "edited-ssid-964", "edited-password-285")
        val ssid = EditText(activity).apply { setText(sentinels[0]) }
        val password = EditText(activity).apply { setText(sentinels[1]) }
        val fields = LinearLayout(activity).apply { addView(ssid); addView(password) }
        val surface = A2uiNetworkFieldsView(activity, role, fields, processorFactory = ::processor)
        try {
            val bootstrap = networkFieldsMessages(role)
            assertEquals(2, bootstrap.size)
            val create = bootstrap.filterIsInstance<A2uiCreateSurfaceMessage>().single()
            val update = bootstrap.filterIsInstance<A2uiUpdateComponentsMessage>().single()
            assertFalse(create.shouldSendDataModel)
            assertEquals(create.surfaceId, update.surfaceId)
            assertEquals(mapOf("role" to role.name), update.components.single().properties)
            assertTrue(bootstrap.filterIsInstance<A2uiUpdateDataModelMessage>().isEmpty())

            compose.runOnIdle { activity.setContentView(surface.view) }
            await { fields.isAttachedToWindow && inbound.size == 2 && collectorEntered.get() == 1 }
            assertEquals(1, created.get())
            assertTrue(ssid.isShown)
            assertTrue(password.isShown)
            compose.runOnIdle { ssid.setText(sentinels[2]); password.setText(sentinels[3]) }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, inbound.size)
            assertTrue(errors.isEmpty())
            assertTrue(outbound.isEmpty())
            assertNoSecrets(sentinels)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun localRoleMountsAndCredentialEditsStayOutOfA2ui() = checkRole(NetworkFieldsRole.LOCAL_FIELDS)
    @Test fun lanRoleMountsAndCredentialEditsStayOutOfA2ui() = checkRole(NetworkFieldsRole.LAN_FIELDS)

    private fun rejectRole(expected: NetworkFieldsRole, supplied: String) {
        val sentinels = listOf("role-ssid-683", "role-password-194")
        val fields = LinearLayout(activity).apply {
            addView(EditText(activity).apply { setText(sentinels[0]) })
            addView(EditText(activity).apply { setText(sentinels[1]) })
        }
        val attachments = AtomicInteger()
        fields.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { attachments.incrementAndGet() }
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        val bootstrap = networkFieldsMessages(expected)
        val create = bootstrap.filterIsInstance<A2uiCreateSurfaceMessage>().single()
        val update = bootstrap.filterIsInstance<A2uiUpdateComponentsMessage>().single()
        val component = update.components.single()
        val surface = A2uiNetworkFieldsView(activity, expected, fields, processorFactory = { catalog ->
            val observed = processor(catalog)
            object : Processor by observed {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    if (message !is A2uiUpdateComponentsMessage) {
                        observed.processMessage(message)
                        return
                    }
                    observed.processMessage(A2uiUpdateComponentsMessage(message.surfaceId, listOf(
                        A2uiComponentPayload(component.id, component.type, mapOf("role" to supplied)),
                    )))
                }
            }
        })
        try {
            compose.runOnIdle { activity.setContentView(surface.view) }
            await { outbound.filterIsInstance<A2uiClientErrorMessage>().any { it.surfaceId == create.surfaceId } && collectorEntered.get() == 1 }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, created.get())
            assertFalse(fields.isAttachedToWindow)
            assertEquals("Unexpected role must never mount this instance's native fields", 0, attachments.get())
            assertNoSecrets(sentinels)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun unknownRoleCannotMountLocalFields() = rejectRole(NetworkFieldsRole.LOCAL_FIELDS, "UNAPPROVED")
    @Test fun unknownRoleCannotMountLanFields() = rejectRole(NetworkFieldsRole.LAN_FIELDS, "UNAPPROVED")
    @Test fun lanRoleCannotMountLocalInstance() = rejectRole(NetworkFieldsRole.LOCAL_FIELDS, "LAN_FIELDS")
    @Test fun localRoleCannotMountLanInstance() = rejectRole(NetworkFieldsRole.LAN_FIELDS, "LOCAL_FIELDS")
    private fun checkLifecycle(role: NetworkFieldsRole) {
        val fields = LinearLayout(activity).apply { addView(EditText(activity)) }
        val surface = A2uiNetworkFieldsView(activity, role, fields, processorFactory = ::processor)
        try {
            compose.runOnIdle { activity.setContentView(surface.view) }
            await { created.get() == 1 && collectorEntered.get() == 1 && inbound.size == 2 && fields.isAttachedToWindow }
            compose.runOnIdle { activity.setContentView(TextView(activity)) }
            await { collectorExited.get() == 1 && !fields.isAttachedToWindow }
            compose.runOnIdle { activity.setContentView(surface.view) }
            await { created.get() == 2 && collectorEntered.get() == 2 && inbound.size == 4 && fields.isAttachedToWindow }
            compose.runOnIdle { surface.dispose() }
            await { collectorExited.get() == 2 && !fields.isAttachedToWindow }
            compose.runOnIdle {
                surface.view.visibility = View.VISIBLE
                surface.view.createComposition()
            }
            compose.waitForIdle()
            assertTrue(surface.view.hasComposition)
            assertEquals(2, created.get())
            assertEquals(4, inbound.size)
            assertEquals(2, collectorEntered.get())
            assertEquals(2, collectorExited.get())
            assertFalse(fields.isAttachedToWindow)
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun localLifecycleAllowsTemporaryDetachButNotTerminalRestart() = checkLifecycle(NetworkFieldsRole.LOCAL_FIELDS)
    @Test fun lanLifecycleAllowsTemporaryDetachButNotTerminalRestart() = checkLifecycle(NetworkFieldsRole.LAN_FIELDS)

}
