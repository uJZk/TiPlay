package com.shilapi.xcertplay

import com.shilapi.xcertplay.receiver.ReceiverBonjour
import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AirPlayReceiverDiscoveryRecoveryTest {
    private fun createService(): ServiceController<AirPlayReceiverService> {
        val controller = Robolectric.buildService(AirPlayReceiverService::class.java).create()
        val worker = AirPlayReceiverService::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(controller.get()) as ScheduledExecutorService
        // Drain the initial scheduled refresh before installing a discovery mock.
        worker.submit {}.get(5, TimeUnit.SECONDS)
        return controller
    }

    private fun closeService(controller: ServiceController<AirPlayReceiverService>) {
        val worker = AirPlayReceiverService::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(controller.get()) as ScheduledExecutorService
        controller.destroy()
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
    }
    private fun attach(service: AirPlayReceiverService, discovery: ReceiverBonjour) {
        AirPlayReceiverService::class.java.getDeclaredField("discovery").apply { isAccessible = true }
            .set(service, discovery)
    }
    private fun refresh(service: AirPlayReceiverService) {
        AirPlayReceiverService::class.java.getDeclaredMethod("refreshDiscovery")
            .apply { isAccessible = true }.invoke(service)
    }

    @Test fun discoveryFailureRecoversToTheObservedNetworkState() {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        try {
            for ((available, expected) in listOf(true to "listening", false to "no-network")) {
                AirPlayReceiverService.publishOwned(service, "listening")
                `when`(discovery.refresh(any<(Boolean) -> Unit>() ?: {})).thenThrow(IllegalStateException()).thenReturn(available)
                refresh(service)
                assertEquals("discovery-failed", AirPlayReceiverService.state)
                refresh(service)
                assertEquals(expected, AirPlayReceiverService.state)
            }
        } finally { closeService(controller) }
    }

    @Test fun discoveryDoesNotReplaceAnActiveOrFailedMediaState() {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        try {
            for (state in listOf("mirror", "video", "loading", "playing", "paused", "photo", "audio", "audio-failed", "playback-failed", "failed", "permission")) {
                AirPlayReceiverService.publishOwned(service, state)
                `when`(discovery.refresh(any<(Boolean) -> Unit>() ?: {})).thenThrow(IllegalStateException()).thenReturn(true)
                refresh(service)
                assertEquals(state, AirPlayReceiverService.state)
                refresh(service)
                assertEquals(state, AirPlayReceiverService.state)
            }
        } finally { closeService(controller) }
    }

    @Test fun blockedRefreshCannotOverwriteNewMediaOnSameService() {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        AirPlayReceiverService.publishOwned(service, "listening")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        doAnswer {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            false
        }.`when`(discovery).refresh(any<(Boolean) -> Unit>() ?: {})
        val thread = Thread { try { refresh(service) } catch (e: Throwable) { failure.set(e) } }
        thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            AirPlayReceiverService.publishOwned(service, "audio")
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertNull(failure.get())
            assertEquals("audio", AirPlayReceiverService.state)
        } finally {
            release.countDown()
            thread.join(5_000)
            closeService(controller)
        }
    }

    @Test fun repeatedListeningDoesNotStarveBlockedDiscoveryResult() {
        assertBlockedDiscovery(repeatOnly = true)
    }

    @Test fun blockedDiscoveryDoesNotOverrideListeningAfterMediaAba() {
        assertBlockedDiscovery(repeatOnly = false)
    }

    private fun assertBlockedDiscovery(repeatOnly: Boolean) {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        AirPlayReceiverService.publishOwned(service, "listening")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        doAnswer {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            false
        }.`when`(discovery).refresh(any<(Boolean) -> Unit>() ?: {})
        val thread = Thread { try { refresh(service) } catch (error: Throwable) { failure.set(error) } }
        thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val before = AirPlayReceiverService.stateSnapshot()
            if (!repeatOnly) AirPlayReceiverService.publishOwned(service, "audio")
            AirPlayReceiverService.publishOwned(service, "listening")
            val after = AirPlayReceiverService.stateSnapshot()
            assertEquals(before.revision + if (repeatOnly) 1 else 2, after.revision)
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertNull(failure.get())
            assertEquals(if (repeatOnly) "no-network" else "listening", AirPlayReceiverService.state)
        } finally {
            release.countDown()
            thread.join(5_000)
            closeService(controller)
        }
    }

    @Test fun repeatedDiscoveryExceptionsKeepDistinctEventRevisions() {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        try {
            AirPlayReceiverService.publishOwned(service, "listening")
            `when`(discovery.refresh(any<(Boolean) -> Unit>() ?: {})).thenThrow(IllegalStateException())
            refresh(service)
            val first = AirPlayReceiverService.stateSnapshot()
            assertEquals("discovery-failed", first.state)
            refresh(service)
            val second = AirPlayReceiverService.stateSnapshot()
            assertEquals("discovery-failed", second.state)
            assertEquals(first.revision + 1, second.revision)
        } finally {
            closeService(controller)
        }
    }

    @Test fun startupSuccessCannotOverrideAnEarlierMediaCallback() {
        for (media in listOf("mirror", "video")) {
            val owner = Any()
            AirPlayReceiverService.claimState(owner)
            val startup = AirPlayReceiverService.stateSnapshot()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val thread = Thread {
                try {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    AirPlayReceiverService.publishStartup(owner, startup)
                } catch (error: Throwable) { failure.set(error) }
            }
            thread.start()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                AirPlayReceiverService.publishOwned(owner, media)
                val current = AirPlayReceiverService.stateSnapshot()
                release.countDown()
                thread.join(5_000)
                assertFalse(thread.isAlive)
                assertNull(failure.get())
                assertEquals(current, AirPlayReceiverService.stateSnapshot())
            } finally {
                release.countDown()
                thread.join(5_000)
                AirPlayReceiverService.finishState(owner, AirPlayReceiverService.retireState(owner))
            }
        }
    }

    @Test fun startupSuccessPublishesListeningOnlyForTheUnchangedCurrentOwner() {
        val old = Any()
        val replacement = Any()
        AirPlayReceiverService.claimState(old)
        val oldStartup = AirPlayReceiverService.stateSnapshot()
        AirPlayReceiverService.publishStartup(old, oldStartup)
        assertEquals("listening", AirPlayReceiverService.state)
        AirPlayReceiverService.claimState(replacement)
        val replacementStartup = AirPlayReceiverService.stateSnapshot()
        AirPlayReceiverService.publishStartup(old, oldStartup)
        assertEquals(replacementStartup, AirPlayReceiverService.stateSnapshot())
        AirPlayReceiverService.publishStartup(replacement, replacementStartup)
        assertEquals("listening", AirPlayReceiverService.state)
        AirPlayReceiverService.finishState(replacement, AirPlayReceiverService.retireState(replacement))
    }

    @Test fun laterStartCommandCanPublishStartupAfterDisabledStopRequest() {
        // Robolectric calls onStartCommand directly: this exercises the same
        // service and distinct startIds, without claiming Android delivers this
        // interleaving on real devices. The blocked worker avoids network startup.
        val controller = createService()
        val service = controller.get()
        val prefs = service.getSharedPreferences("tiplay_airplay_receiver", 0)
        val worker = AirPlayReceiverService::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(service) as ScheduledExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = worker.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        var destroyed = false
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            prefs.edit().putBoolean("disabled", true).commit()
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertEquals("stopped", AirPlayReceiverService.state)
            prefs.edit().putBoolean("disabled", false).commit()
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 2))
            val retry = AirPlayReceiverService.stateSnapshot()
            assertEquals("stopped", retry.state)
            // Emulate successful completion of the queued startup while keeping
            // this test free of sockets and mDNS side effects.
            AirPlayReceiverService.publishStartup(service, retry)
            assertEquals("listening", AirPlayReceiverService.state)
            controller.destroy()
            destroyed = true
        } finally {
            release.countDown()
            blocker.get(5, TimeUnit.SECONDS)
            if (!destroyed) controller.destroy()
            worker.awaitTermination(5, TimeUnit.SECONDS)
            prefs.edit().remove("disabled").commit()
            TeslaBrowserLink.resetForTest()
        }
    }

    @Test fun retryStartupOnlyReplacesUnchangedEarlierStoppedOrErrorState() {
        val owner = Any()
        for (previous in listOf("stopped", "permission", "failed")) {
            AirPlayReceiverService.claimState(owner)
            AirPlayReceiverService.publishOwned(owner, previous)
            val retry = AirPlayReceiverService.stateSnapshot()
            AirPlayReceiverService.publishStartup(owner, retry)
            assertEquals("listening", AirPlayReceiverService.state)
            AirPlayReceiverService.publishOwned(owner, previous)
            val superseded = AirPlayReceiverService.stateSnapshot()
            AirPlayReceiverService.publishOwned(owner, "playing")
            AirPlayReceiverService.publishStartup(owner, superseded)
            assertEquals("playing", AirPlayReceiverService.state)
            AirPlayReceiverService.finishState(owner, AirPlayReceiverService.retireState(owner))
        }
    }

    @Test fun stoppedIsPublishedOnlyAfterCurrentServiceCleanupCompletes() {
        val controller = createService()
        val service = controller.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(service, discovery)
        val worker = AirPlayReceiverService::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(service) as ScheduledExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            false
        }.`when`(discovery).refresh(any<(Boolean) -> Unit>() ?: {})
        AirPlayReceiverService.publishOwned(service, "listening")
        val beforeDestroy = AirPlayReceiverService.stateSnapshot()
        val refresh = worker.submit { refresh(service) }
        var destroyed = false
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller.destroy()
            destroyed = true
            assertEquals(beforeDestroy, AirPlayReceiverService.stateSnapshot())
            AirPlayReceiverService.publishOwned(service, "playing")
            assertEquals(beforeDestroy, AirPlayReceiverService.stateSnapshot())
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            verify(discovery).close()
            val stopped = AirPlayReceiverService.stateSnapshot()
            assertEquals("stopped", stopped.state)
            assertEquals(beforeDestroy.revision + 1, stopped.revision)
        } finally {
            release.countDown()
            if (!destroyed) controller.destroy()
            worker.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun cleanupPreservesTerminalStatusAndCannotReplaceAChangedSnapshot() {
        val owner = Any()
        for (terminal in listOf("failed", "permission", "discovery-failed")) {
            AirPlayReceiverService.claimState(owner)
            AirPlayReceiverService.publishOwned(owner, terminal)
            val frozen = AirPlayReceiverService.retireState(owner)
            AirPlayReceiverService.finishState(owner, frozen)
            assertEquals(frozen, AirPlayReceiverService.stateSnapshot())
        }
        AirPlayReceiverService.claimState(owner)
        val frozen = AirPlayReceiverService.retireState(owner)
        // The test-only publication models a concurrent snapshot change after retirement.
        AirPlayReceiverService.publish("playing")
        val changed = AirPlayReceiverService.stateSnapshot()
        AirPlayReceiverService.finishState(owner, frozen)
        assertEquals(changed, AirPlayReceiverService.stateSnapshot())
        val replacement = Any()
        AirPlayReceiverService.claimState(replacement)
        AirPlayReceiverService.finishState(replacement, AirPlayReceiverService.retireState(replacement))
    }

    @Test fun oldDestroyBeforeReplacementCannotOverwriteNewOwnerAfterWorkerDrains() {
        assertReplacementHandoff(replacementBeforeDestroy = false)
    }

    @Test fun oldDestroyAfterReplacementCannotOverwriteNewOwnerAfterWorkerDrains() {
        assertReplacementHandoff(replacementBeforeDestroy = true)
    }

    private fun assertReplacementHandoff(replacementBeforeDestroy: Boolean) {
        val oldController = createService()
        val oldService = oldController.get()
        val discovery = mock(ReceiverBonjour::class.java)
        attach(oldService, discovery)
        val worker = AirPlayReceiverService::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(oldService) as ScheduledExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            false
        }.`when`(discovery).refresh(any<(Boolean) -> Unit>() ?: {})
        AirPlayReceiverService.publishOwned(oldService, "listening")
        val oldSnapshot = AirPlayReceiverService.stateSnapshot()
        // Use the service's actual single-thread worker: destroy queues cleanup behind this refresh.
        val refresh = worker.submit { refresh(oldService) }
        var oldDestroyed = false
        var newController: org.robolectric.android.controller.ServiceController<AirPlayReceiverService>? = null
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (replacementBeforeDestroy) {
                newController = createService()
                AirPlayReceiverService.publishOwned(newController.get(), "playing")
            }
            oldController.destroy()
            oldDestroyed = true
            if (!replacementBeforeDestroy) {
                // Teardown is queued behind the blocked worker, so stopped is not yet published.
                assertEquals(oldSnapshot, AirPlayReceiverService.stateSnapshot())
                AirPlayReceiverService.publishOwned(oldService, "failed")
                assertEquals(oldSnapshot, AirPlayReceiverService.stateSnapshot())
                newController = createService()
                AirPlayReceiverService.publishOwned(newController.get(), "playing")
            }
            val current = AirPlayReceiverService.stateSnapshot()
            assertEquals("playing", current.state)
            // A stale callback and a redundant old finish must both leave the new owner untouched.
            AirPlayReceiverService.publishOwned(oldService, "failed")
            AirPlayReceiverService.finishState(oldService, oldSnapshot)
            assertEquals(current, AirPlayReceiverService.stateSnapshot())
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            verify(discovery).close() // queued old cleanup actually completed after the handoff
            assertEquals(current, AirPlayReceiverService.stateSnapshot())
            AirPlayReceiverService.publishOwned(newController!!.get(), "paused")
            assertEquals("paused", AirPlayReceiverService.state)
        } finally {
            release.countDown()
            if (!oldDestroyed) oldController.destroy()
            worker.awaitTermination(5, TimeUnit.SECONDS)
            newController?.let(::closeService)
        }
    }
}
