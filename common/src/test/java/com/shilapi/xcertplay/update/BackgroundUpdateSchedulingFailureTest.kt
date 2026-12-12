package com.shilapi.xcertplay.update

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class BackgroundUpdateSchedulingFailureTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun successfulSchedulingUsesTheSuppliedContextOnce() {
        var calls = 0
        BackgroundUpdateScheduler.scheduleSafely(app) { context ->
            calls++
            assertSame(app, context)
        }
        assertEquals(1, calls)
    }

    @Test fun ordinarySchedulingFailureDoesNotBlockAndDoesNotLogExceptionDetails() {
        ShadowLog.clear()
        val syntheticPrivateDetail = "synthetic-private-update-detail"
        BackgroundUpdateScheduler.scheduleSafely(app) { throw IllegalStateException(syntheticPrivateDetail) }

        val logs = ShadowLog.getLogsForTag("DiPlay-Update")
        assertEquals(1, logs.size)
        assertEquals("background update scheduling unavailable type=IllegalStateException", logs.single().msg)
        assertNull(logs.single().throwable)
        assertFalse(logs.any { it.msg.orEmpty().contains(syntheticPrivateDetail) })
    }

    @Test fun cancellationAndFatalErrorsAreNotSwallowed() {
        val cancelled = CancellationException("synthetic cancellation")
        val fatal = AssertionError("synthetic fatal error")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            BackgroundUpdateScheduler.scheduleSafely(app) { throw cancelled }
        })
        assertSame(fatal, assertThrows(AssertionError::class.java) {
            BackgroundUpdateScheduler.scheduleSafely(app) { throw fatal }
        })
    }

    @Test fun interruptionRestoresTheFlagAndPropagates() {
        val context = app
        val interrupted = InterruptedException("synthetic interrupt")
        val observed = AtomicReference<Throwable?>()
        val flagRestored = AtomicBoolean()
        val caller = Thread {
            try {
                BackgroundUpdateScheduler.scheduleSafely(context) { throw interrupted }
            } catch (failure: Throwable) {
                observed.set(failure)
                flagRestored.set(Thread.currentThread().isInterrupted)
            }
        }.apply { isDaemon = true }
        caller.start()
        caller.join(2_000)
        assertFalse("The interrupted scheduling caller must finish", caller.isAlive)
        assertSame(interrupted, observed.get())
        assertTrue(flagRestored.get())
    }
}
