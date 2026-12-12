package com.shilapi.xcertplay.update

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Checks use synthetic failures; no network or private state is involved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class UpdateCheckAbortTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var originalFlags = 0
    private var originalVersion: String? = null

    @Before fun setup() {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        originalVersion = info.versionName
        info.versionName = "0.2.20"
        shadowOf(app.packageManager).installPackage(info)
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try { UpdateAvailability.clearAllForTest(app) }
        finally {
            app.applicationInfo.flags = originalFlags
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            info.versionName = originalVersion
            shadowOf(app.packageManager).installPackage(info)
        }
    }

    private fun emptyCatalog(url: URL) = object : HttpURLConnection(url) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream("[]".toByteArray())
    }

    private fun failOnCommit(error: Throwable): Context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val target = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by target {
                override fun edit(): SharedPreferences.Editor {
                    val editor = target.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                            editor.putLong(key, value)
                            return this
                        }
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun remove(key: String?): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }
                        override fun apply() { throw error }
                    }
                }
            }
        }
    }

    private fun failOnInstalledVersion(error: Throwable): Context = object : ContextWrapper(app) {
        override fun getPackageName(): String = throw error
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val target = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by target {
                override fun getString(key: String?, defaultValue: String?): String? =
                    if (key == "channel") null else target.getString(key, defaultValue)
            }
        }
    }

    @Test fun abortedChannelLookupDoesNotSupersedeExistingTicket() {
        for (failure in listOf(CancellationException("synthetic cancellation"), AssertionError("synthetic fatal error"))) {
            val existing = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
            try {
                UpdateAvailability.beginCheck(failOnInstalledVersion(failure), 1_001L, force = true)
                fail("aborted channel lookup must propagate")
            } catch (caught: Throwable) {
                assertSame(failure, caught)
            }
            assertEquals(UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT, UpdateAvailability.openCheckGate(app, 1_002L))
            assertTrue("existing ticket remains current", UpdateAvailability.finishCheck(app, existing, 1_002L, null, failed = true))
        }
    }

    @Test fun interruptedChannelLookupPreservesFlagAndExistingTicket() {
        val existing = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        val interrupted = InterruptedException("synthetic channel interruption")
        val thrown = AtomicReference<Throwable?>()
        val flag = AtomicBoolean(false)
        val worker = Thread {
            try {
                UpdateAvailability.beginCheck(failOnInstalledVersion(interrupted), 1_001L, force = true)
            } catch (failure: Throwable) {
                thrown.set(failure)
                flag.set(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }.apply { isDaemon = true }
        worker.start()
        worker.join(5_000L)
        if (worker.isAlive) {
            worker.interrupt()
            fail("synthetic worker must finish")
        }
        assertSame(interrupted, thrown.get())
        assertTrue("interruption status must be preserved", flag.get())
        assertEquals(UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT, UpdateAvailability.openCheckGate(app, 1_002L))
        assertTrue("existing ticket remains current", UpdateAvailability.finishCheck(app, existing, 1_002L, null, failed = true))
    }

    @Test fun ordinaryInstalledVersionFailureStillDefaultsToStable() {
        assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(failOnInstalledVersion(IllegalStateException("synthetic lookup failure"))))
    }

    @Test fun cancelledManualCheckReleasesOnlyItsGateWithoutRecordingFailure() {
        val previous = UpdateRelease("v999999.0.0", "TiPlay.apk", "https://example.test/app.apk", "https://example.test/SHA256SUMS.txt")
        UpdateAvailability.save(app, previous)
        val before = UpdateAvailability.latestCompletionFailed(app)
        val cancelled = CancellationException("synthetic cancellation")
        try {
            UpdateCheck.checkDetailed(app, force = true, openConnection = { throw cancelled })
            fail("cancellation must propagate")
        } catch (failure: CancellationException) {
            assertSame(cancelled, failure)
        }
        assertEquals(before, UpdateAvailability.latestCompletionFailed(app))
        assertEquals(previous, UpdateAvailability.available(app, "0.2.20"))
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }

    @Test fun olderCancellationCannotReleaseNewerManualCheck() {
        lateinit var newer: UpdateAvailability.CheckTicket
        val cancelled = CancellationException("synthetic old cancellation")
        try {
            UpdateCheck.checkDetailed(app, force = true, openConnection = {
                newer = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
                throw cancelled
            })
            fail("cancellation must propagate")
        } catch (failure: CancellationException) {
            assertSame(cancelled, failure)
        }
        assertEquals(UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT, UpdateAvailability.openCheckGate(app, 1_001L))
        UpdateAvailability.abortCheck(newer)
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_002L))
    }

    @Test fun interruptionPropagatesWithThreadFlagAndReleasesGate() {
        val interrupted = InterruptedException("synthetic interruption")
        val thrown = AtomicReference<Throwable?>()
        val flag = AtomicBoolean(false)
        val worker = Thread {
            try {
                UpdateCheck.checkDetailed(app, force = true, openConnection = { throw interrupted })
            } catch (failure: Throwable) {
                thrown.set(failure)
                flag.set(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }.apply { isDaemon = true }
        worker.start()
        worker.join(5_000L)
        if (worker.isAlive) {
            worker.interrupt()
            fail("synthetic worker must finish")
        }
        assertSame(interrupted, thrown.get())
        assertTrue("interruption status must be preserved", flag.get())
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }

    @Test fun fatalErrorPropagatesAndReleasesGate() {
        val fatal = AssertionError("synthetic fatal error")
        try {
            UpdateCheck.checkDetailed(app, force = true, openConnection = { throw fatal })
            fail("fatal error must propagate")
        } catch (failure: AssertionError) {
            assertSame(fatal, failure)
        }
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }

    @Test fun failedCompletionCommitReleasesGateWithoutAcceptingResult() {
        val before = UpdateAvailability.latestCompletionFailed(app)
        val failure = IllegalStateException("synthetic commit failure")
        try {
            UpdateCheck.checkDetailed(failOnCommit(failure), force = true, openConnection = ::emptyCatalog)
            fail("commit failure must propagate")
        } catch (caught: IllegalStateException) {
            assertSame(failure, caught)
        }
        assertEquals(before, UpdateAvailability.latestCompletionFailed(app))
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }

    @Test fun interruptedCompletionCommitPreservesThreadFlagAndReleasesGate() {
        val interrupted = InterruptedException("synthetic commit interruption")
        val thrown = AtomicReference<Throwable?>()
        val flag = AtomicBoolean(false)
        val worker = Thread {
            try {
                UpdateCheck.checkDetailed(failOnCommit(interrupted), force = true, openConnection = ::emptyCatalog)
            } catch (failure: Throwable) {
                thrown.set(failure)
                flag.set(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }.apply { isDaemon = true }
        worker.start()
        worker.join(5_000L)
        if (worker.isAlive) {
            worker.interrupt()
            fail("synthetic worker must finish")
        }
        assertSame(interrupted, thrown.get())
        assertTrue("interruption status must be preserved", flag.get())
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }

    @Test fun ordinaryIoFailureRemainsARecordedFailureAndCanRetry() {
        val before = UpdateAvailability.latestCompletionFailed(app)
        val outcome = UpdateCheck.checkDetailed(app, force = true, openConnection = { throw IOException("synthetic I/O") })
        assertEquals(UpdateCheckResult.Failed, outcome.result)
        assertNotNull(outcome.ticket)
        val after = UpdateAvailability.latestCompletionFailed(app)
        assertNotEquals(before.first.serial, after.first.serial)
        assertTrue(after.second)
        assertEquals(UpdateAvailability.OpenCheckGate.DUE, UpdateAvailability.openCheckGate(app, 1_000L))
    }
}
