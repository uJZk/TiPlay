package com.shilapi.xcertplay.update

import android.content.Context
import android.content.pm.ApplicationInfo
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 29, 35])
class UpdateAvailabilityTest {
    @org.junit.Before fun retainedHeadUnitProfile() {
        originalFlags = context.applicationInfo.flags
        context.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        com.shilapi.xcertplay.useHeadUnitMode()
    }

    private val context: Context = RuntimeEnvironment.getApplication()
    private var originalFlags = 0

    @After fun clear() {
        try { UpdateAvailability.clearAllForTest(context) }
        finally { context.applicationInfo.flags = originalFlags }
    }

    @Test fun persistsAReleaseThatIsNewerThanTheInstalledBuild() {
        val release = release("v0.2.16")
        UpdateAvailability.save(context, release)

        assertEquals(release, UpdateAvailability.available(context, "0.2.15"))
    }

    @Test fun oldReleaseCannotBeUsedAfterChangingChannelOrReplacingCandidate() {
        UpdateAvailability.setChannel(context, UpdateChannel.BETA)
        val old = release("v0.2.16-beta.1")
        UpdateAvailability.save(context, old)
        assertTrue(UpdateAvailability.isCurrent(context, UpdateChannel.BETA, "0.2.15", old))
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.BETA, "0.2.15", old))
        val replacement = release("v0.2.17")
        UpdateAvailability.save(context, replacement)
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.STABLE, "0.2.15", old))
        assertTrue(UpdateAvailability.isCurrent(context, UpdateChannel.STABLE, "0.2.15", replacement))
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.BETA, "0.2.15", replacement))
    }

    @Test fun legacyCacheWithoutProvenanceIsDiscardedAndOldSuccessDoesNotSuppressCheck() {
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        val legacy = release("v0.2.16-beta.1")
        context.getSharedPreferences("diplay_update_availability", Context.MODE_PRIVATE).edit()
            .putString("tag", legacy.tagName).putString("apk_name", legacy.apkName)
            .putString("apk_url", legacy.apkUrl).putString("checksums_url", legacy.checksumsUrl)
            .putLong("last_attempt_millis", 1_000).commit()
        assertTrue(UpdateAvailability.shouldScheduleOpenCheck(context, 1_001))
        assertNull(UpdateAvailability.available(context, "0.2.15"))
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.STABLE, "0.2.15", legacy))
        assertTrue(UpdateAvailability.shouldScheduleOpenCheck(context, 1_001))
        // The worker also admits the check, despite the old same-day timestamp.
        val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 1_001, force = false))
        val fresh = release("v0.2.16")
        assertTrue(UpdateAvailability.finishCheck(context, ticket, 1_001, fresh, failed = false))
        assertEquals(fresh, UpdateAvailability.available(context, "0.2.15"))
        assertNull(UpdateAvailability.beginCheck(context, 1_002, force = false))
    }

    @Test fun successfulManualAndBackgroundChecksPersistTheirChannel() {
        for ((channel, forced) in listOf(UpdateChannel.BETA to true, UpdateChannel.STABLE to false)) {
            UpdateAvailability.setChannel(context, channel)
            val candidate = release("v1.0.0") // Same tag may be marked prerelease by the catalog.
            val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 10_000, force = forced))
            assertTrue(UpdateAvailability.finishCheck(context, ticket, 10_000, candidate, failed = false))
            assertEquals(candidate, UpdateAvailability.available(context, "0.2.15"))
            assertTrue(UpdateAvailability.isCurrent(context, channel, "0.2.15", candidate))
            assertFalse(UpdateAvailability.shouldScheduleOpenCheck(context, 10_001))
        }
    }

    @Test fun cachedReleaseCannotCrossChannelsEvenWhenTagIsTheSame() {
        val sameTag = release("v1.0.0")
        UpdateAvailability.setChannel(context, UpdateChannel.BETA)
        UpdateAvailability.save(context, sameTag)
        assertTrue(UpdateAvailability.isCurrent(context, UpdateChannel.BETA, "0.2.15", sameTag))
        // Model a pre-existing entry tagged as beta while stable is selected.
        context.getSharedPreferences("diplay_update_availability", Context.MODE_PRIVATE).edit()
            .putString("channel", UpdateChannel.STABLE.name).commit()
        assertNull(UpdateAvailability.available(context, "0.2.15"))
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.STABLE, "0.2.15", sameTag))
        UpdateAvailability.save(context, sameTag)
        assertTrue(UpdateAvailability.isCurrent(context, UpdateChannel.STABLE, "0.2.15", sameTag))
        assertFalse(UpdateAvailability.isCurrent(context, UpdateChannel.BETA, "0.2.15", sameTag))
    }

    @Test fun removesAReleaseAfterTheAppCatchesUp() {
        UpdateAvailability.save(context, release("v0.2.16"))

        assertNull(UpdateAvailability.available(context, "0.2.16"))
        assertNull(UpdateAvailability.available(context, "0.2.15"))
    }

    @Test fun backgroundChecksDefaultOnAndPersistTheChoice() {
        assertTrue(UpdateAvailability.backgroundChecksEnabled(context))
        UpdateAvailability.saveBackgroundChecksEnabled(context, false)
        assertFalse(UpdateAvailability.backgroundChecksEnabled(context))
    }

    @Test fun reportShowsStateWithRelativeAges() {
        assertEquals(
            "Update check: lastSuccess=never; cachedRelease=none; lastResult=none (never); lastInstall=none (never)",
            UpdateAvailability.report(context, 10_000_000L),
        )
        UpdateAvailability.save(context, release("v0.2.16"))
        UpdateAvailability.recordAttempt(context, 10_000_000L - 5 * 60_000)
        UpdateAvailability.recordResult(context, 10_000_000L - 60_000, "no validated network (attempt 2)")
        UpdateAvailability.recordInstall(context, 10_000_000L - 2 * 60_000, "chooser uri=public installers=2")
        val beforeLegacyFlagChange = UpdateAvailability.report(context, 10_000_000L)
        UpdateAvailability.saveBackgroundChecksEnabled(context, false)
        assertEquals(beforeLegacyFlagChange, UpdateAvailability.report(context, 10_000_000L))
        assertEquals(
            "Update check: lastSuccess=5 min ago; cachedRelease=v0.2.16; " +
                "lastResult=no validated network (attempt 2) (1 min ago); " +
                "lastInstall=chooser uri=public installers=2 (2 min ago)",
            UpdateAvailability.report(context, 10_000_000L),
        )
    }

    @Test fun checksAtMostOncePerDayButRecoversFromAClockReset() {
        val now = 10L * UpdateAvailability.CHECK_INTERVAL_MILLIS
        assertTrue(UpdateAvailability.shouldCheck(context, now))
        UpdateAvailability.recordAttempt(context, now)

        assertFalse(UpdateAvailability.shouldCheck(context, now + UpdateAvailability.CHECK_INTERVAL_MILLIS - 1))
        assertTrue(UpdateAvailability.shouldCheck(context, now + UpdateAvailability.CHECK_INTERVAL_MILLIS))
        assertTrue(UpdateAvailability.shouldCheck(context, now - 1))
    }

    @Test fun openedChecksUseLocalCalendarDaysAndFailureCanRetry() {
        val oldZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+08:00"))
            val day = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 30, 23, 59, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            val first = requireNotNull(UpdateAvailability.beginCheck(context, day, force = false))
            assertTrue(UpdateAvailability.finishCheck(context, first, day, null, failed = true))
            val retry = requireNotNull(UpdateAvailability.beginCheck(context, day, force = false))
            assertTrue(UpdateAvailability.finishCheck(context, retry, day, null, failed = false))
            assertNull(UpdateAvailability.beginCheck(context, day + 1, force = false))
            assertTrue(UpdateAvailability.beginCheck(context, day + 60_000, force = false) != null)
            assertTrue(UpdateAvailability.beginCheck(context, day + 1, force = true) != null)
        } finally { TimeZone.setDefault(oldZone) }
    }

    @Test fun openScheduleUsesSuccessfulLocalDayAndRetriesAfterFailure() {
        val oldZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+08:00"))
            val day = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 30, 23, 59, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            assertTrue(UpdateAvailability.shouldScheduleOpenCheck(context, day))
            val failed = requireNotNull(UpdateAvailability.beginCheck(context, day, false))
            assertTrue(UpdateAvailability.finishCheck(context, failed, day, null, failed = true))
            assertTrue(UpdateAvailability.shouldScheduleOpenCheck(context, day + 1))
            val succeeded = requireNotNull(UpdateAvailability.beginCheck(context, day, false))
            assertTrue(UpdateAvailability.finishCheck(context, succeeded, day, null, failed = false))
            assertFalse(UpdateAvailability.shouldScheduleOpenCheck(context, day + 1))
            assertTrue(UpdateAvailability.shouldScheduleOpenCheck(context, day + 60_000))
            assertTrue(UpdateAvailability.beginCheck(context, day + 1, force = true) != null)
        } finally { TimeZone.setDefault(oldZone) }
    }

    @Test fun manualOverlapGateDifferentiatesFailureSuccessAndChannelChanges() {
        val day = 1_000L
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(context, day))
        val failed = requireNotNull(UpdateAvailability.beginCheck(context, day, true))
        assertEquals(UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT, UpdateAvailability.openCheckGate(context, day))
        assertTrue(UpdateAvailability.finishCheck(context, failed, day, null, failed = true))
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(context, day))
        val succeeded = requireNotNull(UpdateAvailability.beginCheck(context, day, true))
        assertTrue(UpdateAvailability.finishCheck(context, succeeded, day, null, failed = false))
        assertEquals(UpdateAvailability.OpenCheckGate.COMPLETE, UpdateAvailability.openCheckGate(context, day))
        val afterSuccess = requireNotNull(UpdateAvailability.beginCheck(context, day, true))
        // A manual recheck does not make a successful day due again.
        assertEquals(UpdateAvailability.OpenCheckGate.COMPLETE, UpdateAvailability.openCheckGate(context, day))
        assertTrue(UpdateAvailability.finishCheck(context, afterSuccess, day, null, failed = true))
        assertEquals(UpdateAvailability.OpenCheckGate.COMPLETE, UpdateAvailability.openCheckGate(context, day))
        val current = UpdateAvailability.channel(context)
        UpdateAvailability.setChannel(context, if (current == UpdateChannel.STABLE) UpdateChannel.BETA else UpdateChannel.STABLE)
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(context, day))
    }

    @Test fun retryAfterInFlightManualFailurePerformsOneBackgroundCheck() {
        val day = 1_000L
        var networkProbes = 0
        var checks = 0
        val manual = requireNotNull(UpdateAvailability.beginCheck(context, day, true))
        fun attempt(number: Int) = BackgroundUpdatePolicy.run(
            number, { UpdateAvailability.openCheckGate(context, day) }, { false },
            { networkProbes++; "network" }, {
                checks++
                val ticket = requireNotNull(UpdateAvailability.beginCheck(context, day, false))
                assertTrue(UpdateAvailability.finishCheck(context, ticket, day, null, failed = false))
                UpdateCheckResult.UpToDate
            },
        )
        assertTrue(attempt(0))
        assertEquals(0, networkProbes)
        assertTrue(UpdateAvailability.finishCheck(context, manual, day, null, failed = true))
        assertFalse(attempt(1))
        assertEquals(1, networkProbes)
        assertEquals(1, checks)
        assertFalse(attempt(2))
        assertEquals(1, checks)
    }

    @Test fun changingChannelAndNewerRequestsPreventOldResultsFromOverwritingState() {
        UpdateAvailability.setChannel(context, UpdateChannel.BETA)
        val old = requireNotNull(UpdateAvailability.beginCheck(context, 1000, force = true))
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        assertFalse(UpdateAvailability.finishCheck(context, old, 2000, release("1.1.0-beta.1"), failed = false))
        assertNull(UpdateAvailability.available(context, "0.1.0"))
        val first = requireNotNull(UpdateAvailability.beginCheck(context, 2000, force = true))
        val latest = requireNotNull(UpdateAvailability.beginCheck(context, 2000, force = true))
        assertFalse(UpdateAvailability.finishCheck(context, first, 2000, release("1.0.0"), failed = false))
        assertTrue(UpdateAvailability.finishCheck(context, latest, 2000, release("2.0.0"), failed = false))
        assertEquals("2.0.0", UpdateAvailability.available(context, "1.0.0")?.tagName)
        val failed = requireNotNull(UpdateAvailability.beginCheck(context, 3000, force = true))
        assertTrue(UpdateAvailability.finishCheck(context, failed, 3000, null, failed = true))
        assertEquals("2.0.0", UpdateAvailability.available(context, "1.0.0")?.tagName)
    }

    @Test(timeout = 5_000) fun backgroundCheckCannotSupersedeAnInFlightManualCheck() {
        val started = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val accepted = AtomicReference<Boolean>()
        val manual = Thread {
            val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 1000, force = true))
            started.countDown()
            complete.await(2, TimeUnit.SECONDS)
            accepted.set(UpdateAvailability.finishCheck(context, ticket, 1000, release("2.0.0"), failed = false))
        }
        try {
            manual.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertNull(UpdateAvailability.beginCheck(context, 1000, force = false))
        } finally {
            complete.countDown()
            manual.join(2_000)
        }
        assertEquals(true, accepted.get())
        assertEquals("2.0.0", UpdateAvailability.available(context, "1.0.0")?.tagName)
    }

    @Test fun failedManualCheckAllowsTheNextAutomaticCheckAndSwitchInvalidatesIt() {
        UpdateAvailability.setChannel(context, UpdateChannel.BETA)
        val first = requireNotNull(UpdateAvailability.beginCheck(context, 1000, force = true))
        assertTrue(UpdateAvailability.finishCheck(context, first, 1000, null, failed = true))
        val background = requireNotNull(UpdateAvailability.beginCheck(context, 1000, force = false))
        val next = requireNotNull(UpdateAvailability.beginCheck(context, 1000, force = true))
        assertFalse(UpdateAvailability.finishCheck(context, background, 1000, release("1.0.0"), failed = false))
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        assertFalse(UpdateAvailability.finishCheck(context, next, 1000, release("2.0.0"), failed = false))
        assertTrue(UpdateAvailability.beginCheck(context, 1000, force = false) != null)
    }

    private fun release(tag: String) = UpdateRelease(
        tagName = tag,
        apkName = "DiPlay-$tag.apk",
        apkUrl = "https://example.com/DiPlay-$tag.apk",
        checksumsUrl = "https://example.com/SHA256SUMS.txt",
    )
}
