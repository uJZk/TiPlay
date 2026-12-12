package com.shilapi.xcertplay.update

import android.content.pm.ApplicationInfo

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class UpdateChannelSnapshotTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var originalFlags = 0

    @Before fun setup() {
        originalFlags = context.applicationInfo.flags
        context.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(context)
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try { UpdateAvailability.clearAllForTest(context) }
        finally { context.applicationInfo.flags = originalFlags }
    }

    @Test fun sameChannelKeepsSnapshotButRoundTripInvalidatesIt() {
        val stable = UpdateAvailability.channelSnapshot(context)
        assertEquals(UpdateChannel.STABLE, stable.channel)
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        assertEquals(stable, UpdateAvailability.channelSnapshot(context))
        val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(context, ticket, 1_000L, null, failed = false))
        assertEquals("background cache changes must not invalidate a channel snapshot", stable,
            UpdateAvailability.channelSnapshot(context))
        UpdateAvailability.setChannel(context, UpdateChannel.BETA)
        val beta = UpdateAvailability.channelSnapshot(context)
        assertEquals(UpdateChannel.BETA, beta.channel)
        assertNotEquals(stable, beta)
        UpdateAvailability.setChannel(context, UpdateChannel.STABLE)
        val stableAgain = UpdateAvailability.channelSnapshot(context)
        assertEquals(UpdateChannel.STABLE, stableAgain.channel)
        assertNotEquals(stable, stableAgain)
        assertNotEquals(beta, stableAgain)
    }
}
