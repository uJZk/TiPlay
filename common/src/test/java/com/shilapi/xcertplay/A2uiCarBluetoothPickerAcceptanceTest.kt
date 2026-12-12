package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

/** Exercises real A2UI dispatch and a focused Dialog with synthetic device data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiCarBluetoothPickerAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var picker: A2uiCarBluetoothPickerView
    private lateinit var actual: Processor
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val inbound = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private val actions = CopyOnWriteArrayList<A2uiEventAction>()
    private val subscribed = CompletableDeferred<Unit>()
    private val barrier = CompletableDeferred<Unit>()
    private val entered = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val completed = AtomicInteger()
    private var holdFirst = false

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }

    @After fun cleanup() {
        release.complete(Unit)
        if (::picker.isInitialized) compose.runOnUiThread { picker.dispose() }
        scope.cancel()
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }

    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }

    private fun processor(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
        val observedInterceptor = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction) actions.add(action)
                if (holdFirst && entered.complete(Unit)) return withContext(NonCancellable) {
                    release.await()
                    interceptor.onInterceptAction(action).also { completed.incrementAndGet() }
                }
                return interceptor.onInterceptAction(action).also { completed.incrementAndGet() }
            }
        }
        val processor = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(observedInterceptor))
        actual = processor
        @Suppress("UNCHECKED_CAST")
        val events = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.onSubscription { subscribed.complete(Unit) }.collect {
                outbound.add(it)
                if (it is A2uiClientErrorMessage && it.code == "car_picker_test_barrier") barrier.complete(Unit)
            }
        }
        return object : Processor by processor {
            override fun processMessage(message: A2uiServerToClientMessage) {
                inbound.add(message); processor.processMessage(message)
            }
        }
    }

    private fun attach() {
        picker = A2uiCarBluetoothPickerView(activity, processorFactory = ::processor)
        compose.runOnUiThread { activity.setContentView(picker.view); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && picker.view.isAttachedToWindow }
    }

    private fun open(id: String, label: String = "Synthetic car", allowClear: Boolean = true,
                     onSelected: (String) -> Unit = {}, onClear: () -> Unit = {}, onSettings: () -> Unit = {},
                     onCancelled: () -> Unit = {}) {
        val existing = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.runOnUiThread {
            assertTrue(picker.open(listOf(CarBluetoothOption(id, label)), selectedId = null, allowClear = allowClear,
                onSelected = onSelected, onClear = onClear, onSettings = onSettings,
                onCancelled = onCancelled, onDismissed = {}))
        }
        await { compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().size == 1 &&
            ShadowDialog.getShownDialogs().count { it.isShowing && it !in existing } == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in existing }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() &&
            compose.onAllNodes(hasTestTag("car-bluetooth-picker-option:$id")).fetchSemanticsNodes().size == 1 }
    }

    private fun assertFeedbackBelow(trigger: String, feedback: String) {
        await { compose.onAllNodes(hasTestTag(feedback)).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithTag(trigger).fetchSemanticsNode().boundsInWindow
        val hint = compose.onNodeWithTag(feedback).fetchSemanticsNode()
        val dialog = compose.onNodeWithTag("car-bluetooth-picker-dialog").fetchSemanticsNode().boundsInWindow
        assertTrue("Feedback must be below its actual triggering item", hint.boundsInWindow.top >= button.bottom)
        assertTrue("Feedback must be within the displayed dialog", hint.boundsInWindow.bottom <= dialog.bottom)
        assertEquals(LiveRegionMode.Polite, hint.config[SemanticsProperties.LiveRegion])
    }

    @Test fun selectionFailureIsUnderTheClickedDeviceAndCanRetry() {
        attach()
        val id = UUID.randomUUID().toString()
        val attempts = AtomicInteger()
        open(id, onSelected = { selected ->
            assertEquals(id, selected)
            attempts.incrementAndGet()
            picker.reportSelectionFailure(selected, R.string.settings_car_bluetooth_pair_first)
        })
        compose.onNodeWithTag("car-bluetooth-picker-option:$id").performClick()
        await { attempts.get() == 1 }
        assertFeedbackBelow("car-bluetooth-picker-option:$id", "car-bluetooth-picker-option-feedback:$id")
        compose.onNodeWithTag("car-bluetooth-picker-option:$id").performClick()
        await { attempts.get() == 2 }
        assertFeedbackBelow("car-bluetooth-picker-option:$id", "car-bluetooth-picker-option-feedback:$id")
    }

    @Test fun clearAndSystemSettingsFailuresStayUnderTheirOwnButtons() {
        attach()
        val id = UUID.randomUUID().toString()
        val clears = AtomicInteger()
        val settings = AtomicInteger()
        open(id, onClear = { clears.incrementAndGet(); picker.reportClearFailure(R.string.settings_car_bluetooth_pair_first) },
            onSettings = { settings.incrementAndGet(); picker.reportSettingsFailure(R.string.settings_system_settings_unavailable) })
        compose.onNodeWithTag("car-bluetooth-picker-clear").performClick()
        await { clears.get() == 1 }
        assertFeedbackBelow("car-bluetooth-picker-clear", "car-bluetooth-picker-clear-feedback")
        compose.onNodeWithTag("car-bluetooth-picker-settings").performClick()
        await { settings.get() == 1 }
        assertFeedbackBelow("car-bluetooth-picker-settings", "car-bluetooth-picker-settings-feedback")
    }

    @Test fun partiallyCompletedClearIsShownUnderClearAndLocksTheDialog() {
        attach()
        val previous = listOf("02", "00", "00", "00", "00", "78").joinToString(":")
        activity.getSharedPreferences("tiplay_car_bluetooth", 0).edit()
            .putString("address", previous).putString("name", "Synthetic car").commit()
        val id = UUID.randomUUID().toString()
        val attempts = AtomicInteger()
        open(id, onClear = {
            attempts.incrementAndGet()
            try {
                CarBluetoothPreference.save(activity, null, null,
                    notify = { _, _ -> throw IllegalStateException("synthetic notification failure") })
            } catch (_: IllegalStateException) {
                picker.reportClearUncertain()
            }
        })
        compose.onNodeWithTag("car-bluetooth-picker-clear").performClick()
        await { attempts.get() == 1 }
        assertFeedbackBelow("car-bluetooth-picker-clear", "car-bluetooth-picker-clear-feedback")
        compose.onNodeWithTag("car-bluetooth-picker-clear-feedback").assertExists()
        // Actual SharedPreferences in-memory state changed before the notification failed.
        assertNull(CarBluetoothPreference.address(activity))
        assertNull(CarBluetoothPreference.name(activity))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-option:$id").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-clear").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertTrue(compose.onNodeWithTag("car-bluetooth-picker-settings").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertFalse(compose.onNodeWithTag("car-bluetooth-picker-cancel").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled))
        assertEquals(1, attempts.get())
    }

    @Test fun actualSdkChoiceKeepsSyntheticDeviceIdentityOutOfMessages() {
        attach()
        val id = UUID.randomUUID().toString()
        val syntheticName = "Synthetic local car name 329"
        val syntheticAddress = listOf("02", "00", "00", "00", "00", "72").joinToString(":")
        val chosen = AtomicInteger()
        open(id, label = "$syntheticName · ${syntheticAddress.takeLast(5)}", onSelected = {
            assertEquals(id, it); chosen.incrementAndGet()
        })
        await { subscribed.isCompleted }
        val creates = inbound.filterIsInstance<A2uiCreateSurfaceMessage>()
        assertEquals(1, creates.size)
        assertFalse(creates.single().shouldSendDataModel)
        compose.onNodeWithTag("car-bluetooth-picker-option:$id").performClick()
        await { chosen.get() == 1 }
        actual.processError(A2uiClientErrorMessage("car_picker_test_barrier", "car-picker", "test barrier", emptyMap()))
        await { barrier.isCompleted }
        assertEquals(1, outbound.size)
        assertEquals(1, actions.size)
        assertEquals(id, actions.single().context.values.single())
        val sdkMessages = inbound.joinToString("\n") + outbound.joinToString("\n")
        assertFalse(sdkMessages.contains(syntheticName))
        assertFalse(sdkMessages.contains(syntheticAddress))
        assertFalse(sdkMessages.contains(id))
    }

    @Test fun delayedOldSdkActionCannotSelectInReopenedDialog() {
        attach()
        holdFirst = true
        val oldId = UUID.randomUUID().toString()
        val newId = UUID.randomUUID().toString()
        val choices = CopyOnWriteArrayList<String>()
        val cancelled = AtomicInteger()
        open(oldId, onSelected = { choices.add(it) }, onCancelled = { cancelled.incrementAndGet() })
        compose.onNodeWithTag("car-bluetooth-picker-option:$oldId").performClick()
        await { entered.isCompleted }
        compose.onNodeWithTag("car-bluetooth-picker-cancel").performClick()
        await { cancelled.get() == 1 && compose.onAllNodes(hasTestTag("car-bluetooth-picker-dialog")).fetchSemanticsNodes().isEmpty() }
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        open(newId, onSelected = { choices.add(it) })
        release.complete(Unit)
        await { completed.get() >= 1 }
        assertTrue("Retired action must never choose in the new session", choices.isEmpty())
        compose.onNodeWithTag("car-bluetooth-picker-option:$newId").performClick()
        await { choices.size == 1 }
        assertEquals(listOf(newId), choices.toList())
    }

    @Test fun pausedHostRetiresOldDialogAndRejectsDelayedActionAfterResume() {
        attach()
        holdFirst = true
        val oldId = UUID.randomUUID().toString()
        val newId = UUID.randomUUID().toString()
        val choices = CopyOnWriteArrayList<String>()
        val cancelled = AtomicInteger()
        open(oldId, onSelected = { choices.add(it) }, onCancelled = { cancelled.incrementAndGet() })
        val oldDialog = ShadowDialog.getShownDialogs().single { it.isShowing }
        val sessionGetter = picker.javaClass.getDeclaredMethod("getSession").apply { isAccessible = true }
        val canChoose = picker.javaClass.getDeclaredMethod("canChoose", Any::class.java).apply { isAccessible = true }
        val oldSession = requireNotNull(sessionGetter.invoke(picker))
        val oldToken = ReflectionHelpers.getField<Any>(oldSession, "token")
        compose.onNodeWithTag("car-bluetooth-picker-option:$oldId").performClick()
        await { entered.isCompleted }
        assertEquals("The held real SDK event must belong to the old choice", oldId, actions.single().context["option"])
        assertEquals("The held interceptor has not returned", 0, completed.get())
        compose.runOnUiThread {
            controller.pause()
            assertNull("Pause must retire the current picker session", sessionGetter.invoke(picker))
            assertEquals("The retired token must no longer admit choices", false, canChoose.invoke(picker, oldToken))
        }
        assertEquals("Pause must invoke the old session's cancel callback once", 1, cancelled.get())
        assertTrue("A held pre-pause action must not select during pause", choices.isEmpty())
        // ui-test unregisters Compose roots on ON_PAUSE, so the captured window is
        // the independent check that the old dialog actually closes while paused.
        await { !oldDialog.isShowing }
        compose.runOnUiThread { controller.resume(); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        open(newId, onSelected = { choices.add(it) })
        val newSession = requireNotNull(sessionGetter.invoke(picker))
        assertNotSame("Resume must create a different picker session", oldSession, newSession)
        assertNotSame("Resume must create a different action token", oldToken,
            ReflectionHelpers.getField<Any>(newSession, "token"))
        release.complete(Unit)
        await { completed.get() >= 1 }
        assertTrue("A pre-pause action must not affect a post-resume session", choices.isEmpty())
        assertEquals("Only the held old interceptor may have completed", 1, completed.get())
        compose.onNodeWithTag("car-bluetooth-picker-option:$newId").performClick()
        await { choices.size == 1 && completed.get() == 2 }
        assertEquals(listOf(newId), choices.toList())
        assertEquals("A newly focused choice must traverse the real SDK", newId, actions.last().context["option"])
    }

}
