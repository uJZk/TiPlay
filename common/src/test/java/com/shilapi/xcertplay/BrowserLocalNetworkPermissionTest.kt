package com.shilapi.xcertplay

import android.os.Looper
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserLocalNetworkPermissionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val gate = FirstUseRuntimePermissionGate()
    private lateinit var owner: BrowserLocalNetworkPermission
    @Volatile private var state = LocalNetworkPermission.State.DENIED
    @Volatile private var history = LocalNetworkPermission.RequestedHistory(false, false)
    @Volatile private var rationale = false
    @Volatile private var pageActive = true
    @Volatile private var settingsOwner: Any? = null
    private var settingsFocus: ((Boolean) -> Unit)? = null
    private val settingsReturns = CopyOnWriteArrayList<() -> Unit>()
    private val runtimeTickets = CopyOnWriteArrayList<FirstUseRuntimePermissionGate.Ticket>()
    private var runtimeFailure = false
    private var runtimeSynchronousResult = false
    private var settingsFailure = false
    private var settingsSynchronousResult = false
    private var refreshes = 0

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        owner = BrowserLocalNetworkPermission(activity, runtimeGate = gate,
            launchRuntime = { ticket, permissions ->
                assertEquals(listOf(LocalNetworkPermission.PERMISSION), permissions.toList())
                runtimeTickets += ticket
                if (runtimeSynchronousResult) {
                    state = LocalNetworkPermission.State.GRANTED
                    owner.runtimeResult(requireNotNull(gate.complete(mapOf(LocalNetworkPermission.PERMISSION to true))))
                }
                if (runtimeFailure) throw SecurityException("synthetic runtime failure")
            },
            settingsBusy = { settingsOwner != null },
            acquireSettings = { ticket, focus ->
                if (settingsOwner != null || gate.busy) false else { settingsOwner = ticket; settingsFocus = focus; true }
            },
            releaseSettings = { ticket -> if (settingsOwner === ticket) { settingsOwner = null; settingsFocus = null } },
            launchSettings = { intent, returned ->
                assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
                settingsReturns += returned
                if (settingsSynchronousResult) {
                    state = LocalNetworkPermission.State.GRANTED
                    returned()
                }
                if (settingsFailure) throw SecurityException("synthetic settings failure")
            },
            pageCurrent = { pageActive }, refreshPage = { refreshes++ },
            readState = { state }, readHistory = { history },
            markRequested = { history = LocalNetworkPermission.RequestedHistory(true, true) },
            showRationale = { rationale })
        compose.runOnUiThread {
            activity.setContentView(LinearLayout(activity).apply { addView(owner.view) })
            controller.windowFocusChanged(true)
        }
        awaitTag("browser-local-network-action")
    }

    @After fun cleanup() {
        compose.runOnUiThread { owner.dispose() }
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun click() = compose.onNodeWithTag("browser-local-network-action").performClick()

    private fun resultBelow(message: Int) {
        awaitTag("browser-local-network-result")
        compose.onNodeWithText(activity.getString(message)).fetchSemanticsNode()
        val button = compose.onNodeWithTag("browser-local-network-action").fetchSemanticsNode()
        val result = compose.onNodeWithTag("browser-local-network-result").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
    }

    @Test fun matchingGrantKeepsTheRowAndReportsUnderItsButton() {
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        assertTrue(gate.busy)
        assertEquals(1, runtimeTickets.size)
        compose.runOnUiThread {
            state = LocalNetworkPermission.State.GRANTED
            owner.runtimeResult(requireNotNull(gate.complete(mapOf(LocalNetworkPermission.PERMISSION to true))))
        }
        assertFalse(gate.busy)
        assertTrue(owner.shouldShow())
        resultBelow(R.string.hotspot_permission_granted)
    }

    @Test fun browserCardRefreshKeepsThePermissionRowAndItsResult() {
        lateinit var refresh: () -> Unit
        lateinit var parent: LinearLayout
        compose.runOnUiThread {
            (owner.view.parent as? android.view.ViewGroup)?.removeView(owner.view)
            parent = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            activity.setContentView(parent)
            refresh = BrowserSettingsMenu.addBrowserLink(parent, activity,
                newHintReporter = { { _, _ -> } }, localNetworkControl = owner,
                requestLocalNetwork = { error("The local control must own its own permission request") })
            controller.windowFocusChanged(true)
        }
        awaitTag("browser-local-network-action")
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        compose.runOnUiThread {
            state = LocalNetworkPermission.State.GRANTED
            owner.runtimeResult(requireNotNull(gate.complete(mapOf(LocalNetworkPermission.PERMISSION to true))))
        }
        resultBelow(R.string.hotspot_permission_granted)
        compose.runOnUiThread { refresh(); refresh() }
        assertSame("Card refresh must not detach the result-owning permission row", parent, owner.view.parent)
        resultBelow(R.string.hotspot_permission_granted)
    }

    @Test fun recreatedPageCanReportCurrentStateWithoutRestoringBusy() {
        compose.runOnUiThread {
            state = LocalNetworkPermission.State.GRANTED
            owner.reportCurrentState()
        }
        assertFalse("Reporting current state must not recreate a permission ticket", gate.busy)
        resultBelow(R.string.hotspot_permission_granted)
    }

    @Test fun uncertainRestoredDenialOffersRetryAndSettingsWithResultBelowSettingsButton() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        compose.runOnUiThread { owner.reportCurrentState() }
        awaitTag("browser-local-network-settings-action")
        resultBelow(R.string.settings_local_network_unknown)
        compose.onNodeWithTag("browser-local-network-settings-action").performClick()
        await { settingsReturns.size == 1 }
        compose.runOnUiThread {
            state = LocalNetworkPermission.State.GRANTED
            settingsReturns.single()()
        }
        awaitTag("browser-local-network-settings-result")
        val settings = compose.onNodeWithTag("browser-local-network-settings-action").fetchSemanticsNode()
        val result = compose.onNodeWithTag("browser-local-network-settings-result").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= settings.boundsInWindow.bottom)
        assertFalse(gate.busy)
    }

    @Test fun uncertainRestoredDenialLetsTheUserRetryEvenWithOldHistory() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        compose.runOnUiThread { owner.reportCurrentState() }
        awaitTag("browser-local-network-settings-action")
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        assertTrue("Retry uses runtime request instead of guessing a permanent denial", settingsReturns.isEmpty())
    }

    @Test fun unchangedSettingsReturnKeepsTheNeutralRecoveryChoices() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        compose.runOnUiThread { owner.reportCurrentState() }
        awaitTag("browser-local-network-settings-action")
        compose.onNodeWithTag("browser-local-network-settings-action").performClick()
        await { settingsReturns.size == 1 }
        compose.runOnUiThread { settingsReturns.single()() }
        awaitTag("browser-local-network-settings-result")
        val button = compose.onNodeWithTag("browser-local-network-settings-action").fetchSemanticsNode()
        val result = compose.onNodeWithTag("browser-local-network-settings-result").fetchSemanticsNode()
        assertTrue(result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals("The old primary feedback must not duplicate the settings result", 0,
            compose.onAllNodes(hasTestTag("browser-local-network-result")).fetchSemanticsNodes().size)
        compose.onNodeWithText(activity.getString(R.string.settings_local_network_unknown)).fetchSemanticsNode()
        awaitTag("browser-local-network-action")
        awaitTag("browser-local-network-settings-action")
        assertEquals(LocalNetworkPermission.RequestedHistory(true, true), history)
    }

    @Test fun uncertainSettingsLaunchFailureBelongsBelowTheSettingsButton() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        settingsFailure = true
        compose.runOnUiThread { owner.reportCurrentState() }
        awaitTag("browser-local-network-settings-action")
        compose.onNodeWithTag("browser-local-network-settings-action").performClick()
        awaitTag("browser-local-network-settings-result")
        val button = compose.onNodeWithTag("browser-local-network-settings-action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("browser-local-network-settings-result").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        compose.onNodeWithText(activity.getString(R.string.settings_system_settings_unavailable)).fetchSemanticsNode()
        assertNull(settingsOwner)
    }

    @Test fun cancelAndMismatchedKeysNeverMarkRequestedOrPreventRetry() {
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        assertEquals(LocalNetworkPermission.RequestedHistory(false, false), history)
        compose.runOnUiThread { owner.runtimeResult(requireNotNull(gate.complete(emptyMap()))) }
        resultBelow(R.string.first_use_permission_canceled)
        assertEquals(LocalNetworkPermission.RequestedHistory(false, false), history)
        click()
        await { runtimeTickets.size == 2 && gate.busy }
        compose.runOnUiThread { owner.runtimeResult(requireNotNull(gate.complete(mapOf("synthetic.other" to false)))) }
        resultBelow(R.string.settings_logs_action_failed)
        assertEquals(LocalNetworkPermission.RequestedHistory(false, false), history)
        click()
        await { runtimeTickets.size == 3 && gate.busy }
    }

    @Test fun canceledRequestDoesNotUndoAnotherOwnersHistoryWrite() {
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        compose.runOnUiThread {
            // Another Activity records its own completed local permission request.
            history = LocalNetworkPermission.RequestedHistory(true, true)
            owner.runtimeResult(requireNotNull(gate.complete(emptyMap())))
        }
        assertEquals("Cancel must not roll back the other owner", LocalNetworkPermission.RequestedHistory(true, true), history)
        resultBelow(R.string.first_use_permission_canceled)
    }

    @Test fun denialAndCanceledResultBelongToTheTrigger() {
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        compose.runOnUiThread {
            owner.runtimeResult(requireNotNull(gate.complete(mapOf(LocalNetworkPermission.PERMISSION to false))))
        }
        resultBelow(R.string.first_use_permission_not_granted)
        // Android can still show a rationale, so a second click requests again.
        compose.runOnUiThread { rationale = true; owner.refresh() }
        click()
        await { runtimeTickets.size == 2 && gate.busy }
        compose.runOnUiThread { owner.runtimeResult(requireNotNull(gate.complete(emptyMap()))) }
        resultBelow(R.string.first_use_permission_canceled)
    }

    @Test fun busyDoesNotWriteHistoryOrLaunchAnotherPermissionRequest() {
        val other = requireNotNull(gate.acquire(Any(), listOf("synthetic.other")))
        click()
        resultBelow(R.string.first_use_permission_busy)
        assertEquals(LocalNetworkPermission.RequestedHistory(false, false), history)
        assertTrue(runtimeTickets.isEmpty())
        assertTrue(gate.cancel(other))
    }

    @Test fun synchronousRuntimeFailureRestoresHistoryAndReleasesGate() {
        runtimeFailure = true
        click()
        resultBelow(R.string.settings_logs_action_failed)
        assertEquals(LocalNetworkPermission.RequestedHistory(false, false), history)
        assertFalse(gate.busy)
    }

    @Test fun callbackBeforeRuntimeLauncherThrowsIsNotRolledBackOrMisreported() {
        runtimeSynchronousResult = true
        runtimeFailure = true
        click()
        resultBelow(R.string.hotspot_permission_granted)
        assertEquals(LocalNetworkPermission.RequestedHistory(true, true), history)
        assertFalse(gate.busy)
    }

    @Test fun settingsRoundTripAndLateCallbackCannotConsumeNewSettingsTicket() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        compose.runOnUiThread { owner.refresh() }
        click()
        await { settingsReturns.size == 1 }
        assertEquals(1, settingsReturns.size)
        val first = requireNotNull(settingsOwner)
        compose.runOnUiThread {
            owner.settingsFocusChanged(false)
            state = LocalNetworkPermission.State.GRANTED
            owner.settingsFocusChanged(true)
        }
        resultBelow(R.string.hotspot_permission_granted)
        assertNull(settingsOwner)
        click()
        await { settingsReturns.size == 2 }
        assertEquals(2, settingsReturns.size)
        val second = requireNotNull(settingsOwner)
        assertNotSame(first, second)
        compose.runOnUiThread { settingsReturns[0]() }
        assertSame("late result must not release newer request", second, settingsOwner)
        compose.runOnUiThread {
            state = LocalNetworkPermission.State.DENIED
            settingsReturns[1]()
        }
        assertNull(settingsOwner)
        resultBelow(R.string.first_use_permission_not_granted)
        assertEquals(2, refreshes)
    }

    @Test fun synchronousSettingsFailureReleasesBusyTicket() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        settingsFailure = true
        compose.runOnUiThread { owner.refresh() }
        click()
        resultBelow(R.string.settings_system_settings_unavailable)
        assertNull(settingsOwner)
    }

    @Test fun callbackBeforeSettingsLauncherThrowsIsNotReportedAsFailure() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        settingsSynchronousResult = true
        settingsFailure = true
        compose.runOnUiThread { owner.refresh() }
        click()
        resultBelow(R.string.hotspot_permission_granted)
        assertNull(settingsOwner)
        assertEquals(1, refreshes)
    }

    @Test fun pageRetirementPreventsOldRuntimeResultFromShowingOnReturn() {
        click()
        await { runtimeTickets.size == 1 && gate.busy }
        compose.runOnUiThread {
            pageActive = false
            owner.retire()
            state = LocalNetworkPermission.State.GRANTED
            owner.runtimeResult(requireNotNull(gate.complete(mapOf(LocalNetworkPermission.PERMISSION to true))))
            pageActive = true
            owner.refresh()
        }
        assertEquals(0, compose.onAllNodes(hasTestTag("browser-local-network-result")).fetchSemanticsNodes().size)
    }

    @Test fun leavingThePageKeepsSettingsBusyUntilItsRealReturnWithoutStaleFeedback() {
        history = LocalNetworkPermission.RequestedHistory(true, true)
        compose.runOnUiThread { owner.refresh() }
        click()
        await { settingsReturns.size == 1 }
        val ticket = requireNotNull(settingsOwner)
        val focus = requireNotNull(settingsFocus)
        compose.runOnUiThread {
            pageActive = false
            owner.retire()
        }
        assertSame("a settings window may still be open", ticket, settingsOwner)
        compose.runOnUiThread {
            focus(false)
            state = LocalNetworkPermission.State.GRANTED
            focus(true)
        }
        assertNull(settingsOwner)
        compose.runOnUiThread {
            pageActive = true
            owner.refresh()
            settingsReturns.single()()
        }
        assertEquals(0, compose.onAllNodes(hasTestTag("browser-local-network-result")).fetchSemanticsNodes().size)
        assertEquals(0, refreshes)
    }
}
