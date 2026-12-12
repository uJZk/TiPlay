package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiDiagnosticSwitchTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private val savedProbe by lazy { DiagnosticSavedComposeProbe(compose) }
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: Activity
    private lateinit var page: BrowserAdvancedPage
    private var changes = 0
    private var showLogsCalls = 0
    private val label get() = activity.getString(R.string.settings_debug_logging)

    @Before fun setup() {
        assertFalse("previous diagnostic worker must have completed", DiagnosticLogActions.busy)
        DiagnosticLogs.resetForTest()
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        DiagnosticLogActions.hostResumed(activity)
        acknowledgePendingOutcome(activity)
        activity.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
        page = newPage(activity)
        activity.setContentView(page.view)
        awaitLabel()
    }

    @After fun cleanup() {
        await { !DiagnosticLogActions.busy }
        if (!activity.isDestroyed) {
            acknowledgePendingOutcome(activity)
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
        RawTraffic.clear()
        DiagnosticLogs.resetForTest()
    }

    private fun newPage(host: Activity) = BrowserAdvancedPage(host,
        changed = { changes++ }, returnToMain = {}, showLogs = { showLogsCalls++ })

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun awaitLabel() = await {
        compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
    }

    private fun awaitChecked(value: Boolean) = await {
        val node = compose.onAllNodes(hasText(label)).fetchSemanticsNodes().singleOrNull()
        node != null && node.config[SemanticsProperties.ToggleableState] ==
            (if (value) ToggleableState.On else ToggleableState.Off)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun reportEnabled(): Boolean? {
        val label = activity.getString(R.string.settings_view_logs)
        val node = compose.onAllNodes(hasText(label)).fetchSemanticsNodes().singleOrNull() ?: return null
        return !node.config.contains(SemanticsProperties.Disabled)
    }

    private fun acknowledgeInlineStop() {
        await { compose.onAllNodes(hasTestTag("diagnostic-capture-feedback-dismiss")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
        await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
    }

    /** A plain ComponentActivity does not forward the product host's lifecycle callbacks. */
    private fun acknowledgePendingOutcome(host: Activity) {
        if (DiagnosticLogActions.hasPendingSwitchOutcome()) {
            // An unacknowledged switch result is not an AlertDialog. Attach an
            // actual owner and acknowledge through its visible close action.
            val cleanupPage = BrowserAdvancedPage(host, changed = {}, returnToMain = {}, showLogs = {})
            host.setContentView(cleanupPage.view)
            await {
                DiagnosticLogActions.pendingSwitchOutcomeId()?.let { DiagnosticLogActions.switchReady(host, it) }
                compose.onAllNodes(hasTestTag("diagnostic-capture-feedback-dismiss")).fetchSemanticsNodes().size == 1
            }
            acknowledgeInlineStop()
        }
        if (!DiagnosticLogActions.presentPending(host)) return
        shadowOf(Looper.getMainLooper()).idle()
        if (DiagnosticLogActions.presentPending(host)) {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = requireNotNull(ShadowDialog.getShownDialogs().lastOrNull { it.isShowing })
            assertTrue(dialog.isShowing)
            if (dialog is ComponentDialog) {
                outcomeProbe.await { outcomeProbe.hasTag(dialog, "diagnostic-error-dialog") || outcomeProbe.hasTag(dialog, "diagnostic-result-dialog") }
                if (outcomeProbe.hasTag(dialog, "diagnostic-error-dialog")) outcomeProbe.close(dialog)
                else savedProbe.click(dialog, "close")
            } else requireNotNull(dialog.window?.decorView?.findViewWithTag<Button>(R.string.close)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse(DiagnosticLogActions.presentPending(host))
    }

    private fun acknowledgeStopFailure() {
        await { !DiagnosticLogActions.busy && reportEnabled() == true }
        val dialog = outcomeProbe.dialog()
        outcomeProbe.assertMessage(dialog, activity.getString(R.string.settings_logs_action_failed))
        assertFalse(DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.SAVE))
        outcomeProbe.close(dialog)
        assertFalse(dialog.isShowing)
    }

    /** Hold the real capture monitor, so a real STOP worker cannot finish until released. */
    private class CaptureLock : AutoCloseable {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val lock = RawTraffic::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(null)
        private val holder = Thread {
            synchronized(lock) {
                entered.countDown()
                release.await()
            }
        }.also { it.isDaemon = true; it.start() }

        init {
            if (!entered.await(5, TimeUnit.SECONDS)) {
                release.countDown()
                holder.join(5_000)
                fail("capture monitor not acquired")
            }
        }

        override fun close() {
            release.countDown()
            holder.join(5_000)
            assertFalse("capture monitor holder did not finish", holder.isAlive)
        }
    }

    @Test fun enablingPersistsSynchronouslyAndStartsCaptureWithoutReconnect() {
        compose.onNodeWithText(label).assertIsOff().performClick()
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertTrue(RawTraffic.enabled)
        assertEquals(0, changes)
        assertFalse(DiagnosticLogDialog.claimRestartPrompt())
        compose.onNodeWithText(label).assertIsOn()
    }

    @Test fun externalPersistedLevelChangesRefreshAttachedPageWithoutSavingAgain() {
        compose.runOnIdle { AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG) }
        await {
            val node = compose.onAllNodes(hasText(label)).fetchSemanticsNodes().singleOrNull()
            node != null && node.config[SemanticsProperties.ToggleableState] == ToggleableState.On
        }
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        compose.runOnIdle { AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD) }
        await {
            val node = compose.onAllNodes(hasText(label)).fetchSemanticsNodes().singleOrNull()
            node != null && node.config[SemanticsProperties.ToggleableState] == ToggleableState.Off
        }
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertEquals(0, changes)
    }

    @Test fun stopUsesRealBusyAndRejectsSameFrameStaleClicks() {
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).assertIsOn()
        val action = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        await { reportEnabled() == true }
        val reportAction = requireNotNull(compose.onNodeWithText(activity.getString(R.string.settings_view_logs))
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val lock = CaptureLock()
        try {
            compose.runOnIdle {
                action()
                reportAction() // old enabled semantics; live busy state must still reject it
                action() // queued from the previous enabled frame; must not re-enable capture
            }
            await { DiagnosticLogActions.busy && reportEnabled() == false }
            compose.onNodeWithText(label).assertIsNotEnabled()
            assertEquals(0, changes)
            assertEquals(0, showLogsCalls)
        } finally {
            lock.close()
        }
        await { !DiagnosticLogActions.busy && reportEnabled() == true }
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertFalse(RawTraffic.enabled)
        awaitChecked(false)
        compose.onNodeWithText(label).assertIsOff()
        assertEquals(0, changes)
    }

    @Test fun externalStopBusyUpdatesCurrentAndRecreatedPageAfterOwnerDestroyed() {
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).assertIsOn()
        val old = activity
        val toastCount = ShadowToast.shownToastCount()
        val lock = CaptureLock()
        try {
            DiagnosticLogActions.perform(old, DiagnosticLogAction.STOP)
            await { DiagnosticLogActions.busy && reportEnabled() == false }
            compose.onNodeWithText(label).assertIsNotEnabled()
            compose.runOnIdle {
                DiagnosticLogActions.hostPaused(old)
                controller.pause().stop().destroy()
            }
            assertTrue(old.isDestroyed)
            controller = Robolectric.buildActivity(ComponentActivity::class.java)
            activity = controller.get()
            activity.setTheme(R.style.Theme_TiPlayNative)
            controller.setup()
            DiagnosticLogActions.hostResumed(activity)
            page = newPage(activity)
            activity.setContentView(page.view)
            awaitLabel()
            await { reportEnabled() == false }
            compose.onNodeWithText(label).assertIsNotEnabled()
        } finally {
            lock.close()
        }
        await {
            !DiagnosticLogActions.busy && reportEnabled() == true && ShadowToast.shownToastCount() > toastCount &&
                ShadowToast.getTextOfLatestToast() == activity.getString(R.string.settings_capture_cleared)
        }
        assertTrue(DiagnosticLogActions.runWhenIdle {})
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        awaitChecked(false)
        compose.onNodeWithText(label).assertIsOff()
        assertEquals(0, changes)
        assertEquals(0, showLogsCalls)
    }

    @Test fun switchHasRoleAndMinimumTouchHeight() {
        val node = compose.onNodeWithText(label).fetchSemanticsNode()
        assertEquals(Role.Switch, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
    }

    @Test fun actualA2uiModelDrivesDisplayWithoutSendingDiagnosticData() {
        val marker = "synthetic-private-device-log-9876"
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
        RawTraffic.record("test/input", marker.toByteArray())
        val incoming = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        lateinit var processor: Processor
        val surface = A2uiDiagnosticSwitchView(activity,
            read = { RawTraffic.enabled },
            isBusy = { DiagnosticLogActions.busy }, change = { fail("model update must not save") },
            processorFactory = { catalog ->
                val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                object : Processor by actual {
                    override fun processMessage(message: A2uiServerToClientMessage) {
                        incoming.add(message)
                        actual.processMessage(message)
                    }
                }.also { processor = it }
            })
        try {
            activity.setContentView(surface.view)
            awaitLabel()
            compose.onNodeWithText(label).assertIsOn()
            val create = incoming.filterIsInstance<A2uiCreateSurfaceMessage>().single()
            assertFalse(create.shouldSendDataModel)
            assertTrue(incoming.filterIsInstance<A2uiUpdateDataModelMessage>().all { it.value is Boolean })
            assertFalse(incoming.any { it.toString().contains(marker) })
            assertFalse(incoming.any { it.toString().contains(activity.filesDir.absolutePath) })
            processor.processMessage(A2uiUpdateDataModelMessage("diagnostic-capture", "/selected", false))
            awaitChecked(false)
            compose.onNodeWithText(label).assertIsOff()
            assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
            assertTrue(RawTraffic.enabled)
        } finally {
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun externalStopFailureRereadsActualPersistedLevelAndShowsFailure() {
        for (saveBeforeFailure in listOf(false, true)) {
            compose.onNodeWithText(label).assertIsOff().performClick()
            compose.onNodeWithText(label).assertIsOn()
            assertTrue("test capture must contain data", RawTraffic.compressedBytes > 0)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.STOP, execute = { context, _ ->
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    if (saveBeforeFailure) AirPlayPersistence.saveDiagnosticLogLevel(context, DiagnosticLogLevel.STANDARD)
                    throw IllegalStateException("test failure")
                })
                await { entered.count == 0L && DiagnosticLogActions.busy && reportEnabled() == false }
                compose.onNodeWithText(label).assertIsNotEnabled()
            } finally {
                release.countDown()
            }
            acknowledgeStopFailure()
            if (saveBeforeFailure) {
                assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
                assertTrue("failure after saving STANDARD can leave capture data", RawTraffic.compressedBytes > 0)
                awaitChecked(false)
                compose.onNodeWithText(label).assertIsOff()
            } else {
                assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
                awaitChecked(true)
                compose.onNodeWithText(label).assertIsOn()
                compose.onNodeWithText(label).performClick()
                await { !DiagnosticLogActions.busy && reportEnabled() == true }
                awaitChecked(false)
                compose.onNodeWithText(label).assertIsOff()
                acknowledgeInlineStop()
            }
            assertEquals(0, changes)
        }
    }
}
