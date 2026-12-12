package com.shilapi.xcertplay.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class BackgroundUpdatePolicyTest {
    @Test fun anInactiveStoredSessionIsBusy() {
        assertTrue(BackgroundUpdatePolicy.connectionBusy(hasSession = true, active = false))
    }

    @Test fun aStableActiveSessionAllowsTheSmallMetadataCheck() {
        assertFalse(BackgroundUpdatePolicy.connectionBusy(hasSession = true, active = true))
    }

    @Test fun havingNoSessionDoesNotBlockTheCheck() {
        assertFalse(BackgroundUpdatePolicy.connectionBusy(hasSession = false, active = false))
    }

    @Test fun noNetworkRetriesAreBoundedAndDoNotCheck() {
        var networkQueries = 0
        var checks = 0
        for (attempt in 0..BackgroundUpdatePolicy.MAX_RETRIES) {
            val retry = BackgroundUpdatePolicy.run(
                runAttemptCount = attempt, gate = { UpdateAvailability.OpenCheckGate.DUE }, busy = { false },
                network = { networkQueries++; null as String? }, check = { checks++; UpdateCheckResult.UpToDate },
            )
            assertTrue(retry == (attempt < BackgroundUpdatePolicy.MAX_RETRIES))
        }
        assertTrue(networkQueries == BackgroundUpdatePolicy.MAX_RETRIES + 1)
        assertTrue(checks == 0)
    }

    @Test fun networkProbeFailuresRetainBoundedNoNetworkRetry() {
        var checks = 0
        for (attempt in 0..BackgroundUpdatePolicy.MAX_RETRIES) {
            val retry = BackgroundUpdatePolicy.run<String>(
                runAttemptCount = attempt, gate = { UpdateAvailability.OpenCheckGate.DUE }, busy = { false },
                network = { throw IllegalStateException("synthetic unavailable network") },
                check = { checks++; UpdateCheckResult.UpToDate },
            )
            assertTrue(retry == (attempt < BackgroundUpdatePolicy.MAX_RETRIES))
        }
        assertTrue(checks == 0)
    }

    @Test fun networkProbeCancellationInterruptionAndFatalErrorsPropagate() {
        val wasInterrupted = Thread.currentThread().isInterrupted
        try {
            for (failure in listOf(CancellationException("synthetic cancellation"),
                InterruptedException("synthetic interruption"), AssertionError("synthetic fatal error"))) {
                val thrown = assertThrows(Throwable::class.java) {
                    BackgroundUpdatePolicy.run<String>(
                        runAttemptCount = 0, gate = { UpdateAvailability.OpenCheckGate.DUE }, busy = { false },
                        network = { throw failure }, check = { UpdateCheckResult.UpToDate },
                    )
                }
                assertSame(failure, thrown)
                if (failure is InterruptedException) {
                    assertTrue(Thread.currentThread().isInterrupted)
                    if (!wasInterrupted) Thread.interrupted()
                }
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt() else Thread.interrupted()
        }
    }

    @Test fun busyReceiverDefersNetworkAndEventuallyRunsAfterItBecomesIdle() {
        var networkQueries = 0
        var checks = 0
        val network = { networkQueries++; "validated" }
        val check: (String) -> UpdateCheckResult = { checks++; UpdateCheckResult.UpToDate }
        assertTrue(BackgroundUpdatePolicy.run(0, { UpdateAvailability.OpenCheckGate.DUE }, { true }, network, check))
        assertTrue(networkQueries == 0 && checks == 0)
        assertFalse(BackgroundUpdatePolicy.run(1, { UpdateAvailability.OpenCheckGate.DUE }, { false }, network, check))
        assertTrue(networkQueries == 1 && checks == 1)
        assertFalse(BackgroundUpdatePolicy.run(BackgroundUpdatePolicy.MAX_RETRIES, { UpdateAvailability.OpenCheckGate.DUE }, { true }, network, check))
        assertTrue(networkQueries == 1 && checks == 1)
    }

    @Test fun successfulManualCheckSuppressesQueuedRetryBeforeNetworkOrReceiverProbe() {
        var probes = 0
        val retry = BackgroundUpdatePolicy.run(
            runAttemptCount = 1, gate = { UpdateAvailability.OpenCheckGate.COMPLETE }, busy = { probes++; false },
            network = { probes++; "validated" }, check = { probes++; UpdateCheckResult.UpToDate },
        )
        assertFalse(retry)
        assertTrue(probes == 0)
    }

    @Test fun manualCheckInFlightUsesBoundedRetryWithoutProbing() {
        var probes = 0
        for (attempt in 0..BackgroundUpdatePolicy.MAX_RETRIES) {
            val retry = BackgroundUpdatePolicy.run(
                attempt, { UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT },
                { probes++; false }, { probes++; "network" }, { probes++; UpdateCheckResult.UpToDate },
            )
            assertTrue(retry == (attempt < BackgroundUpdatePolicy.MAX_RETRIES))
        }
        assertTrue(probes == 0)
    }

    @Test fun manualCheckStartingAfterGateCanStillRetryIfItDidNotSucceed() {
        var gateCalls = 0
        val retry = BackgroundUpdatePolicy.run(
            1, { gateCalls++; UpdateAvailability.OpenCheckGate.DUE },
            { false }, { "network" }, { UpdateCheckResult.Skipped },
        )
        assertTrue(retry)
        assertTrue(gateCalls == 2)
        gateCalls = 0
        val finished = BackgroundUpdatePolicy.run(
            1, { if (gateCalls++ == 0) UpdateAvailability.OpenCheckGate.DUE else UpdateAvailability.OpenCheckGate.COMPLETE },
            { false }, { "network" }, { UpdateCheckResult.Superseded },
        )
        assertFalse(finished)
    }
}
