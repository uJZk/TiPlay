package com.shilapi.xcertplay.update

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The preference wrapper fails before mutation; it contains no real network or user data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class UpdateAvailabilityCommitFailureTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var originalFlags = 0

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try { UpdateAvailability.clearAllForTest(app) }
        finally { app.applicationInfo.flags = originalFlags }
    }

    private enum class Fault { EDIT, REVISION, APPLY }

    private fun failingContext(fault: Fault): Context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by delegate {
                override fun getLong(key: String?, defaultValue: Long): Long {
                    if (fault == Fault.REVISION && key == "revision") throw IllegalStateException("synthetic revision failure")
                    return delegate.getLong(key, defaultValue)
                }

                override fun edit(): SharedPreferences.Editor {
                    if (fault == Fault.EDIT) throw IllegalStateException("synthetic editor failure")
                    val target = delegate.edit()
                    return object : SharedPreferences.Editor by target {
                        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                            target.putLong(key, value)
                            return this
                        }
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            target.putString(key, value)
                            return this
                        }
                        override fun remove(key: String?): SharedPreferences.Editor {
                            target.remove(key)
                            return this
                        }
                        override fun apply() {
                            if (fault == Fault.APPLY) throw IllegalStateException("synthetic apply failure")
                            target.apply()
                        }
                    }
                }
            }
        }
    }

    @Test fun failedPreferenceCommitDoesNotAdvanceAcceptedCompletionForEitherResult() {
        val syntheticRelease = UpdateRelease("v999999.0.0", "TiPlay.apk", "https://example.test/app.apk", "https://example.test/SHA256SUMS.txt")
        for (fault in Fault.entries) for (failed in listOf(false, true)) {
            val before = UpdateAvailability.latestCompletionFailed(app)
            val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
            try {
                UpdateAvailability.finishCheck(failingContext(fault), ticket, 1_001L,
                    if (failed) null else syntheticRelease, failed)
                fail("synthetic preference fault must propagate")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.startsWith("synthetic "))
            }
            assertEquals("uncommitted $fault must not become an accepted completion", before,
                UpdateAvailability.latestCompletionFailed(app))
        }
    }
}
