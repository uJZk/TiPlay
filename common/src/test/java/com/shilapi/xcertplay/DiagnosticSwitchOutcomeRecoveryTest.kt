package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticSwitchOutcomeRecoveryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private class Presenter : DiagnosticSwitchPresenter {
        var ready = true
        val messages = mutableListOf<Int>()
        val persistent = mutableListOf<Boolean>()
        val acknowledgements = mutableListOf<() -> Unit>()
        var retired = 0
        val revealRequests = mutableListOf<Long>()
        override fun revealStop(outcomeId: Long): Boolean { revealRequests.add(outcomeId); return true }
        override fun canPresentStop() = ready
        override fun presentStop(outcomeId: Long, message: Int, persistent: Boolean, acknowledge: () -> Unit): Boolean {
            messages.add(message); this.persistent.add(persistent); acknowledgements.add(acknowledge)
            return true
        }
        override fun retireStop() { retired++ }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue("Timed out waiting for retained diagnostic outcome", condition())
    }

    @Test fun hiddenHostReleasesWithoutAcknowledgingAndNewHostReceivesSameResult() {
        val firstController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val first = firstController.get()
        val firstPresenter = Presenter()
        val firstRegistration = DiagnosticLogActions.registerSwitch(first, firstPresenter)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var secondRegistration: java.io.Closeable? = null
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        try {
            DiagnosticLogActions.hostResumed(first)
            assertTrue(DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ ->
                entered.countDown(); release.await(); null
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            await { firstPresenter.acknowledgements.size == 1 }
            assertEquals(listOf(R.string.settings_capture_cleared), firstPresenter.messages)
            assertEquals(listOf(false), firstPresenter.persistent)
            val oldAcknowledge = firstPresenter.acknowledgements.single()
            firstPresenter.ready = false
            DiagnosticLogActions.switchRetired(firstPresenter)
            DiagnosticLogActions.hostPaused(first)
            firstRegistration.close()
            assertTrue(DiagnosticLogActions.hasPendingSwitchOutcome())
            val second = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            secondController = second
            val next = Presenter()
            secondRegistration = DiagnosticLogActions.registerSwitch(second.get(), next)
            DiagnosticLogActions.hostResumed(second.get())
            await { next.acknowledgements.size == 1 }
            oldAcknowledge()
            assertTrue("An old window cannot acknowledge the new lease", DiagnosticLogActions.hasPendingSwitchOutcome())
            next.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            release.countDown()
            secondRegistration?.close()
            secondController?.let { DiagnosticLogActions.hostPaused(it.get()); it.pause().stop().destroy() }
            firstRegistration.close()
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
        }
    }

    @Test fun completionFallsBackToVisibleSwitchWhenAnotherWindowResumedDuringWork() {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val b = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val presenter = Presenter()
        val registration = DiagnosticLogActions.registerSwitch(a.get(), presenter)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            DiagnosticLogActions.hostResumed(a.get())
            assertTrue(DiagnosticLogActions.performTrackedForTest(a.get(), DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ ->
                entered.countDown(); release.await(); null
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            DiagnosticLogActions.hostResumed(b.get())
            release.countDown()
            await { presenter.acknowledgements.size == 1 }
            assertEquals(listOf(R.string.settings_capture_cleared), presenter.messages)
            presenter.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            release.countDown()
            registration.close()
            DiagnosticLogActions.hostPaused(a.get()); DiagnosticLogActions.hostPaused(b.get())
            a.pause().stop().destroy(); b.pause().stop().destroy()
        }
    }

    @Test fun explicitPendingNavigationTransfersLeaseBetweenResumedWindows() {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val b = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val first = Presenter()
        val second = Presenter()
        val firstRegistration = DiagnosticLogActions.registerSwitch(a.get(), first)
        val secondRegistration = DiagnosticLogActions.registerSwitch(b.get(), second)
        try {
            DiagnosticLogActions.hostResumed(a.get())
            assertTrue(DiagnosticLogActions.performTrackedForTest(a.get(), DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> null })
            await { first.acknowledgements.size == 1 }
            val stale = first.acknowledgements.single()
            DiagnosticLogActions.hostResumed(b.get())
            assertTrue(second.acknowledgements.isEmpty())
            DiagnosticLogActions.switchReady(b.get(), DiagnosticLogActions.pendingSwitchOutcomeId())
            await { second.acknowledgements.size == 1 }
            assertEquals(1, first.retired)
            stale()
            assertTrue(DiagnosticLogActions.hasPendingSwitchOutcome())
            second.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            firstRegistration.close(); secondRegistration.close()
            DiagnosticLogActions.hostPaused(a.get()); DiagnosticLogActions.hostPaused(b.get())
            a.pause().stop().destroy(); b.pause().stop().destroy()
        }
    }

    @Test fun explicitNavigationRevealsTheSameAlreadyPresentedResult() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val presenter = Presenter()
        val registration = DiagnosticLogActions.registerSwitch(controller.get(), presenter)
        try {
            DiagnosticLogActions.hostResumed(controller.get())
            assertTrue(DiagnosticLogActions.performTrackedForTest(controller.get(), DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> null })
            await { presenter.acknowledgements.size == 1 }
            val id = requireNotNull(DiagnosticLogActions.pendingSwitchOutcomeId())
            assertTrue(DiagnosticLogActions.switchReady(controller.get(), id))
            assertEquals(listOf(id), presenter.revealRequests)
            presenter.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            registration.close(); DiagnosticLogActions.hostPaused(controller.get())
            controller.pause().stop().destroy()
        }
    }

    @Test fun staleNavigationCannotTakeAnUnrelatedDefaultOutcome() {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val b = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val first = Presenter()
        val second = Presenter()
        val firstRegistration = DiagnosticLogActions.registerSwitch(a.get(), first)
        val secondRegistration = DiagnosticLogActions.registerSwitch(b.get(), second)
        try {
            DiagnosticLogActions.hostResumed(a.get())
            assertTrue(DiagnosticLogActions.performTrackedForTest(a.get(), DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> null })
            await { first.acknowledgements.size == 1 }
            val staleId = requireNotNull(DiagnosticLogActions.pendingSwitchOutcomeId())
            first.acknowledgements.single().invoke()
            assertTrue(DiagnosticLogActions.performTrackedForTest(a.get(), DiagnosticLogAction.SAVE) { _, _, _ -> throw IOException("test") })
            val dialog = outcomeProbe.dialog()
            outcomeProbe.assertMessage(dialog, a.get().getString(R.string.settings_logs_action_failed))
            DiagnosticLogActions.hostResumed(b.get())
            assertFalse(DiagnosticLogActions.switchReady(b.get(), staleId))
            assertTrue("A stale request must leave the other result with its host", dialog.isShowing)
            outcomeProbe.close(dialog)
            assertFalse(dialog.isShowing)
        } finally {
            firstRegistration.close(); secondRegistration.close()
            DiagnosticLogActions.hostPaused(a.get()); DiagnosticLogActions.hostPaused(b.get())
            a.pause().stop().destroy(); b.pause().stop().destroy()
        }
    }

    @Test fun parentDetachMovesVisibleResultToAnotherResumedSwitch() {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val b = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val first = Presenter()
        val second = Presenter()
        val firstRegistration = DiagnosticLogActions.registerSwitch(a.get(), first)
        val secondRegistration = DiagnosticLogActions.registerSwitch(b.get(), second)
        try {
            DiagnosticLogActions.hostResumed(a.get())
            assertTrue(DiagnosticLogActions.performTrackedForTest(a.get(), DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> null })
            await { first.acknowledgements.size == 1 }
            val old = first.acknowledgements.single()
            DiagnosticLogActions.hostResumed(b.get())
            assertEquals("A visible result must not be stolen", 0, second.acknowledgements.size)
            firstRegistration.close()
            await { second.acknowledgements.size == 1 }
            old()
            assertTrue(DiagnosticLogActions.hasPendingSwitchOutcome())
            second.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            firstRegistration.close(); secondRegistration.close()
            DiagnosticLogActions.hostPaused(a.get()); DiagnosticLogActions.hostPaused(b.get())
            a.pause().stop().destroy(); b.pause().stop().destroy()
        }
    }

    @Test fun failedStopRemainsPendingUntilExplicitAcknowledgement() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = controller.get()
        val presenter = Presenter()
        val registration = DiagnosticLogActions.registerSwitch(host, presenter)
        try {
            DiagnosticLogActions.hostResumed(host)
            assertTrue(DiagnosticLogActions.performTrackedForTest(host, DiagnosticLogAction.STOP,
                target = DiagnosticOutcomeCoordinator.Target.DIAGNOSTIC_SWITCH) { _, _, _ -> throw IOException("test") })
            await { presenter.acknowledgements.size == 1 }
            assertEquals(listOf(R.string.settings_logs_action_failed), presenter.messages)
            assertEquals(listOf(true), presenter.persistent)
            assertTrue(DiagnosticLogActions.hasPendingSwitchOutcome())
            assertFalse(DiagnosticLogActions.tryPerform(host, DiagnosticLogAction.SAVE))
            presenter.acknowledgements.single().invoke()
            assertFalse(DiagnosticLogActions.hasPendingSwitchOutcome())
        } finally {
            registration.close()
            DiagnosticLogActions.hostPaused(host)
            controller.pause().stop().destroy()
        }
    }
}
