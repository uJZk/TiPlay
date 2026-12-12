package com.shilapi.xcertplay

import android.Manifest
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** A real SDK subscriber verifies that this one locally intercepted action is not exported. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiFirstUsePrimaryOutboundTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val launches = AtomicInteger()
    private val launchWasExpected = AtomicBoolean()
    private val accepted = AtomicInteger()
    @Volatile private var latest: Probe? = null

    private class Probe(val actual: Processor) {
        val subscribed = CompletableDeferred<Unit>()
        val preBarrier = CompletableDeferred<Unit>()
        val postBarrier = CompletableDeferred<Unit>()
        val intercepted = AtomicInteger()
        val delivered = AtomicInteger()
        val actionShapeValid = AtomicBoolean()
        val createSeen = AtomicBoolean()
        val shouldSendModel = AtomicBoolean(true)
        val observed = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    }

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        val all = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }.distinct()
        shadowOf(app).grantPermissions(*all.toTypedArray())
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
    }

    @After fun cleanup() {
        controller?.let { if (!it.get().isDestroyed) compose.runOnUiThread { it.pause().stop().destroy() } }
        scope.cancel()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun processor(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
        lateinit var probe: Probe
        val interceptor = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction) {
                    probe.intercepted.incrementAndGet()
                    val nonce = action.context["nonce"] as? String
                    val nonceValid = nonce != null && runCatching { UUID.fromString(nonce).toString() == nonce }.getOrDefault(false)
                    probe.actionShapeValid.set(action.surfaceId == "onboarding-primary" && action.componentId == "root" &&
                        action.eventName == "first_use_primary" && action.context.size == 1 && nonceValid)
                }
                return handler.onInterceptAction(action).also { probe.delivered.incrementAndGet() }
            }
        }
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        probe = Probe(actual)
        latest = probe
        @Suppress("UNCHECKED_CAST")
        val events = actual.outboundEvents as SharedFlow<A2uiClientToServerMessage>
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.onSubscription { probe.subscribed.complete(Unit) }.collect { event ->
                probe.observed.add(event)
                if (event is A2uiClientErrorMessage && event.code == "primary_test_before") probe.preBarrier.complete(Unit)
                if (event is A2uiClientErrorMessage && event.code == "primary_test_after") probe.postBarrier.complete(Unit)
            }
        }
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) {
                if (message is A2uiCreateSurfaceMessage) {
                    probe.createSeen.set(true)
                    probe.shouldSendModel.set(message.shouldSendDataModel)
                }
                actual.processMessage(message)
            }
        }
    }

    private class SurfaceActor(val surface: Any, val actor: Any)

    private fun surfaceAndActor(probe: Probe): SurfaceActor? = runCatching {
        val surfaces = probe.actual.activeSurfaces.value
        val field = probe.actual.javaClass.getDeclaredField("activeActors").apply { isAccessible = true }
        val actors = field.get(probe.actual) as? Map<*, *> ?: return@runCatching null
        val surface = surfaces.singleOrNull { it.id == "onboarding-primary" } ?: return@runCatching null
        val actor = actors["onboarding-primary"] ?: return@runCatching null
        SurfaceActor(surface, actor)
    }.getOrNull()

    private fun sameSurfaceAndActor(probe: Probe, initial: SurfaceActor): Boolean {
        val current = surfaceAndActor(probe) ?: return false
        return current.surface === initial.surface && current.actor === initial.actor
    }

    @Test fun realPrimaryActionIsLocalAndObserverHasBeforeAndAfterControls() {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().launchAppPermissionSettings = { intent, _ -> builder.get().openPermissionSettings(intent) }
            builder.get().primaryActionProcessorFactory = ::processor
            builder.get().primaryDispatchObserved = { accepted.incrementAndGet() }
            builder.get().openPermissionSettings = { intent: Intent ->
                launchWasExpected.set(intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                launches.incrementAndGet()
            }
        }.setup()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus() &&
            latest?.subscribed?.isCompleted == true && latest?.createSeen?.get() == true &&
            compose.onAllNodes(hasTestTag("onboarding-primary-action")).fetchSemanticsNodes().size == 1 }
        val probe = requireNotNull(latest)
        assertFalse("The real surface must not request model snapshots", probe.shouldSendModel.get())
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("onboarding_primary_action"))
        await { row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 }
        compose.runOnUiThread { row.requestRectangleOnScreen(android.graphics.Rect(0, 0, row.width, row.height), true) }
        await {
            val button = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
            val bounds = button.boundsInWindow
            bounds.height + 1f >= button.size.height && bounds.width + 1f >= button.size.width
        }
        await { surfaceAndActor(probe) != null }
        val owner = requireNotNull(surfaceAndActor(probe))
        assertTrue("The actor used by the visible row must be stable before the control event", latest === probe)
        assertTrue("The actual primary surface and its actor must be live before the first barrier", sameSurfaceAndActor(probe, owner))
        probe.actual.processError(A2uiClientErrorMessage("primary_test_before", "onboarding-primary", "test barrier", emptyMap()))
        await { probe.preBarrier.isCompleted }
        assertTrue("The subscribed observer must receive the first non-sensitive control", probe.observed.size == 1 &&
            probe.observed.single() is A2uiClientErrorMessage &&
            (probe.observed.single() as A2uiClientErrorMessage).code == "primary_test_before")
        assertTrue("The same surface and actor must remain live after the first barrier", sameSurfaceAndActor(probe, owner))
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        await { accepted.get() == 1 && launches.get() == 1 && probe.intercepted.get() == 1 && probe.delivered.get() == 1 }
        assertTrue("The actual local event must contain only a valid random nonce", probe.actionShapeValid.get())
        assertTrue("The real handler must execute the expected settings action", launchWasExpected.get())
        assertTrue("The event must stay on the subscribed visible-button actor", latest === probe)
        assertTrue("The same primary surface and its actor must be live before the second barrier", sameSurfaceAndActor(probe, owner))
        probe.actual.processError(A2uiClientErrorMessage("primary_test_after", "onboarding-primary", "test barrier", emptyMap()))
        await { probe.postBarrier.isCompleted }
        assertTrue("The same surface and actor must remain live after the second barrier", sameSurfaceAndActor(probe, owner))
        assertTrue("Only the two explicit non-sensitive controls may be observed", probe.observed.size == 2 &&
            probe.observed.all { it is A2uiClientErrorMessage } &&
            (probe.observed[0] as A2uiClientErrorMessage).code == "primary_test_before" &&
            (probe.observed[1] as A2uiClientErrorMessage).code == "primary_test_after")
    }
}
