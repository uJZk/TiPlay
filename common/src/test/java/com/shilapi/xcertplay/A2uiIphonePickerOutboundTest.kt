package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Observe the real picker processor and its intercepted local selection event. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiIphonePickerOutboundTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val observed = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private val bootstrap = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val subscribed = CompletableDeferred<Unit>()
    private val barrier = CompletableDeferred<Unit>()
    private val selected = AtomicInteger()
    private lateinit var actual: Processor
    private lateinit var picker: A2uiIphonePickerView

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }
    @After fun cleanup() {
        if (::picker.isInitialized) compose.runOnUiThread { picker.dispose() }
        scope.cancel()
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun processor(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
        actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        @Suppress("UNCHECKED_CAST")
        val events = actual.outboundEvents as SharedFlow<A2uiClientToServerMessage>
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.onSubscription { subscribed.complete(Unit) }.collect {
                observed.add(it)
                if (it is A2uiClientErrorMessage && it.code == "picker_test_barrier") barrier.complete(Unit)
            }
        }
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) {
                bootstrap.add(message); actual.processMessage(message)
            }
        }
    }
    @Test fun realChoiceEmitsNoDeviceIdentityAndOutboundObserverHasPositiveControl() {
        val id = UUID.randomUUID().toString()
        val syntheticName = "Synthetic confidential phone 328"
        val syntheticAddress = "02:00:00:00:00:71"
        picker = A2uiIphonePickerView(activity, processorFactory = ::processor)
        compose.runOnUiThread { activity.setContentView(picker.view); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        compose.runOnUiThread {
            assertTrue(picker.open(listOf(IphoneDeviceOption(id, "$syntheticName · ${syntheticAddress.takeLast(5)}")),
                onSelected = { value ->
                    assertEquals(id, value)
                    selected.incrementAndGet()
                }, onSettings = {}, onCancelled = {}, onDismissed = {}))
        }
        await { compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && subscribed.isCompleted &&
            compose.onAllNodes(hasTestTag("iphone-picker-option:$id")).fetchSemanticsNodes().size == 1 }
        val create = bootstrap.filterIsInstance<A2uiCreateSurfaceMessage>().single()
        assertFalse("Picker must not request outbound data-model snapshots", create.shouldSendDataModel)
        compose.onNodeWithTag("iphone-picker-option:$id").performClick()
        await { selected.get() == 1 }
        // A test-only error on the same live SDK actor is an outbound positive control.
        actual.processError(A2uiClientErrorMessage("picker_test_barrier", "iphone-picker", "test barrier", emptyMap()))
        await { selected.get() == 1 && barrier.isCompleted }
        assertEquals("Only the explicit test barrier may be emitted", 1, observed.size)
        val serialized = observed.joinToString("\n")
        assertFalse(serialized.contains(syntheticName))
        assertFalse(serialized.contains(syntheticAddress))
        assertFalse(serialized.contains(id))
        val inbound = bootstrap.joinToString("\n")
        assertFalse(inbound.contains(syntheticName))
        assertFalse(inbound.contains(syntheticAddress))
        assertFalse(inbound.contains(id))
    }
}
