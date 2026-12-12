package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import java.io.Closeable
import java.util.concurrent.CountDownLatch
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
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticBusyObserverTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()

    @Before fun setup() {
        assertFalse("previous diagnostic worker must have completed", DiagnosticLogActions.busy)
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    }

    @After fun cleanup() {
        await { !DiagnosticLogActions.busy }
        if (!activity.isDestroyed) {
            DiagnosticLogActions.hostResumed(activity)
            shadowOf(Looper.getMainLooper()).idle()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    /** Calls the real global busy lifecycle and blocks its per-call operation deterministically. */
    private class BlockedOperation {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        @Volatile private var workerThread: Thread? = null

        fun start(activity: ComponentActivity, changed: () -> Unit = {}) {
            DiagnosticLogActions.performForTest(activity, DiagnosticLogAction.STOP, changed = changed,
                execute = { _, _ ->
                    workerThread = Thread.currentThread()
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    null
                })
            assertTrue("operation did not start", entered.await(5, TimeUnit.SECONDS))
            assertTrue(DiagnosticLogActions.busy)
        }

        fun release() { release.countDown() }

        fun finish() {
            release()
            workerThread?.let { worker ->
                worker.join(5_000)
                assertFalse("diagnostic worker did not exit", worker.isAlive)
            }
        }
    }

    @Test fun subscriberSeesInitialValueAndRealOperationTransitionsInOrderOnMain() {
        val values = mutableListOf<Boolean>()
        val onMain = mutableListOf<Boolean>()
        val registration = DiagnosticLogActions.observeBusy {
            values.add(it)
            onMain.add(Looper.myLooper() === Looper.getMainLooper())
        }
        val operation = BlockedOperation()
        try {
            await { values.size == 1 }
            assertEquals(listOf(false), values)
            operation.start(activity)
            await { values.size == 2 }
            assertEquals(listOf(false, true), values)
            operation.release()
            await { !DiagnosticLogActions.busy && values.size == 3 }
            assertEquals(listOf(false, true, false), values)
            assertTrue(onMain.all { it })
        } finally {
            operation.finish()
            await { !DiagnosticLogActions.busy }
            registration.close()
        }
    }

    @Test fun closingRegistrationDropsAlreadyQueuedInitialAndBusyNotifications() {
        val values = mutableListOf<Boolean>()
        val registration = DiagnosticLogActions.observeBusy { values.add(it) }
        val operation = BlockedOperation()
        try {
            // With the paused looper both the initial snapshot and busy=true remain queued.
            operation.start(activity)
            registration.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(values.isEmpty())
            operation.finish()
            await { !DiagnosticLogActions.busy }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(values.isEmpty())
        } finally {
            registration.close()
            operation.finish()
            await { !DiagnosticLogActions.busy }
        }
    }

    @Test fun newObserverTracksCompletionWhenStartingActivityWasDestroyed() {
        val oldValues = mutableListOf<Boolean>()
        val oldRegistration = DiagnosticLogActions.observeBusy { oldValues.add(it) }
        val operation = BlockedOperation()
        val newValues = mutableListOf<Boolean>()
        var newRegistration: Closeable? = null
        var oldChanges = 0
        try {
            await { oldValues == listOf(false) }
            operation.start(activity) { oldChanges++ }
            await { oldValues == listOf(false, true) }
            assertEquals(1, oldChanges)
            oldRegistration.close()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
            assertTrue(activity.isDestroyed)
            controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            DiagnosticLogActions.hostResumed(activity)
            newRegistration = DiagnosticLogActions.observeBusy { newValues.add(it) }
            await { newValues == listOf(true) }
            operation.release()
            await { !DiagnosticLogActions.busy && newValues == listOf(true, false) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(false, true), oldValues)
            assertEquals(1, oldChanges) // dead activity's completion callback is suppressed
        } finally {
            oldRegistration.close()
            newRegistration?.close()
            operation.finish()
            await { !DiagnosticLogActions.busy }
        }
    }

    @Test fun closedCaptureObserverDoesNotReceiveQueuedChanges() {
        var callbacks = 0
        val registration = DiagnosticLogs.observeCaptureState { callbacks++ }
        try {
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.DEBUG)
            registration.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, callbacks)
        } finally {
            registration.close()
            AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
            com.shilapi.xcertplay.diagnostics.RawTraffic.clear()
            DiagnosticLogs.resetForTest()
        }
    }
}
