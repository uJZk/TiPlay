package com.shilapi.xcertplay

import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.diagnostics.RawTraffic
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.shadows.ShadowToast

/** The delegate updates in-memory prefs before reporting a simulated commit failure. */
class DiagnosticCommitFailureActivity : ComponentActivity() {
    class FailureGate(val holdWorker: Boolean) {
        val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        @Volatile private var worker: Thread? = null
        var afterMemoryUpdate: (() -> Unit)? = null

        fun fail(editor: SharedPreferences.Editor): Boolean {
            worker = Thread.currentThread()
            entered.countDown()
            if (holdWorker) check(release.await(30, TimeUnit.SECONDS))
            // Android may have updated memory even when commit reports false. The fixture
            // models that contract; it does not claim the backing disk write failed.
            editor.apply()
            afterMemoryUpdate?.invoke()
            return false
        }

        fun unblockAndJoin() {
            release.countDown()
            worker?.takeIf { it !== Thread.currentThread() }?.let {
                it.join(5_000)
                check(!it.isAlive) { "diagnostic worker did not finish" }
            }
        }
    }

    private val nextFailure = AtomicReference<FailureGate?>(null)

    fun failNextDiagnosticCommit(holdWorker: Boolean): FailureGate =
        FailureGate(holdWorker).also { check(nextFailure.compareAndSet(null, it)) }

    fun cancelFailure() { nextFailure.getAndSet(null)?.unblockAndJoin() }

    private fun wrapPreferences(name: String, delegate: SharedPreferences): SharedPreferences {
        if (name != "xcertplay_airplay") return delegate
        return object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val editor = delegate.edit()
                return object : SharedPreferences.Editor by editor {
                    private var diagnosticValueTouched = false
                    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                        if (key == "diagnostic_capture_active") diagnosticValueTouched = true
                        editor.putBoolean(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        val gate = if (diagnosticValueTouched) nextFailure.getAndSet(null) else null
                        return gate?.fail(editor) ?: editor.commit()
                    }
                }
            }
        }
    }

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        wrapPreferences(name, super.getSharedPreferences(name, mode))

    private val appWrapper: Context by lazy {
        object : ContextWrapper(super.getApplicationContext()) {
            override fun getApplicationContext(): Context = this
            // Context's default implementation forwards to applicationContext. Since
            // this fixture intentionally returns itself, forward directly to the real
            // application to avoid recursive component registration and teardown.
            override fun registerComponentCallbacks(callback: ComponentCallbacks) =
                baseContext.registerComponentCallbacks(callback)
            override fun unregisterComponentCallbacks(callback: ComponentCallbacks) =
                baseContext.unregisterComponentCallbacks(callback)
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                wrapPreferences(name, super.getSharedPreferences(name, mode))
        }
    }

    override fun getApplicationContext(): Context = appWrapper
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class DiagnosticCommitFailureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private lateinit var controller: ActivityController<DiagnosticCommitFailureActivity>
    private val activity get() = controller.get()
    private lateinit var page: BrowserAdvancedPage
    private var changes = 0
    private var activeGate: DiagnosticCommitFailureActivity.FailureGate? = null
    private val label get() = activity.getString(R.string.settings_debug_logging)

    @Before fun setup() {
        assertFalse(DiagnosticLogActions.busy)
        DiagnosticLogs.resetForTest()
        controller = Robolectric.buildActivity(DiagnosticCommitFailureActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        activity.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
        page = BrowserAdvancedPage(activity, changed = { changes++ }, returnToMain = {}, showLogs = {})
        activity.setContentView(page.view)
        await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        awaitChecked(false)
    }

    @After fun cleanup() {
        try {
            activeGate?.unblockAndJoin()
            activity.cancelFailure()
            await { !DiagnosticLogActions.busy }
            cleanupRetainedSwitchResult()
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            RawTraffic.clear()
            DiagnosticLogs.resetForTest()
        } finally {
            if (!activity.isDestroyed) controller.pause().stop().destroy()
        }
    }

    /** Prevent an already-failed test from contaminating the next test's coordinator. */
    private fun cleanupRetainedSwitchResult() {
        if (!DiagnosticLogActions.hasPendingSwitchOutcome()) return
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = controller.get()
        var acknowledge: (() -> Unit)? = null
        val presenter = object : DiagnosticSwitchPresenter {
            override fun canPresentStop() = true
            override fun presentStop(outcomeId: Long, message: Int, persistent: Boolean, done: () -> Unit): Boolean {
                acknowledge = done
                return true
            }
            override fun retireStop() = Unit
        }
        val registration = DiagnosticLogActions.registerSwitch(host, presenter)
        try {
            DiagnosticLogActions.hostResumed(host)
            await {
                DiagnosticLogActions.pendingSwitchOutcomeId()?.let { DiagnosticLogActions.switchReady(host, it) }
                acknowledge?.also { acknowledge = null }?.invoke()
                !DiagnosticLogActions.hasPendingSwitchOutcome()
            }
        } finally {
            registration.close()
            DiagnosticLogActions.hostPaused(host)
            controller.pause().stop().destroy()
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun acknowledgeSuccessfulSwitchStop() {
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_capture_cleared))).fetchSemanticsNodes().size == 1 }
        assertTrue("The successful STOP remains pending until it is acknowledged", DiagnosticLogActions.hasPendingSwitchOutcome())
        compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
        await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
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

    private fun acknowledgeStopFailure() {
        await { !DiagnosticLogActions.busy && reportEnabled() == true }
        val dialog = outcomeProbe.dialog()
        outcomeProbe.assertMessage(dialog, activity.getString(R.string.settings_logs_action_failed))
        assertFalse(DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.SAVE))
        outcomeProbe.close(dialog)
        assertFalse(dialog.isShowing)
    }

    private fun assertDialogMatchesCapture(isCapturing: Boolean) {
        val logs = DiagnosticLogDialog(activity)
        try {
            val probe = DiagnosticLogComposeProbe(compose)
            val dialog = probe.show(logs)
            assertTrue(dialog.isShowing)
            val standard = listOf("save", "share")
            val capture = listOf("stop-export", "stop-share")
            for (tag in standard) assertEquals(if (isCapturing) 0 else 1, probe.count(tag))
            for (tag in capture) assertEquals(if (isCapturing) 1 else 0, probe.count(tag))
        } finally {
            compose.runOnIdle { logs.close() }
        }
    }

    @Test fun failedEnableCommitKeepsCaptureOffAndRetryCanStartIt() {
        val previousToastCount = ShadowToast.shownToastCount()
        activeGate = activity.failNextDiagnosticCommit(holdWorker = false)
        compose.onNodeWithText(label).performClick()
        await {
            activeGate!!.entered.count == 0L && compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed)))
                .fetchSemanticsNodes().size == 1
        }
        val action = compose.onNodeWithText(label).fetchSemanticsNode()
        val result = compose.onNodeWithTag("diagnostic-capture-feedback").fetchSemanticsNode()
        assertEquals(Role.Switch, action.config[SemanticsProperties.Role])
        assertTrue("Feedback must follow its triggering switch", result.boundsInWindow.top >= action.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
        assertEquals(previousToastCount, ShadowToast.shownToastCount())
        compose.runOnIdle { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE }
        awaitChecked(false)
        assertTrue(compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed))).fetchSemanticsNodes().isEmpty())
        // The in-memory preference changed although the runtime capture did not.
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertFalse(RawTraffic.enabled)
        awaitChecked(false)
        // A later non-user initializer may receive the already-mutated preference;
        // it must not start raw capture after the failed enable.
        DiagnosticLogs.initialize(activity, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertFalse(RawTraffic.enabled)
        assertEquals(DiagnosticLogLevel.STANDARD, DiagnosticLogPolicy.level)
        awaitChecked(false)
        assertEquals(0, changes)
        assertDialogMatchesCapture(isCapturing = false)
        compose.onNodeWithText(label).performClick()
        await { RawTraffic.enabled }
        awaitChecked(true)
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertEquals(0, changes)
    }

    @Test fun failedStopCommitKeepsCaptureOnAndRetryCanStopIt() {
        compose.onNodeWithText(label).performClick()
        await { RawTraffic.enabled }
        awaitChecked(true)
        val gate = activity.failNextDiagnosticCommit(holdWorker = true)
        activeGate = gate
        try {
            compose.onNodeWithText(label).performClick()
            await { gate.entered.count == 0L && DiagnosticLogActions.busy && reportEnabled() == false }
            compose.onNodeWithText(label).assertIsNotEnabled()
        } finally {
            gate.unblockAndJoin()
        }
        await { !DiagnosticLogActions.busy && compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed))).fetchSemanticsNodes().size == 1 }
        val failed = compose.onNodeWithTag("diagnostic-capture-feedback").fetchSemanticsNode()
        val trigger = compose.onNodeWithText(label).fetchSemanticsNode()
        assertTrue("Stop failure follows the triggering switch", failed.boundsInWindow.top >= trigger.boundsInWindow.bottom)
        assertFalse(DiagnosticLogActions.tryPerform(activity, DiagnosticLogAction.SAVE))
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS) }
        assertTrue("A failed STOP requires explicit confirmation", DiagnosticLogActions.hasPendingSwitchOutcome())
        compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
        await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
        // The in-memory preference changed, while the actual capture is still active.
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertTrue(RawTraffic.enabled)
        awaitChecked(true)
        // A later non-user initializer must not stop a capture whose stop commit failed.
        DiagnosticLogs.initialize(activity, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertTrue(RawTraffic.enabled)
        assertEquals(DiagnosticLogLevel.DEBUG, DiagnosticLogPolicy.level)
        awaitChecked(true)
        assertEquals(0, changes)
        assertDialogMatchesCapture(isCapturing = true)
        compose.onNodeWithText(label).performClick()
        await { !DiagnosticLogActions.busy && !RawTraffic.enabled && reportEnabled() == true }
        awaitChecked(false)
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_capture_cleared))).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
        await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertEquals(0, changes)
    }

    @Test fun failedStopWhileAdvancedHiddenIsDeliveredWhenPageReturns() {
        compose.onNodeWithText(label).performClick()
        await { RawTraffic.enabled }
        awaitChecked(true)
        val gate = activity.failNextDiagnosticCommit(holdWorker = true)
        activeGate = gate
        try {
            compose.onNodeWithText(label).performClick()
            await { gate.entered.count == 0L && DiagnosticLogActions.busy }
            compose.runOnIdle { page.view.visibility = View.GONE }
        } finally { gate.unblockAndJoin() }
        await { !DiagnosticLogActions.busy && DiagnosticLogActions.hasPendingSwitchOutcome() }
        assertTrue("The result remains retained while the page is hidden", DiagnosticLogActions.hasPendingSwitchOutcome())
        compose.runOnIdle { page.view.visibility = View.VISIBLE }
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed))).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("diagnostic-capture-feedback-dismiss").performClick()
        await { !DiagnosticLogActions.hasPendingSwitchOutcome() }
        assertTrue("A failed stop leaves the actual capture running", RawTraffic.enabled)
    }

    @Test fun reentrantInitializerCannotStartCaptureBeforeEnableCommitReportsFailure() {
        val observed = mutableListOf<Boolean>()
        val gate = activity.failNextDiagnosticCommit(holdWorker = false)
        activeGate = gate
        gate.afterMemoryUpdate = {
            // Model a same-thread preference listener reentering before commit returns.
            DiagnosticLogs.initialize(activity, AirPlayPersistence.loadDiagnosticLogLevel(activity))
            observed.add(RawTraffic.enabled)
        }
        compose.onNodeWithText(label).performClick()
        await {
            gate.entered.count == 0L && compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed)))
                .fetchSemanticsNodes().size == 1
        }
        assertEquals(listOf(false), observed)
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertFalse(RawTraffic.enabled)
        assertEquals(DiagnosticLogLevel.STANDARD, DiagnosticLogPolicy.level)
        awaitChecked(false)
    }

    @Test fun failedEnableConfigurationHoldsActualStateBeforeAndAfterConfigure() {
        for (failAfterConfigure in listOf(false, true)) {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            var failNext = true
            page = BrowserAdvancedPage(activity, changed = { changes++ }, returnToMain = {}, showLogs = {},
                saveDiagnosticLevel = { context, level ->
                    if (failNext) {
                        failNext = false
                        DiagnosticLogs.saveLevelForTest(context, level, configure = { real ->
                            if (failAfterConfigure) real()
                            throw IllegalStateException("test configuration failure")
                        })
                    } else AirPlayPersistence.saveDiagnosticLogLevel(context, level)
                })
            activity.setContentView(page.view)
            await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            awaitChecked(false)
            compose.onNodeWithText(label).performClick()
            await {
                compose.onAllNodes(hasText(activity.getString(R.string.settings_logs_action_failed))).fetchSemanticsNodes().size == 1
            }
            assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
            assertEquals(failAfterConfigure, RawTraffic.enabled)
            awaitChecked(failAfterConfigure)
            // Deliberately pass the opposite level: hold preserves what actually happened.
            DiagnosticLogs.initialize(activity, if (failAfterConfigure) DiagnosticLogLevel.STANDARD else DiagnosticLogLevel.DEBUG)
            assertEquals(failAfterConfigure, RawTraffic.enabled)
            assertEquals(if (failAfterConfigure) DiagnosticLogLevel.DEBUG else DiagnosticLogLevel.STANDARD,
                DiagnosticLogPolicy.level)
            awaitChecked(failAfterConfigure)
            assertEquals(0, changes)
            // A new explicit action is accepted and reconciles configuration.
            compose.onNodeWithText(label).performClick()
            if (failAfterConfigure) {
                await { !DiagnosticLogActions.busy && !RawTraffic.enabled && reportEnabled() == true }
                awaitChecked(false)
                acknowledgeSuccessfulSwitchStop()
            } else {
                await { RawTraffic.enabled }
                awaitChecked(true)
            }
        }
    }

    @Test fun failedStopConfigurationHoldsActualStateBeforeAndAfterConfigure() {
        for (failAfterConfigure in listOf(false, true)) {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            awaitChecked(true)
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.STOP, execute = { context, _ ->
                DiagnosticLogs.saveLevelForTest(context, DiagnosticLogLevel.STANDARD, configure = { real ->
                    if (failAfterConfigure) real()
                    throw IllegalStateException("test configuration failure")
                })
                null
            })
            acknowledgeStopFailure()
            assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
            assertEquals(!failAfterConfigure, RawTraffic.enabled)
            awaitChecked(!failAfterConfigure)
            DiagnosticLogs.initialize(activity, if (failAfterConfigure) DiagnosticLogLevel.DEBUG else DiagnosticLogLevel.STANDARD)
            assertEquals(!failAfterConfigure, RawTraffic.enabled)
            assertEquals(if (failAfterConfigure) DiagnosticLogLevel.STANDARD else DiagnosticLogLevel.DEBUG,
                DiagnosticLogPolicy.level)
            awaitChecked(!failAfterConfigure)
            assertEquals(0, changes)
            compose.onNodeWithText(label).performClick()
            if (failAfterConfigure) {
                await { RawTraffic.enabled }
                awaitChecked(true)
            } else {
                await { !DiagnosticLogActions.busy && !RawTraffic.enabled && reportEnabled() == true }
                awaitChecked(false)
                acknowledgeSuccessfulSwitchStop()
            }
        }
    }
}
