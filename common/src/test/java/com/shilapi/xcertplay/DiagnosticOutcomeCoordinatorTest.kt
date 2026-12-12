package com.shilapi.xcertplay

import android.net.Uri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class DiagnosticOutcomeCoordinatorTest {
    @Test(timeout = 5_000) fun completionSurvivesRecreatedHostAndBlocksOverwriteUntilAcknowledged() {
        val state = DiagnosticOutcomeCoordinator()
        val oldHost = state.newHost()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/report.zip"), mimeType = "application/zip")
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_SHARE))
        val worker = Thread {
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
            assertTrue(state.saved(id, saved))
            assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED))
            done.countDown()
        }
        try {
            worker.start()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertTrue(state.isBusy())
            assertNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
            state.release(oldHost)
            val newHost = state.newHost()
            release.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertFalse(state.isBusy())
            assertTrue(state.hasPending())
            assertNull(state.tryStart(DiagnosticLogAction.SAVE))
            val outcome = requireNotNull(state.claim(newHost))
            assertEquals(DiagnosticLogAction.STOP_SHARE, outcome.action)
            assertEquals(saved, outcome.report)
            assertEquals(DiagnosticOutcomeCoordinator.Status.CLEANUP_FAILED, outcome.status)
            assertFalse(state.acknowledge(oldHost, id))
            assertTrue(state.acknowledge(newHost, id))
            assertFalse(state.acknowledge(newHost, id))
            assertNotNull(state.tryStart(DiagnosticLogAction.SAVE))
        } finally { release.countDown(); worker.join(2_000) }
    }

    @Test fun displayedButUnacknowledgedResultCanBeClaimedAfterRotation() {
        val state = DiagnosticOutcomeCoordinator()
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_SHARE))
        assertTrue(state.saved(id, DiagnosticExportStore.SavedReport(Uri.parse("content://test/report.zip"))))
        assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        val first = state.newHost()
        assertNotNull(state.claim(first))
        assertNull(state.claim(first))
        state.release(first) // Rotation dismissed the dialog, not an acknowledgement.
        val next = state.newHost()
        assertEquals(id, state.claim(next)?.id)
        assertFalse(state.acknowledge(first, id))
        assertTrue(state.acknowledge(next, id))
    }

    @Test fun cancellationRetainsSavedCheckpointAndOldCompletionsCannotOverwrite() {
        val state = DiagnosticOutcomeCoordinator()
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
        val report = DiagnosticExportStore.SavedReport(Uri.parse("content://test/report.zip"))
        assertTrue(state.saved(id, report))
        assertFalse(state.saved(id, report))
        assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.CANCELLED))
        assertFalse(state.complete(id, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        val host = state.newHost()
        val result = requireNotNull(state.claim(host))
        assertEquals(report, result.report)
        assertEquals(DiagnosticOutcomeCoordinator.Status.CANCELLED, result.status)
        assertTrue(state.acknowledge(host, id))
        val next = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
        assertFalse(state.complete(id, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        assertTrue(state.isBusy())
        assertTrue(state.complete(next, DiagnosticOutcomeCoordinator.Status.SUCCESS))
    }

    @Test fun leaseRejectsOtherHostsAndStaleAcknowledgementAcrossOperations() {
        val state = DiagnosticOutcomeCoordinator()
        val firstHost = state.newHost()
        val secondHost = state.newHost()
        val first = requireNotNull(state.tryStart(DiagnosticLogAction.SAVE))
        assertNull(state.claim(firstHost))
        assertFalse(state.acknowledge(firstHost, first))
        assertTrue(state.complete(first, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        assertEquals(first, state.claim(firstHost)?.id)
        assertNull(state.claim(secondHost))
        state.release(secondHost)
        assertNull(state.claim(secondHost))
        assertFalse(state.acknowledge(secondHost, first))
        state.release(firstHost)
        assertEquals(first, state.claim(secondHost)?.id)
        assertFalse(state.acknowledge(firstHost, first))
        assertTrue(state.acknowledge(secondHost, first))

        val next = requireNotNull(state.tryStart(DiagnosticLogAction.SHARE))
        assertTrue(state.complete(next, DiagnosticOutcomeCoordinator.Status.FAILED))
        assertEquals(next, state.claim(secondHost)?.id)
        assertFalse(state.acknowledge(secondHost, first))
        assertNull(state.claim(firstHost))
        assertTrue(state.acknowledge(secondHost, next))
        assertFalse(state.hasPending())
    }

    @Test fun cancelledBeforeSaveHasNoReportAndOldTokenCannotModifyNextOperation() {
        val state = DiagnosticOutcomeCoordinator()
        val host = state.newHost()
        val first = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_SHARE))
        assertTrue(state.complete(first, DiagnosticOutcomeCoordinator.Status.CANCELLED))
        val outcome = requireNotNull(state.claim(host))
        assertEquals(DiagnosticOutcomeCoordinator.Status.CANCELLED, outcome.status)
        assertNull(outcome.report)
        assertTrue(state.acknowledge(host, first))

        val next = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
        val stale = DiagnosticExportStore.SavedReport(Uri.parse("content://test/old.zip"))
        val actual = DiagnosticExportStore.SavedReport(Uri.parse("content://test/new.zip"))
        assertFalse(state.saved(first, stale))
        assertFalse(state.complete(first, DiagnosticOutcomeCoordinator.Status.FAILED))
        assertTrue(state.isBusy())
        assertTrue(state.saved(next, actual))
        assertTrue(state.complete(next, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        assertEquals(actual, state.claim(host)?.report)
        assertTrue(state.acknowledge(host, next))
    }

    @Test(timeout = 5_000) fun competingStartsPermitExactlyOneOperation() {
        val state = DiagnosticOutcomeCoordinator()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val results = java.util.Collections.synchronizedList(mutableListOf<Long?>())
        val workers = List(2) {
            Thread {
                ready.countDown()
                if (start.await(2, TimeUnit.SECONDS)) results.add(state.tryStart(DiagnosticLogAction.SAVE))
            }
        }
        try {
            workers.forEach(Thread::start)
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            workers.forEach { it.join(2_000); assertFalse(it.isAlive) }
            assertEquals(2, results.size)
            val winner = results.filterNotNull().single()
            assertEquals(1, results.count { it == null })
            assertTrue(state.complete(winner, DiagnosticOutcomeCoordinator.Status.SUCCESS))
            assertNull(state.tryStart(DiagnosticLogAction.SAVE))
        } finally {
            start.countDown()
            workers.forEach { it.join(2_000) }
        }
    }

    @Test fun delayedDismissOfOldOutcomeCannotReleaseNewOutcomeLease() {
        val state = DiagnosticOutcomeCoordinator()
        val host = state.newHost()
        val other = state.newHost()
        val first = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
        assertTrue(state.complete(first, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        assertEquals(first, state.claim(host)?.id)
        assertTrue(state.acknowledge(host, first))
        val second = requireNotNull(state.tryStart(DiagnosticLogAction.STOP_EXPORT))
        assertTrue(state.complete(second, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        assertEquals(second, state.claim(host)?.id)
        state.release(host, first) // An old dialog can dismiss after the next one opens.
        assertNull(state.claim(other))
        assertTrue(state.acknowledge(host, second))
    }

    @Test fun switchTargetSurvivesHostReleaseAndStaleHostCannotAcknowledge() {
        val state = DiagnosticOutcomeCoordinator()
        val oldHost = state.newHost()
        val newHost = state.newHost()
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.STOP,
            DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
        assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.SUCCESS))

        val original = requireNotNull(state.claim(oldHost))
        assertEquals(id, original.id)
        assertEquals(DiagnosticLogAction.STOP, original.action)
        assertEquals(DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH, original.target)
        state.release(oldHost, id)

        val reclaimed = requireNotNull(state.claim(newHost))
        assertEquals(original, reclaimed)
        assertFalse(state.acknowledge(oldHost, id))
        state.release(oldHost, id)
        assertNull("A stale host must not release the new lease", state.claim(oldHost))
        assertTrue(state.acknowledge(newHost, id))
        assertFalse(state.hasPending())
    }

    @Test fun pendingSwitchTargetCannotBeOverwrittenByDefaultOrOtherSwitchAction() {
        val state = DiagnosticOutcomeCoordinator()
        val host = state.newHost()
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.STOP,
            DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
        assertNull("Active operation must not be replaced by a default target", state.tryStart(DiagnosticLogAction.SAVE))
        assertNull(state.tryStart(DiagnosticLogAction.STOP, DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
        assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN))
        assertNull("Unacknowledged result must not be replaced by a default target", state.tryStart(DiagnosticLogAction.SAVE))
        assertNull(state.tryStart(DiagnosticLogAction.STOP, DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
        val pending = requireNotNull(state.claim(host))
        assertEquals(id, pending.id)
        assertEquals(DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH, pending.target)
        assertEquals(DiagnosticOutcomeCoordinator.Status.STOP_UNKNOWN, pending.status)
        assertTrue(state.acknowledge(host, id))

        val next = requireNotNull(state.tryStart(DiagnosticLogAction.SAVE))
        assertTrue(state.complete(next, DiagnosticOutcomeCoordinator.Status.SUCCESS))
        val nextOutcome = requireNotNull(state.claim(host))
        assertEquals(DiagnosticOutcomeCoordinator.Target.DEFAULT, nextOutcome.target)
        assertFalse("An old result id must not acknowledge the new default result", state.acknowledge(host, id))
        assertTrue(state.acknowledge(host, next))
    }

    @Test fun defaultPendingResultCannotBeOverwrittenBySwitchTarget() {
        val state = DiagnosticOutcomeCoordinator()
        val host = state.newHost()
        val id = requireNotNull(state.tryStart(DiagnosticLogAction.RETRY_CLEAR))
        assertTrue(state.complete(id, DiagnosticOutcomeCoordinator.Status.CLEAR_FAILED))
        assertNull(state.tryStart(DiagnosticLogAction.STOP, DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
        val outcome = requireNotNull(state.claim(host))
        assertEquals(DiagnosticOutcomeCoordinator.Target.DEFAULT, outcome.target)
        assertEquals(DiagnosticOutcomeCoordinator.Status.CLEAR_FAILED, outcome.status)
        assertTrue(state.acknowledge(host, id))
        assertNotNull(state.tryStart(DiagnosticLogAction.STOP, DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH))
    }

}
