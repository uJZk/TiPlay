package com.shilapi.xcertplay

import android.os.Looper
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressBackend
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.network.ShizukuPermissionResult
import com.shilapi.xcertplay.network.ShizukuPermissionStart
import com.shilapi.xcertplay.network.ShizukuSystem
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.Closeable
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

/** The page owns a Shizuku request while its A2UI card can be rebuilt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp", shadows = [
    A2uiShizukuAuthorizationResultTest.ResultShizuku::class,
    A2uiShizukuAuthorizationResultTest.KeeperProbe::class,
    HotspotExtraAddressSettingsTest.HotspotProbe::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiShizukuAuthorizationResultTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var picker: A2uiHotspotMethodView
    private lateinit var rows: LinearLayout
    private lateinit var card: HotspotExtraAddressCard
    private val feedback = HotspotOperationFeedback()
    private val pageCurrent = AtomicBoolean(true)
    private val keeper = KeeperProbe

    /** The real keeper publishes changed state to listeners on a background thread. */
    @Implements(HotspotExtraAddressKeeper::class, isInAndroidSdk = false)
    class KeeperProbe {
        @Implementation fun start(context: Context, address: Inet4Address, eligible: () -> Boolean,
            retryRootDenied: Boolean, backend: HotspotAddressBackend?) = Unit
        @Implementation fun stop(removeAddress: Boolean) = Unit
        @Implementation fun checkNow() = Unit
        @Implementation fun getRunning() = running
        @Implementation fun getState() = state
        @Implementation fun getBackendId(): String? = null
        @Implementation fun addListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.add(listener) }
        @Implementation fun removeListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.remove(listener) }

        companion object {
            @Volatile var running = false
            @Volatile var state: HotspotExtraAddressKeeper.State = HotspotExtraAddressKeeper.State.Off
            private val listeners = CopyOnWriteArraySet<(HotspotExtraAddressKeeper.State) -> Unit>()
            fun emit(next: HotspotExtraAddressKeeper.State) {
                if (state == next) return
                state = next
                listeners.forEach { it(next) }
            }
            fun reset() { listeners.clear(); running = false; state = HotspotExtraAddressKeeper.State.Off }
        }
    }

    /** Models the owner API only. Its real request codes and keeper listener are covered separately. */
    @Implements(ShizukuSystem::class, isInAndroidSdk = false)
    class ResultShizuku {
        @Implementation fun running(): Boolean {
            val snapshot = serviceRunning
            lastRunningThread = Thread.currentThread()
            if (blockNextRunning.compareAndSet(true, false)) {
                blockedRunningEntered.countDown()
                check(releaseBlockedRunning.await(5, TimeUnit.SECONDS))
            }
            runningChecks.incrementAndGet()
            if (failRunningCheck) throw IllegalStateException("service state unavailable")
            return snapshot
        }
        @Implementation fun permissionGranted(): Boolean {
            if (failPermissionCheck) throw IllegalStateException("permission state unavailable")
            return false
        }
        @Implementation fun permissionDeniedForGood() = false
        @Implementation fun watch(onChange: () -> Unit): Closeable {
            serviceWatch = onChange
            return Closeable {
                closedServiceWatches.incrementAndGet()
                if (serviceWatch === onChange) serviceWatch = null
            }
        }
        @Implementation fun requestPermissionForOwner(onResult: (ShizukuPermissionResult) -> Unit): ShizukuPermissionStart {
            startThread = Thread.currentThread()
            if (unavailable) return ShizukuPermissionStart.Unavailable
            acceptedRequests.incrementAndGet()
            callback = onResult
            immediate?.let(onResult)
            return ShizukuPermissionStart.Started(Closeable {
                closedObservations.incrementAndGet()
                if (callback === onResult) callback = null
            })
        }
        companion object {
            @Volatile var unavailable = false
            @Volatile var serviceRunning = true
            @Volatile var failRunningCheck = false
            @Volatile var failPermissionCheck = false
            @Volatile var lastRunningThread: Thread? = null
            @Volatile var blockedRunningEntered = CountDownLatch(1)
            @Volatile var releaseBlockedRunning = CountDownLatch(1)
            val blockNextRunning = AtomicBoolean()
            @Volatile var immediate: ShizukuPermissionResult? = null
            @Volatile var callback: ((ShizukuPermissionResult) -> Unit)? = null
            @Volatile var serviceWatch: (() -> Unit)? = null
            @Volatile var startThread: Thread? = null
            val acceptedRequests = AtomicInteger()
            val runningChecks = AtomicInteger()
            val closedObservations = AtomicInteger()
            val closedServiceWatches = AtomicInteger()
            fun reset() {
                unavailable = false
                serviceRunning = true
                failRunningCheck = false
                failPermissionCheck = false
                lastRunningThread = null
                blockedRunningEntered = CountDownLatch(1)
                releaseBlockedRunning = CountDownLatch(1)
                blockNextRunning.set(false)
                immediate = null
                callback = null
                serviceWatch = null
                startThread = null
                acceptedRequests.set(0)
                runningChecks.set(0)
                closedObservations.set(0)
                closedServiceWatches.set(0)
            }
        }
    }

    @Before fun setup() {
        ResultShizuku.reset()
        keeper.reset()
        keeper.running = true
        keeper.state = HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
        rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        picker = A2uiHotspotMethodView(activity, select = { _, _, _ -> })
        compose.runOnUiThread {
            card = newCard()
            card.build(rows)
            activity.setContentView(rows)
            controller.windowFocusChanged(true)
        }
    }

    @After fun cleanup() {
        ResultShizuku.releaseBlockedRunning.countDown()
        ResultShizuku.lastRunningThread?.join(3_000)
        if (::controller.isInitialized && !activity.isDestroyed) {
            compose.runOnUiThread {
                feedback.disposePage()
                if (::picker.isInitialized) picker.dispose()
            }
            controller.pause().stop().destroy()
        }
        keeper.reset()
        ResultShizuku.reset()
    }

    private fun newCard(): HotspotExtraAddressCard {
        fun button(target: LinearLayout, title: String, action: () -> Unit) = Button(activity).apply {
            text = title
            setOnClickListener { action() }
            target.addView(this)
        }
        return HotspotExtraAddressCard(activity, false, HotspotExtraAddressCard.Colors(0, 0, 0),
            note = { TextView(activity).apply { text = it } },
            settingRow = { target, title, action -> button(target, title, action); Unit },
            actionButton = ::button, rerender = {}, hintReporter = { _, _ -> },
            operationFeedback = feedback, methodPicker = picker, isCurrentPage = { pageCurrent.get() })
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1

    private fun click(): Unit {
        await("Shizuku authorization button") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.onNodeWithTag("hotspot-authorization-action").assertIsDisplayed().performClick()
    }

    private fun clickAndCaptureCallback(): (ShizukuPermissionResult) -> Unit {
        click()
        await("the Shizuku permission request") {
            ResultShizuku.acceptedRequests.get() == 1 && ResultShizuku.callback != null
        }
        ResultShizuku.startThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle() // Also deliver the Started observation to the page.
        await("the initial service check") { ResultShizuku.runningChecks.get() >= 2 }
        ResultShizuku.lastRunningThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        compose.onNodeWithTag("hotspot-authorization-action").assertIsNotEnabled()
        assertNotNull("the binder watcher is separate from the owner result callback", ResultShizuku.serviceWatch)
        return requireNotNull(ResultShizuku.callback)
    }

    private fun rebuildRows(): Pair<View, View> {
        lateinit var oldAction: View
        lateinit var newAction: View
        compose.runOnUiThread {
            oldAction = rows.getChildAt(rows.childCount - 1)
            rows.removeAllViews()
            card = newCard()
            card.build(rows)
            newAction = rows.getChildAt(rows.childCount - 1)
        }
        assertNotSame("the operation survives an actual card replacement", oldAction, newAction)
        assertFalse(oldAction.isAttachedToWindow)
        await("replacement authorization button") { has("hotspot-authorization-action") }
        return oldAction to newAction
    }

    private fun assertFeedbackBelowButton(message: Int, enabled: Boolean) {
        await("authorization result") { has("hotspot-authorization-feedback") }
        compose.onNodeWithText(activity.getString(message)).assertIsDisplayed()
        val button = compose.onNodeWithTag("hotspot-authorization-action").assertIsDisplayed()
        if (enabled) button.assertIsEnabled() else button.assertIsNotEnabled()
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        val resultBounds = compose.onNodeWithTag("hotspot-authorization-feedback").fetchSemanticsNode().boundsInRoot
        assertTrue("the result is below the new triggering row", resultBounds.top >= buttonBounds.bottom)
    }

    @Test fun grantedResultAfterCardRebuildAppearsBelowTheNewDisabledButton() {
        assertTrue("phone card does not expose an app-owned native authorization button",
            (0 until rows.childCount).map(rows::getChildAt).filterIsInstance<Button>()
                .none { it.text == activity.getString(R.string.settings_hotspot_shizuku_allow) })
        val callback = clickAndCaptureCallback()
        rebuildRows()
        compose.runOnUiThread { callback(ShizukuPermissionResult.GRANTED) }
        assertFeedbackBelowButton(R.string.hotspot_permission_granted, enabled = false)
        assertEquals(1, ResultShizuku.acceptedRequests.get())
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertNull(ResultShizuku.callback)
    }

    @Test fun authorizationButtonStaysDisabledWhileItsInitialCheckIsPending() {
        ResultShizuku.serviceRunning = false
        ResultShizuku.blockNextRunning.set(true)
        click()
        try {
            await("the initial Shizuku check is in progress") { ResultShizuku.blockedRunningEntered.count == 0L }
            compose.onNodeWithTag("hotspot-authorization-action").assertIsNotEnabled()
        } finally {
            ResultShizuku.releaseBlockedRunning.countDown()
        }
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_not_running, enabled = true)
        assertEquals(0, ResultShizuku.acceptedRequests.get())
    }

    @Test fun rebindingTheAuthorizationSinkKeepsCurrentResultAndRejectsOlderOperations() {
        val model = HotspotOperationFeedback()
        model.bind(null, null) {}
        val old = model.begin(HotspotOperationFeedback.Target.AUTHORIZATION, HotspotAddressMethod.SHIZUKU)
        old.show(R.string.settings_hotspot_shizuku_not_running)
        val replacement = mutableListOf<Int?>()
        model.bind(null, null) { replacement.add(it) }
        assertEquals(R.string.settings_hotspot_shizuku_not_running, replacement.last())
        val next = model.begin(HotspotOperationFeedback.Target.AUTHORIZATION, HotspotAddressMethod.SHIZUKU)
        next.show(R.string.settings_hotspot_shizuku_denied)
        old.show(R.string.settings_hotspot_shizuku_not_running)
        assertEquals(R.string.settings_hotspot_shizuku_denied, replacement.last())
        model.cancel()
        assertNull(replacement.last())
    }

    @Test fun unknownResultIsDistinctAndKeepsRetryAvailable() {
        val callback = clickAndCaptureCallback()
        compose.runOnUiThread { callback(ShizukuPermissionResult.UNKNOWN) }
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_result_unknown, enabled = true)
        assertFalse(feedback.authorizationSucceeded(HotspotAddressMethod.SHIZUKU))
        assertEquals(1, ResultShizuku.closedObservations.get())
    }

    @Test fun unavailableRequestIsDistinctAndKeepsRetryAvailable() {
        ResultShizuku.unavailable = true
        click()
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_request_failed, enabled = true)
        assertFalse(feedback.authorizationSucceeded(HotspotAddressMethod.SHIZUKU))
        assertEquals(0, ResultShizuku.acceptedRequests.get())
        assertEquals(0, ResultShizuku.closedObservations.get())
    }

    @Test fun failedInitialRunningCheckDoesNotStartARequestOrClaimTheServiceStopped() {
        ResultShizuku.failRunningCheck = true
        click()
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_result_unknown, enabled = true)
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_not_running)).assertDoesNotExist()
        assertEquals(0, ResultShizuku.acceptedRequests.get())
        assertNull(ResultShizuku.serviceWatch)
    }

    @Test fun failedInitialPermissionCheckDoesNotStartARequestOrClaimDenial() {
        ResultShizuku.failPermissionCheck = true
        click()
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_result_unknown, enabled = true)
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_denied)).assertDoesNotExist()
        assertEquals(0, ResultShizuku.acceptedRequests.get())
        assertNull(ResultShizuku.serviceWatch)
    }

    @Test fun changingMethodsRetiresAQueuedOldResultWithoutCancellingTheRequest() {
        val callback = clickAndCaptureCallback()
        compose.runOnUiThread {
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.VPN)
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
        }
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertNull(ResultShizuku.callback)
        compose.runOnUiThread { callback(ShizukuPermissionResult.GRANTED) }
        assertFalse("a method round trip retires the old result", feedback.hasMessage)
        assertFalse(has("hotspot-authorization-feedback"))
        assertEquals("the request was already accepted", 1, ResultShizuku.acceptedRequests.get())
    }

    @Test fun leavingThePageRetiresAQueuedOldResultWithoutCancellingTheRequest() {
        val callback = clickAndCaptureCallback()
        compose.runOnUiThread { pageCurrent.set(false); feedback.disposePage() }
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertNull(ResultShizuku.callback)
        compose.runOnUiThread { callback(ShizukuPermissionResult.GRANTED) }
        assertFalse("disposed pages do not receive authorization feedback", feedback.hasMessage)
        assertFalse(has("hotspot-authorization-feedback"))
        assertEquals("the request was already accepted", 1, ResultShizuku.acceptedRequests.get())
    }

    @Test fun synchronousResultClosesTheObservationAfterStartReturns() {
        ResultShizuku.immediate = ShizukuPermissionResult.GRANTED
        click()
        assertFeedbackBelowButton(R.string.hotspot_permission_granted, enabled = false)
        await("the late Started observation was released") { ResultShizuku.closedObservations.get() == 1 }
        assertEquals(1, ResultShizuku.acceptedRequests.get())
        assertNull(ResultShizuku.callback)
    }

    @Test fun serviceDeathAndRecoveryRetireTheOldRequestWithoutAFalseDenial() {
        val oldCallback = clickAndCaptureCallback()

        // The keeper signal itself is not proof of service death: the independent binder check still says running.
        val beforeUnconfirmedSignal = ResultShizuku.runningChecks.get()
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuUnavailable) }.apply { start(); join(3_000) }
        await("the first availability signal was checked") { ResultShizuku.runningChecks.get() > beforeUnconfirmedSignal }
        ResultShizuku.lastRunningThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("a running service does not finish the pending request", feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertFalse(feedback.hasMessage)
        assertEquals(0, ResultShizuku.closedObservations.get())

        // An unsuccessful query does not prove the service stopped either.
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded) }.apply { start(); join(3_000) }
        shadowOf(Looper.getMainLooper()).idle()
        ResultShizuku.failRunningCheck = true
        val beforeFailedCheck = ResultShizuku.runningChecks.get()
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuUnavailable) }.apply { start(); join(3_000) }
        await("the failed availability query completed") { ResultShizuku.runningChecks.get() > beforeFailedCheck }
        ResultShizuku.lastRunningThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("an exception is not evidence that the service stopped", feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertFalse(feedback.hasMessage)

        // Restore the previous state before another distinct state publication, as the real keeper does.
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded) }.apply { start(); join(3_000) }
        shadowOf(Looper.getMainLooper()).idle()
        ResultShizuku.failRunningCheck = false
        ResultShizuku.serviceRunning = false
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuUnavailable) }.apply { start(); join(3_000) }
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_not_running, enabled = false)
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_denied)).assertDoesNotExist()
        assertFalse(feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertNull(ResultShizuku.callback)
        assertEquals("the already accepted system request remains recorded", 1, ResultShizuku.acceptedRequests.get())

        val beforeUnconfirmedRecovery = ResultShizuku.runningChecks.get()
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded) }.apply { start(); join(3_000) }
        await("the recovery signal was checked") { ResultShizuku.runningChecks.get() > beforeUnconfirmedRecovery }
        ResultShizuku.lastRunningThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("a stale keeper signal cannot clear a still-stopped service warning", feedback.hasMessage)
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuUnavailable) }.apply { start(); join(3_000) }
        shadowOf(Looper.getMainLooper()).idle()
        ResultShizuku.serviceRunning = true
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded) }.apply { start(); join(3_000) }
        await("the genuine service recovery clears the old warning") {
            !feedback.hasMessage && has("hotspot-authorization-action")
        }
        compose.onNodeWithTag("hotspot-authorization-action").assertIsDisplayed().assertIsEnabled()

        compose.runOnUiThread { oldCallback(ShizukuPermissionResult.GRANTED) }
        assertFalse("old results are retired before the retry", feedback.hasMessage)
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("the new authorization request") {
            ResultShizuku.acceptedRequests.get() == 2 && ResultShizuku.callback != null
        }
        ResultShizuku.startThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        val newCallback = requireNotNull(ResultShizuku.callback)
        compose.runOnUiThread { oldCallback(ShizukuPermissionResult.DENIED) }
        assertTrue("the old callback cannot finish the new request", feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertFalse(feedback.hasMessage)
        assertEquals(1, ResultShizuku.closedObservations.get())
        compose.runOnUiThread { newCallback(ShizukuPermissionResult.GRANTED) }
        assertFeedbackBelowButton(R.string.hotspot_permission_granted, enabled = false)
        assertEquals(2, ResultShizuku.closedObservations.get())
    }

    @Test fun binderDeathEndsPendingEvenWhenKeeperRemainsNoHotspot() {
        val ownerResult = clickAndCaptureCallback()
        val serviceEvent = requireNotNull(ResultShizuku.serviceWatch)
        Thread { keeper.emit(HotspotExtraAddressKeeper.State.NoHotspot) }.apply { start(); join(3_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertEquals(HotspotExtraAddressKeeper.State.NoHotspot, keeper.state)

        ResultShizuku.serviceRunning = false
        Thread { serviceEvent() }.apply { start(); join(3_000) }
        assertFeedbackBelowButton(R.string.settings_hotspot_shizuku_not_running, enabled = false)
        assertFalse(feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertEquals("no keeper state transition was needed", HotspotExtraAddressKeeper.State.NoHotspot, keeper.state)
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertEquals(1, ResultShizuku.closedServiceWatches.get())
        assertNull(ResultShizuku.callback)
        assertNull(ResultShizuku.serviceWatch)
        assertEquals("closing observers does not retract the accepted request", 1, ResultShizuku.acceptedRequests.get())
        compose.runOnUiThread { ownerResult(ShizukuPermissionResult.GRANTED) }
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_not_running)).assertIsDisplayed()
        assertFalse(feedback.authorizationSucceeded(HotspotAddressMethod.SHIZUKU))
    }

    @Test fun binderDeathDuringAQueryRechecksAnOlderRunningSnapshot() {
        clickAndCaptureCallback()
        val serviceEvent = requireNotNull(ResultShizuku.serviceWatch)
        ResultShizuku.serviceRunning = true
        ResultShizuku.blockNextRunning.set(true)
        compose.runOnUiThread { serviceEvent() }
        try {
            await("the first query captured the running snapshot") { ResultShizuku.blockedRunningEntered.count == 0L }
            ResultShizuku.serviceRunning = false
            compose.runOnUiThread { serviceEvent() }
        } finally {
            ResultShizuku.releaseBlockedRunning.countDown()
        }
        await("the newer binder death ends the pending request") { has("hotspot-authorization-feedback") }
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_not_running)).assertIsDisplayed()
        assertFalse(feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertEquals(1, ResultShizuku.closedObservations.get())
        assertEquals(1, ResultShizuku.closedServiceWatches.get())
        assertEquals("the accepted request is not retracted", 1, ResultShizuku.acceptedRequests.get())
    }

    @Test fun binderRecoveryDuringAQueryRejectsAnOlderStoppedSnapshot() {
        clickAndCaptureCallback()
        val serviceEvent = requireNotNull(ResultShizuku.serviceWatch)
        val checksBeforeSignals = ResultShizuku.runningChecks.get()
        ResultShizuku.serviceRunning = false
        ResultShizuku.blockNextRunning.set(true)
        compose.runOnUiThread { serviceEvent() }
        try {
            await("the first query captured the stopped snapshot") { ResultShizuku.blockedRunningEntered.count == 0L }
            ResultShizuku.serviceRunning = true
            compose.runOnUiThread { serviceEvent() }
        } finally {
            ResultShizuku.releaseBlockedRunning.countDown()
        }
        await("the newer binder state was rechecked") { ResultShizuku.runningChecks.get() >= checksBeforeSignals + 2 }
        ResultShizuku.lastRunningThread?.join(3_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("an old stopped snapshot cannot end the pending request", feedback.authorizationPending(HotspotAddressMethod.SHIZUKU))
        assertFalse(feedback.hasMessage)
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_not_running)).assertDoesNotExist()
        assertEquals(0, ResultShizuku.closedObservations.get())
        assertEquals(0, ResultShizuku.closedServiceWatches.get())
        assertEquals(1, ResultShizuku.acceptedRequests.get())
    }

    @Test fun realMainPageRefreshPreservesThePendingShizukuResult() {
        val draft = BrowserConnectionDraft.load(activity).apply { source = BrowserConnectionDraft.Source.LOCAL }
        val mainPage = BrowserMainSettingsMenu(activity, draft, {}, {}, {}, {}, editScheduler = BrowserEditTestScheduler())
        try {
            compose.runOnUiThread { activity.setContentView(mainPage.view); controller.windowFocusChanged(true) }
            fun revealAuthorization() {
                await("main page authorization host") {
                    mainPage.view.findViewWithTag<View>("hotspot_authorization_host")?.let {
                        it.isAttachedToWindow && it.width > 0 && it.height > 0
                    } == true
                }
                compose.runOnUiThread {
                    val host = requireNotNull(mainPage.view.findViewWithTag<View>("hotspot_authorization_host"))
                    host.requestRectangleOnScreen(Rect(0, 0, host.width, host.height), true)
                }
                await("visible main page authorization") { has("hotspot-authorization-action") }
            }
            revealAuthorization()
            compose.onNodeWithTag("hotspot-authorization-action").assertIsDisplayed().performClick()
            await("main page permission request") { ResultShizuku.acceptedRequests.get() == 1 && ResultShizuku.callback != null }
            val accepted = requireNotNull(ResultShizuku.callback)
            ResultShizuku.startThread?.join(3_000)
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnUiThread { mainPage.refresh() }
            revealAuthorization()
            accepted(ShizukuPermissionResult.DENIED)
            await("feedback after real main page refresh") { has("hotspot-authorization-feedback") }
            revealAuthorization() // Test-driven viewport movement, not an application auto-scroll.
            compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_denied)).assertIsDisplayed()
            compose.onNodeWithTag("hotspot-authorization-action").assertIsEnabled()
            val button = compose.onNodeWithTag("hotspot-authorization-action").fetchSemanticsNode().boundsInRoot
            val result = compose.onNodeWithTag("hotspot-authorization-feedback").fetchSemanticsNode().boundsInRoot
            assertTrue("the result remains below its triggering button after refresh", result.top >= button.bottom)
            assertEquals(1, ResultShizuku.acceptedRequests.get())
            assertEquals(1, ResultShizuku.closedObservations.get())
            compose.onNodeWithTag("hotspot-authorization-feedback-dismiss").performClick()
            await("feedback closed") { !has("hotspot-authorization-feedback") }
            compose.runOnUiThread { mainPage.refresh() }
            revealAuthorization()
            assertFalse("closing the original result clears the page-owned feedback before a later rebuild",
                has("hotspot-authorization-feedback"))
        } finally { compose.runOnUiThread { mainPage.dispose() } }
    }
}
