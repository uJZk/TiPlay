package com.shilapi.xcertplay.update

import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UpdateDevelopmentBuildTest {
    private val context = RuntimeEnvironment.getApplication()
    private var originalFlags = 0
    private val release = UpdateRelease("v0.2.20-beta.45", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")

    @Before fun setup() {
        originalFlags = context.applicationInfo.flags
        UpdateAvailability.clearAllForTest(context)
    }

    @After fun cleanup() {
        context.applicationInfo.flags = originalFlags
        UpdateAvailability.clearAllForTest(context)
    }

    @Test fun debugBuildDoesNotOfferOrCheckForReleaseUpdates() {
        // The debug suffix makes a later numeric beta compare as older under SemVer.
        assertFalse(UpdateVersion.isNewer("v0.2.20-beta.46", "0.2.20-beta.45-hud-test"))
        context.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.save(context, release)
        context.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE

        assertFalse(UpdateAvailability.updatesSupported(context))
        assertNull(UpdateAvailability.available(context, "0.2.20-beta.45-hud-test"))
        assertEquals(UpdateAvailability.OpenCheckGate.COMPLETE, UpdateAvailability.openCheckGate(context, 1_000L))
        assertFalse(UpdateAvailability.shouldScheduleOpenCheck(context, 1_000L))
        assertNull(UpdateAvailability.beginCheck(context, 1_000L, force = true))
        assertEquals(UpdateCheckResult.Skipped, UpdateCheck.check(context, force = true) {
            throw AssertionError("debug builds must not open the update network")
        })
    }

    @Test fun releaseBuildContinuesToOfferANewerRelease() {
        context.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.save(context, release)
        assertTrue(UpdateAvailability.updatesSupported(context))
        assertEquals(release, UpdateAvailability.available(context, "0.2.20-beta.44"))
        assertTrue(UpdateAvailability.beginCheck(context, 1_000L, force = true) != null)
    }
}
