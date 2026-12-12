package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientEventMessage
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.receiver.ReceiverDeviceTrust
import com.shilapi.xcertplay.web.AirPlayTrustNotifications
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CancellationException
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiForgetAirPlayButtonTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private val label get() = activity.getString(R.string.settings_forget_airplay_devices)
    private val store get() = AirPlayDeviceTrustStore(activity)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver", "tiplay_airplay_trust"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
    }

    @After fun cleanup() {
        AirPlayDeviceTrustStore.forgetAll(activity)
        activity.finish()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun feedbackGeometry(surface: A2uiLocalActionButtonView): String {
        val controller = A2uiLocalActionButtonView::class.java.getDeclaredField("inlineFeedback").apply { isAccessible = true }.get(surface)
        val field = LocalInlineFeedback::class.java.getDeclaredField("feedbackBounds").apply { isAccessible = true }
        val visible = Rect()
        val visibleResult = surface.view.getLocalVisibleRect(visible)
        val location = IntArray(2)
        surface.view.getLocationInWindow(location)
        return "bounds=${field.get(controller)} localVisible=$visible visibleResult=$visibleResult viewSize=${surface.view.width}x${surface.view.height} location=${location.toList()}"
    }

    private fun awaitClock(clock: FeedbackClock, surface: A2uiLocalActionButtonView) {
        try { await { clock.requested.size == 1 } }
        catch (failure: Throwable) { throw AssertionError("timerCount=${clock.requested.size} ${feedbackGeometry(surface)}", failure) }
    }

    private fun hasFeedback(id: Int) = compose.onAllNodes(hasText(activity.getString(id))).fetchSemanticsNodes().size == 1

    private fun awaitLabel(text: String = label) = await {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
    }

    @Test fun realButtonCancelsPendingBeforeClearingStoredTrustInEveryReceiverMode() {
        val known = "a".repeat(64)
        var changes = 0
        val page = BrowserAdvancedPage(activity, changed = { changes++ }, returnToMain = {}, showLogs = {})
        activity.setContentView(page.view)
        awaitLabel()
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            activity.getSharedPreferences("tiplay_carplay", 0).edit().putBoolean("disabled", carDisabled).commit()
            activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", airDisabled).commit()
            store.remember(known)
            lateinit var trust: ReceiverDeviceTrust
            lateinit var pending: ReceiverDeviceTrust.Decision.Pending
            var clearCalls = 0
            var lateApprovalRejectedBeforeClear = false
            val recordingStore = object : ReceiverDeviceTrust.Store {
                override fun contains(fingerprint: String) = store.contains(fingerprint)
                override fun remember(fingerprint: String) = store.remember(fingerprint)
                override fun forgetAll() {
                    clearCalls++
                    lateApprovalRejectedBeforeClear = !trust.respond("test-browser", pending.id, true)
                    store.forgetAll()
                }
            }
            trust = ReceiverDeviceTrust(recordingStore) { 0 }
            AirPlayTrustNotifications.attach(trust).use {
                trust.browserSeen("test-browser")
                pending = trust.request(ByteArray(32) { 37 }, "test-device") as ReceiverDeviceTrust.Decision.Pending
                compose.onNodeWithText(label).performClick()
                await { clearCalls == 1 }
                assertTrue(lateApprovalRejectedBeforeClear)
                assertFalse(trust.respond("test-browser", pending.id, true))
                assertFalse(store.contains(known))
                assertFalse(store.contains(ReceiverDeviceTrust.fingerprint(ByteArray(32) { 37 })!!))
                assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
                assertEquals(0, changes)
                await { hasFeedback(R.string.settings_airplay_devices_forgotten) }
            }
        }
    }

    @Test fun failedTrustClearKeepsPendingCancelledAndASecondClickCanSucceed() {
        val known = "e".repeat(64)
        val backend = store
        var attempts = 0
        var changes = 0
        val failingOnce = object : ReceiverDeviceTrust.Store {
            override fun contains(fingerprint: String) = backend.contains(fingerprint)
            override fun remember(fingerprint: String) = backend.remember(fingerprint)
            override fun forgetAll() {
                attempts++
                if (attempts == 1) throw IllegalStateException("test failure")
                backend.forgetAll()
            }
        }
        val trust = ReceiverDeviceTrust(failingOnce) { 0 }
        backend.remember(known)
        AirPlayTrustNotifications.attach(trust).use {
            trust.browserSeen("test-browser")
            val pending = trust.request(ByteArray(32) { 39 }, "test-device") as ReceiverDeviceTrust.Decision.Pending
            val page = BrowserAdvancedPage(activity, changed = { changes++ }, returnToMain = {}, showLogs = {})
            activity.setContentView(page.view)
            awaitLabel()
            compose.onNodeWithText(label).performClick()
            await {
                attempts == 1 && hasFeedback(R.string.settings_airplay_devices_forget_failed)
            }
            assertFalse(trust.respond("test-browser", pending.id, true))
            assertTrue(backend.contains(known))
            assertFalse(hasFeedback(R.string.settings_airplay_devices_forgotten))
            assertEquals(0, changes)

            compose.onNodeWithText(label).performClick()
            await {
                attempts == 2 && !backend.contains(known) && hasFeedback(R.string.settings_airplay_devices_forgotten)
            }
            assertFalse(trust.respond("test-browser", pending.id, true))
            assertEquals(0, changes)
        }
    }

    @Test fun resultIsAnchoredBelowButtonAndIsClearedWhenPageIsHidden() {
        val page = BrowserAdvancedPage(activity, changed = {}, returnToMain = {}, showLogs = {})
        activity.setContentView(page.view)
        awaitLabel()
        val previousToasts = ShadowToast.shownToastCount()
        compose.onNodeWithText(label).performClick()
        await { hasFeedback(R.string.settings_airplay_devices_forgotten) }
        val button = compose.onNodeWithText(label).fetchSemanticsNode()
        val result = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue("Feedback must follow its triggering button", result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
        assertEquals("Result belongs to the app interface", previousToasts, ShadowToast.shownToastCount())
        compose.runOnIdle { page.view.visibility = android.view.View.GONE; page.view.visibility = android.view.View.VISIBLE }
        awaitLabel()
        assertFalse(hasFeedback(R.string.settings_airplay_devices_forgotten))
    }

    /** Virtual time controls only result expiry; A2UI and Compose still use their real test runtime. */
    private class FeedbackClock : LocalFeedbackScheduler {
        private data class Waiter(val due: Long, val action: Runnable)
        private val waiters = CopyOnWriteArrayList<Waiter>()
        @Volatile private var now = 0L
        val requested = CopyOnWriteArrayList<Long>()
        override fun postDelayed(action: Runnable, delayMillis: Long) {
            waiters.add(Waiter(now + delayMillis, action))
            requested.add(delayMillis)
        }
        override fun remove(action: Runnable) {
            // Deliberately retain cancelled callbacks to exercise an already-queued race.
        }
        fun advanceBy(millis: Long) {
            now += millis
            val due = waiters.filter { it.due <= now }
            waiters.removeAll(due.toSet())
            due.forEach { it.action.run() }
        }
        fun releaseAll() { waiters.clear() }
    }

    @Test fun aNewResultRestartsTheVisiblePeriodAndEventuallyExpires() {
        val clock = FeedbackClock()
        val calls = AtomicInteger()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls.incrementAndGet(); surface.showFeedback(R.string.settings_airplay_devices_forgotten) },
            feedbackScheduler = clock)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.onNodeWithText(label).performClick()
            try {
                await { clock.requested.size == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val controller = A2uiLocalActionButtonView::class.java.getDeclaredField("inlineFeedback").apply { isAccessible = true }.get(surface)
                val getter = LocalInlineFeedback::class.java.getDeclaredMethod("getFeedback").apply { isAccessible = true }
                val active = A2uiLocalActionButtonView::class.java.getDeclaredField("activeBinding").apply { isAccessible = true }
                throw AssertionError("Feedback setup: calls=${calls.get()} timers=${clock.requested.size} " +
                    "feedbackState=${getter.invoke(controller) != null} binding=${active.get(surface) != null} " +
                    "shown=${surface.view.isShown} attached=${surface.view.isAttachedToWindow} " +
                    "lifecycle=${(activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState} " +
                    "feedbackNodes=${compose.onAllNodes(hasText(activity.getString(R.string.settings_airplay_devices_forgotten))).fetchSemanticsNodes().size} ${feedbackGeometry(surface)}", failure)
            }
            compose.runOnIdle { repeat(3) { surface.view.viewTreeObserver.dispatchOnPreDraw() } }
            assertEquals("Repeated draws must not schedule duplicate timers", 1, clock.requested.size)
            val timeout = clock.requested.single()
            assertTrue("Respect the four-second minimum and Android accessibility settings", timeout >= 4_000)
            compose.runOnIdle { clock.advanceBy(timeout - 1) }
            assertTrue(hasFeedback(R.string.settings_airplay_devices_forgotten))
            val owner = A2uiLocalActionButtonView::class.java
            val controller = owner.getDeclaredField("inlineFeedback").apply { isAccessible = true }.get(surface)
            val getter = LocalInlineFeedback::class.java.getDeclaredMethod("getFeedback").apply { isAccessible = true }
            val firstFeedback = getter.invoke(controller)
            compose.onNodeWithText(label).performClick()
            try {
                // The second A2UI action is asynchronous and uses the same text;
                // prove it produced a distinct result before checking its timer.
                await { calls.get() == 2 && getter.invoke(controller) !== firstFeedback &&
                    hasFeedback(R.string.settings_airplay_devices_forgotten) }
                await { clock.requested.size == 2 }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val binding = owner.getDeclaredField("activeBinding").apply { isAccessible = true }.get(surface)
                val inFlight = owner.getDeclaredField("actionInFlight").apply { isAccessible = true }.get(surface)
                val expirationOwner = LocalInlineFeedback::class.java.getDeclaredField("expirationOwner")
                    .apply { isAccessible = true }.get(controller)
                throw AssertionError("Repeated feedback: calls=${calls.get()} timers=${clock.requested} " +
                    "newResult=${getter.invoke(controller) !== firstFeedback} hasResult=${getter.invoke(controller) != null} " +
                    "expirationOwner=${expirationOwner != null} binding=${binding != null} inFlight=$inFlight " +
                    "lifecycle=${(activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState} " +
                    "${feedbackGeometry(surface)}", failure)
            }
            assertEquals(timeout, clock.requested.last())
            // The first timeout expires, but its result must not clear the newer message.
            compose.runOnIdle { clock.advanceBy(1) }
            assertTrue(hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.runOnIdle { clock.advanceBy(timeout - 2) }
            assertTrue(hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.runOnIdle { clock.advanceBy(1) }
            await { !hasFeedback(R.string.settings_airplay_devices_forgotten) }
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun expiryStartsAfterLayoutAndOnlyForTheLatestResult() {
        val clock = FeedbackClock()
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = {}, feedbackScheduler = clock)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread {
                surface.showFeedback(R.string.settings_airplay_devices_forgotten)
                surface.showFeedback(R.string.settings_airplay_devices_forget_failed)
            }
            assertTrue("No timeout before a layout frame", clock.requested.isEmpty())
            // Advancing only the Compose test clock does not guarantee an Android
            // View measure/layout pass under Robolectric; allow both clocks to run.
            compose.mainClock.autoAdvance = true
            // Resolve the new semantics tree before checking layout-driven timing.
            compose.onNodeWithText(activity.getString(R.string.settings_airplay_devices_forget_failed)).assertExists()
            compose.onNodeWithText(activity.getString(R.string.settings_airplay_devices_forgotten)).assertDoesNotExist()
            compose.runOnIdle { surface.view.requestLayout() }
            compose.waitForIdle()
            awaitClock(clock, surface)
            assertEquals("Only the latest laid-out result gets a timeout", 1, clock.requested.size)
        } finally {
            compose.mainClock.autoAdvance = true
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun hiddenBeforeLayoutNeverStartsTheOldResultTimer() {
        val clock = FeedbackClock()
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = {}, feedbackScheduler = clock)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread {
                surface.showFeedback(R.string.settings_airplay_devices_forgotten)
                surface.visibilityLost()
                surface.view.visibility = android.view.View.GONE
                surface.view.viewTreeObserver.dispatchOnPreDraw()
            }
            repeat(10) { compose.mainClock.advanceTimeByFrame() }
            assertTrue("A hidden result must not start its timer", clock.requested.isEmpty())
            compose.runOnUiThread { surface.view.visibility = android.view.View.VISIBLE }
            compose.mainClock.autoAdvance = true
            awaitLabel()
            assertFalse(hasFeedback(R.string.settings_airplay_devices_forgotten))
        } finally {
            compose.mainClock.autoAdvance = true
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun accessibilityInfiniteTimeoutKeepsResultUntilHidden() {
        val clock = FeedbackClock()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { surface.showFeedback(R.string.settings_airplay_devices_forgotten) },
            feedbackScheduler = clock, feedbackTimeoutMillis = { Int.MAX_VALUE.toLong() })
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.onNodeWithText(label).performClick()
            await { hasFeedback(R.string.settings_airplay_devices_forgotten) }
            compose.runOnIdle { repeat(3) { surface.view.viewTreeObserver.dispatchOnPreDraw() } }
            assertTrue("Infinite accessibility timeout must not schedule expiry", clock.requested.isEmpty())
            compose.runOnIdle { clock.advanceBy(Int.MAX_VALUE.toLong()); surface.visibilityLost() }
            await { !hasFeedback(R.string.settings_airplay_devices_forgotten) }
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test @Config(sdk = [28]) fun touchExplorationKeepsFeedbackUntilDismissedOnAndroid28() {
        val accessibility = activity.getSystemService(AccessibilityManager::class.java)
        shadowOf(accessibility).setTouchExplorationEnabled(true)
        val clock = FeedbackClock()
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = {}, feedbackScheduler = clock)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.runOnIdle { surface.showFeedback(R.string.settings_airplay_devices_forgotten) }
            await { hasFeedback(R.string.settings_airplay_devices_forgotten) }
            compose.waitForIdle()
            compose.runOnIdle { repeat(3) { surface.view.viewTreeObserver.dispatchOnPreDraw() } }
            assertTrue("Touch exploration on API 28 requires an indefinite result", clock.requested.isEmpty())
            compose.onNodeWithTag("local-action-feedback-dismiss").performClick()
            await { !hasFeedback(R.string.settings_airplay_devices_forgotten) }
        } finally {
            shadowOf(accessibility).setTouchExplorationEnabled(false)
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    private fun showInShortScrollView(surface: A2uiLocalActionButtonView, rootHeight: Int = 240): ScrollView {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(View(activity), LinearLayout.LayoutParams(-1, 400))
            addView(surface.view, LinearLayout.LayoutParams(-1, -2))
            addView(View(activity), LinearLayout.LayoutParams(-1, 400))
        }
        val scroll = ScrollView(activity).apply { addView(content) }
        // Keep a genuinely short viewport after subsequent Android layout passes.
        val root = FrameLayout(activity).apply {
            addView(scroll, FrameLayout.LayoutParams(320, rootHeight))
        }
        activity.setContentView(root)
        awaitLabel()
        compose.runOnIdle {
            scroll.scrollTo(0, maxOf(0, surface.view.bottom - scroll.height + 4))
        }
        compose.waitForIdle()
        assertTrue("The button must start near the bottom of a scrollable viewport", scroll.scrollY > 0)
        return scroll
    }

    @Test fun offscreenFeedbackIsRevealedAndTimerStartsOnlyWhenVisible() {
        val clock = FeedbackClock()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { surface.showFeedback(R.string.settings_airplay_devices_forgotten) }, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface)
            val before = scroll.scrollY
            compose.onNodeWithText(label).performClick()
            await { hasFeedback(R.string.settings_airplay_devices_forgotten) }
            awaitClock(clock, surface)
            assertTrue("The unchanged viewport should reveal the result", scroll.scrollY > before)
            val origin = IntArray(2)
            scroll.getLocationInWindow(origin)
            val result = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode().boundsInWindow
            assertTrue("The whole result must be within the viewport before expiry starts",
                result.top >= origin[1] && result.bottom <= origin[1] + scroll.height)
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun feedbackDoesNotExpireWhileScrolledAwayAndRestartsOnReturn() {
        val clock = FeedbackClock()
        val calls = AtomicInteger()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls.incrementAndGet(); surface.showFeedback(R.string.settings_airplay_devices_forgotten) }, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface)
            compose.onNodeWithText(label).performClick()
            // A2UI dispatch runs asynchronously; wait for both the real callback and
            // its rendered feedback before checking layout-dependent timing.
            try {
                await { calls.get() == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val owner = A2uiLocalActionButtonView::class.java
                val controller = owner.getDeclaredField("inlineFeedback").apply { isAccessible = true }.get(surface)
                val getFeedback = LocalInlineFeedback::class.java.getDeclaredMethod("getFeedback").apply { isAccessible = true }
                val binding = owner.getDeclaredField("activeBinding").apply { isAccessible = true }.get(surface)
                throw AssertionError("Forget feedback: calls=${calls.get()} feedbackState=${getFeedback.invoke(controller) != null} " +
                    "nodes=${compose.onAllNodes(hasText(activity.getString(R.string.settings_airplay_devices_forgotten))).fetchSemanticsNodes().size} " +
                    "binding=${binding != null} lifecycle=${(activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState} " +
                    "${feedbackGeometry(surface)}", failure)
            }
            awaitClock(clock, surface)
            val timeout = clock.requested.single()
            compose.runOnIdle {
                scroll.scrollTo(0, 0)
                scroll.viewTreeObserver.dispatchOnPreDraw()
                clock.advanceBy(timeout)
            }
            assertTrue("A result must survive while scrolled away", hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.runOnIdle {
                scroll.scrollTo(0, maxOf(0, surface.view.bottom - scroll.height + 4))
                scroll.viewTreeObserver.dispatchOnPreDraw()
            }
            await { clock.requested.size == 2 }
            compose.runOnIdle { clock.advanceBy(timeout - 1) }
            assertTrue(hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.runOnIdle { clock.advanceBy(1) }
            await { !hasFeedback(R.string.settings_airplay_devices_forgotten) }
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun queuedRevealDoesNotScrollAfterActivityFinishes() {
        val queued = mutableListOf<Runnable>()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { surface.showFeedback(R.string.settings_airplay_devices_forgotten) },
            postReveal = { _, task -> queued.add(task) })
        try {
            val scroll = showInShortScrollView(surface)
            val before = scroll.scrollY
            compose.onNodeWithText(label).performClick()
            await { queued.isNotEmpty() }
            compose.runOnIdle { activity.finish(); queued.single().run() }
            assertEquals("A finishing activity must not scroll its old window", before, scroll.scrollY)
        } finally {
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun accessibilityClickAlsoCapturesTheViewportBeforeDispatch() {
        val clock = FeedbackClock()
        lateinit var surface: A2uiLocalActionButtonView
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { surface.showFeedback(R.string.settings_airplay_devices_forgotten) }, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface)
            val before = scroll.scrollY
            compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
            await { hasFeedback(R.string.settings_airplay_devices_forgotten) && clock.requested.size == 1 }
            assertTrue("Accessibility activation must reveal the result", scroll.scrollY > before)
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun delayedActionDoesNotReverseUserScrollBeforeFeedbackArrives() {
        val clock = FeedbackClock()
        val probe = Probe(delayFirst = true)
        lateinit var surface: A2uiLocalActionButtonView
        var calls = 0
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls++; surface.showFeedback(R.string.settings_airplay_devices_forgotten) },
            processorFactory = probe::create, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface)
            compose.onNodeWithText(label).performClick()
            await { probe.captured.isCompleted }
            compose.runOnIdle { scroll.scrollTo(0, 0) }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 && calls == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
            assertEquals("A delayed result must not undo a later user scroll", 0, scroll.scrollY)
            assertTrue("An off-screen result should not expire unseen", clock.requested.isEmpty())
            compose.runOnIdle {
                scroll.scrollTo(0, maxOf(0, surface.view.bottom - scroll.height + 4))
                // Drive the public pre-draw event of the now-visible Android viewport.
                scroll.viewTreeObserver.dispatchOnPreDraw()
            }
            awaitClock(clock, surface)
        } finally {
            probe.release.complete(Unit)
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun overlappingClicksDoNotLetAnOldEventBorrowANewerViewport() {
        val clock = FeedbackClock()
        val probe = Probe(delayFirst = true)
        lateinit var surface: A2uiLocalActionButtonView
        var calls = 0
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls++; surface.showFeedback(R.string.settings_airplay_devices_forgotten) },
            processorFactory = probe::create, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface)
            compose.onNodeWithText(label).performClick()
            await { probe.captured.isCompleted }
            compose.onNodeWithText(label).performClick()
            compose.runOnIdle { scroll.scrollTo(0, 0) }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 && calls == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
            assertEquals(1, probe.actions.size)
            assertEquals(0, scroll.scrollY)
            assertTrue(clock.requested.isEmpty())
        } finally {
            probe.release.complete(Unit)
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun resultTallerThanViewportCanBeManuallyClosed() {
        val clock = FeedbackClock()
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = {}, feedbackScheduler = clock)
        try {
            val scroll = showInShortScrollView(surface, rootHeight = 120)
            compose.runOnIdle { surface.showFeedback(R.string.onboarding_permissions_body) }
            await { hasFeedback(R.string.onboarding_permissions_body) }
            // Scroll by the actual, unclipped dismissal control geometry. Test semantics
            // can invoke an off-screen action, so performClick alone is not sufficient.
            val dismiss = compose.onNodeWithTag("local-action-feedback-dismiss")
            fun dismissWindowBounds(): Pair<Float, Float> {
                val node = dismiss.fetchSemanticsNode()
                val location = IntArray(2)
                surface.view.getLocationInWindow(location)
                val top = location[1] + node.positionInRoot.y
                return top to (top + node.size.height)
            }
            val scrollLocation = IntArray(2)
            scroll.getLocationInWindow(scrollLocation)
            val before = dismissWindowBounds()
            compose.runOnIdle {
                scroll.scrollBy(0, kotlin.math.ceil(before.second - (scrollLocation[1] + scroll.height)).toInt())
            }
            compose.waitForIdle()
            val after = dismissWindowBounds()
            assertTrue("The user must be able to scroll the whole close button into view",
                after.first >= scrollLocation[1] && after.second <= scrollLocation[1] + scroll.height)
            assertTrue("A result taller than the viewport must not expire automatically", clock.requested.isEmpty())
            dismiss.performClick()
            await { !hasFeedback(R.string.onboarding_permissions_body) }
        } finally {
            clock.releaseAll()
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun delayedActionCannotShowAnOldResultAfterHiddenAndReshown() {
        val probe = Probe(delayFirst = true)
        lateinit var surface: A2uiLocalActionButtonView
        var calls = 0
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls++; surface.showFeedback(R.string.settings_airplay_devices_forgotten) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            val previousNode = compose.onNodeWithText(label).fetchSemanticsNode().id
            compose.onNodeWithText(label).performClick()
            await { probe.captured.isCompleted }
            compose.runOnIdle {
                surface.visibilityLost()
                surface.view.visibility = android.view.View.GONE
                surface.view.visibility = android.view.View.VISIBLE
            }
            await {
                probe.processors.size == 2 && probe.processors.last().activeSurfaces.value.size == 1 && runCatching {
                    compose.onAllNodes(hasText(label)).fetchSemanticsNodes().singleOrNull()?.id?.let { it != previousNode } == true
                }.getOrDefault(false)
            }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, calls)
            assertFalse(hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.onNodeWithText(label).performClick()
            try {
                await { calls == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val controller = A2uiLocalActionButtonView::class.java.getDeclaredField("inlineFeedback").apply { isAccessible = true }.get(surface)
                val getter = LocalInlineFeedback::class.java.getDeclaredMethod("getFeedback").apply { isAccessible = true }
                val active = A2uiLocalActionButtonView::class.java.getDeclaredField("activeBinding").apply { isAccessible = true }
                throw AssertionError("Feedback after reshow: calls=$calls processed=${probe.processed.get()} " +
                    "actions=${probe.actions.size} processors=${probe.processors.size} " +
                    "surfaceCounts=${probe.processors.map { it.activeSurfaces.value.size }} " +
                    "feedbackState=${getter.invoke(controller) != null} binding=${active.get(surface) != null} " +
                    "shown=${surface.view.isShown} attached=${surface.view.isAttachedToWindow} " +
                    "lifecycle=${(activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState} " +
                    "feedbackNodes=${compose.onAllNodes(hasText(activity.getString(R.string.settings_airplay_devices_forgotten))).fetchSemanticsNodes().size} ${feedbackGeometry(surface)}", failure)
            }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun delayedActionCannotCrossPauseAndResumeButNewActionWorks() {
        val probe = Probe(delayFirst = true)
        lateinit var surface: A2uiLocalActionButtonView
        var calls = 0
        surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { calls++; surface.showFeedback(R.string.settings_airplay_devices_forgotten) }, processorFactory = probe::create)
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.onNodeWithText(label).performClick()
            await { probe.captured.isCompleted }
            compose.runOnIdle { controller.pause(); controller.resume() }
            awaitLabel()
            await { probe.processors.size >= 2 }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals(0, calls)
            assertFalse(hasFeedback(R.string.settings_airplay_devices_forgotten))
            compose.onNodeWithText(label).performClick()
            await { calls == 1 && hasFeedback(R.string.settings_airplay_devices_forgotten) }
        } finally {
            probe.release.complete(Unit)
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun cancellationOfTrustClearPropagatesUnchanged() {
        val expected = CancellationException("test cancellation")
        try {
            attemptAirPlayTrustClear { throw expected }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(expected, actual)
        }
    }

    private class Probe(private val delayFirst: Boolean = false, private val passBarrier: Boolean = false) {
        val actions = CopyOnWriteArrayList<A2uiUserAction>()
        val incoming = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        val processors = CopyOnWriteArrayList<Processor>()
        val processed = AtomicInteger()
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    actions.add(action)
                    if (passBarrier && action is A2uiEventAction && action.eventName == "test_barrier") {
                        processed.incrementAndGet()
                        return action
                    }
                    if (delayFirst && captured.complete(Unit)) return withContext(NonCancellable) {
                        release.await()
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
            return object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    incoming.add(message)
                    actual.processMessage(message)
                }
            }.also { processors.add(it) }
        }
    }

    @Test fun delayedOldClickCannotClearTrustAfterReattachmentButNewClickCan() {
        val known = "b".repeat(64)
        val probe = Probe(delayFirst = true)
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { AirPlayDeviceTrustStore.forgetAll(activity) }, processorFactory = probe::create)
        try {
            store.remember(known)
            activity.setContentView(surface.view)
            awaitLabel()
            compose.onNodeWithText(label).performClick()
            await { probe.captured.isCompleted }
            compose.runOnIdle { activity.setContentView(TextView(activity)) }
            compose.runOnIdle { activity.setContentView(surface.view) }
            awaitLabel()
            await { probe.processors.size == 2 }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertTrue(store.contains(known))
            compose.onNodeWithText(label).performClick()
            await { probe.processed.get() == 2 && !store.contains(known) }
        } finally {
            try {
                compose.runOnIdle { surface.dispose() }
            } finally {
                probe.release.complete(Unit)
                if (probe.captured.isCompleted) await { probe.processed.get() >= 1 }
            }
        }
    }

    @Test fun backActionCannotTriggerTheForgetAction() {
        val known = "d".repeat(64)
        val probe = Probe()
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { AirPlayDeviceTrustStore.forgetAll(activity) }, processorFactory = probe::create)
        store.remember(known)
        activity.setContentView(surface.view)
        awaitLabel()
        val processor = probe.processors.single()
        fun replaceAction(name: String, text: String) {
            processor.processMessage(A2uiUpdateComponentsMessage("advanced-forget-airplay", listOf(
                A2uiComponentPayload("root", "Button", mapOf(
                    "child" to "label", "action" to mapOf("event" to mapOf("name" to name)),
                )),
            )))
            processor.processMessage(A2uiUpdateDataModelMessage("advanced-forget-airplay", "/label", text))
        }
        try {
            replaceAction("navigate_back", "Wrong action")
            awaitLabel("Wrong action")
            compose.onNodeWithText("Wrong action").performClick()
            await { probe.processed.get() == 1 }
            assertTrue(store.contains(known))
            replaceAction("forget_airplay", "Valid action")
            awaitLabel("Valid action")
            compose.onNodeWithText("Valid action").performClick()
            await { probe.processed.get() == 2 && !store.contains(known) }
        } finally {
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun realActionIsPrivateAndCannotLeaveTheProcessor() {
        val markerFingerprint = "c".repeat(64)
        val markerName = "private-test-device-742"
        val markerToken = "private-test-token-617"
        val pendingKey = ByteArray(32) { 73 }
        val pendingFingerprint = requireNotNull(ReceiverDeviceTrust.fingerprint(pendingKey))
        val trust = ReceiverDeviceTrust(store) { 0 }
        val probe = Probe(passBarrier = true)
        val surface = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY,
            onAction = { AirPlayDeviceTrustStore.forgetAll(activity) }, processorFactory = probe::create)
        val messages = CopyOnWriteArrayList<A2uiClientToServerMessage>()
        val subscribed = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val trustAttachment = AirPlayTrustNotifications.attach(trust)
        try {
            trust.browserSeen("test-browser")
            val pending = trust.requestSession(markerToken, pendingKey, markerName) as ReceiverDeviceTrust.Decision.Pending
            store.remember(markerFingerprint)
            activity.setContentView(surface.view)
            awaitLabel()
            val processor = probe.processors.single()
            @Suppress("UNCHECKED_CAST")
            val outbound = processor.outboundEvents as SharedFlow<A2uiClientToServerMessage>
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                outbound.onSubscription { subscribed.complete(Unit) }.collect { messages.add(it) }
            }
            assertTrue(subscribed.isCompleted)
            compose.onNodeWithText(label).performClick()
            await { probe.processed.get() == 1 && !store.contains(markerFingerprint) }
            val action = probe.actions.single() as A2uiEventAction
            assertEquals("advanced-forget-airplay", action.surfaceId)
            assertEquals("root", action.componentId)
            assertEquals("forget_airplay", action.eventName)
            assertTrue(action.context.isEmpty())
            assertFalse(trust.respond("test-browser", pending.id, true))

            // The spy alone passes this test sentinel into the actual in-process outbound flow.
            processor.processMessage(A2uiUpdateComponentsMessage("advanced-forget-airplay", listOf(
                A2uiComponentPayload("root", "Button", mapOf(
                    "child" to "label", "action" to mapOf("event" to mapOf("name" to "test_barrier")),
                )),
            )))
            processor.processMessage(A2uiUpdateDataModelMessage("advanced-forget-airplay", "/label", "Test barrier"))
            awaitLabel("Test barrier")
            compose.onNodeWithText("Test barrier").performClick()
            await { messages.isNotEmpty() }
            assertEquals(1, messages.size)
            val barrier = messages.single() as A2uiClientEventMessage
            assertEquals("test_barrier", barrier.type)
            assertNull(barrier.clientDataModel)
            for (secret in listOf(markerFingerprint, pendingFingerprint, markerName, markerToken, pending.id)) {
                assertFalse(probe.incoming.any { it.toString().contains(secret) })
                assertFalse(probe.actions.any { it.toString().contains(secret) })
                assertFalse(messages.any { it.toString().contains(secret) })
            }
        } finally {
            scope.cancel()
            try { compose.runOnIdle { surface.dispose() } } finally { trustAttachment.close() }
        }
    }

    @Test fun buttonHasAccessibleRoleAndMinimumTouchHeight() {
        val page = BrowserAdvancedPage(activity, changed = {}, returnToMain = {}, showLogs = {})
        activity.setContentView(page.view)
        awaitLabel()
        val node = compose.onNodeWithText(label).fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
    }
}
