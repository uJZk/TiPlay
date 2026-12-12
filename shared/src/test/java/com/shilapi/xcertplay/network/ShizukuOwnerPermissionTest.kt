package com.shilapi.xcertplay.network

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.net.Inet4Address
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import rikka.shizuku.Shizuku

/** Exercises the actual ShizukuSystem API against a controllable Shizuku listener transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShizukuOwnerPermissionTest.ShizukuTransport::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ShizukuOwnerPermissionTest {
    @Implements(Shizuku::class, isInAndroidSdk = false)
    class ShizukuTransport {
        companion object {
            private data class Holder(val listener: Shizuku.OnRequestPermissionResultListener, val handler: Handler?)
            private val listenerLock = Any()
            private val permissionListeners = ArrayList<Holder>()
            val requests = CopyOnWriteArrayList<Int>()
            @Volatile var synchronousResult: Int? = null
            @Volatile var failAdd = false
            @Volatile var failRequest = false
            @Volatile var requestEntered: CountDownLatch? = null
            @Volatile var requestGate: CountDownLatch? = null
            @JvmStatic @Implementation fun addRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
                addRequestPermissionResultListener(listener, null)
            }
            @JvmStatic @Implementation fun addRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener, handler: Handler?) {
                synchronized(listenerLock) {
                    permissionListeners.add(Holder(listener, handler))
                    if (failAdd) throw IllegalStateException("registration failed")
                }
            }
            @JvmStatic @Implementation fun removeRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener): Boolean =
                synchronized(listenerLock) { permissionListeners.removeAll { it.listener === listener } }
            @JvmStatic @Implementation fun addBinderReceivedListener(listener: Shizuku.OnBinderReceivedListener) = Unit
            @JvmStatic @Implementation fun removeBinderReceivedListener(listener: Shizuku.OnBinderReceivedListener) = true
            @JvmStatic @Implementation fun addBinderDeadListener(listener: Shizuku.OnBinderDeadListener) = Unit
            @JvmStatic @Implementation fun removeBinderDeadListener(listener: Shizuku.OnBinderDeadListener) = true
            @JvmStatic @Implementation fun requestPermission(code: Int) {
                requests.add(code)
                synchronousResult?.let { emit(code, it) }
                requestEntered?.countDown()
                requestGate?.let { check(it.await(3, TimeUnit.SECONDS)) }
                if (failRequest) throw IllegalStateException("launch failed")
            }
            fun emit(code: Int, result: Int) {
                // Mirrors SDK 13.1.5: synchronized ArrayList iteration; null-handler listeners are
                // invoked inline on main and handler-backed listeners are posted.
                synchronized(listenerLock) {
                    for ((listener, handler) in permissionListeners) {
                        when {
                            handler != null -> handler.post { listener.onRequestPermissionResult(code, result) }
                            Looper.myLooper() == Looper.getMainLooper() -> listener.onRequestPermissionResult(code, result)
                            else -> Handler(Looper.getMainLooper()).post { listener.onRequestPermissionResult(code, result) }
                        }
                    }
                }
            }
            fun count() = synchronized(listenerLock) { permissionListeners.size }
            fun newestListener() = synchronized(listenerLock) { permissionListeners.last().listener }
            fun reset() {
                synchronized(listenerLock) { permissionListeners.clear() }
                requests.clear(); synchronousResult = null
                failAdd = false; failRequest = false; requestEntered = null; requestGate = null
            }
        }
    }

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()
    private fun emitAndDrain(code: Int, result: Int) {
        Handler(Looper.getMainLooper()).post { ShizukuTransport.emit(code, result) }
        drain()
    }
    @Before fun setup() { drain(); ShizukuTransport.reset() }
    @After fun cleanup() { drain(); ShizukuTransport.reset() }

    @Test fun oldAndNewRequestsBothWakeTheKeeperImmediatelyAndOnlyTheirOwnersReceiveResults() {
        var keeperEvents = 0
        val keeper = ShizukuSystem.watch { keeperEvents++ }
        val oldOwner = mutableListOf<ShizukuPermissionResult>()
        val newOwner = mutableListOf<ShizukuPermissionResult>()
        val old = ShizukuSystem.requestPermissionForOwner { oldOwner.add(it) } as ShizukuPermissionStart.Started
        val oldCode = ShizukuTransport.requests.last()
        old.observation.close()
        val next = ShizukuSystem.requestPermissionForOwner { newOwner.add(it) } as ShizukuPermissionStart.Started
        val newCode = ShizukuTransport.requests.last()
        assertNotEquals(oldCode, newCode)
        emitAndDrain(oldCode, PackageManager.PERMISSION_DENIED)
        assertTrue("old result must not reach a replacement page", newOwner.isEmpty())
        assertTrue(oldOwner.isEmpty())
        assertEquals("keeper wakes for the accepted old system request", 1, keeperEvents)
        emitAndDrain(newCode, PackageManager.PERMISSION_GRANTED)
        emitAndDrain(newCode, PackageManager.PERMISSION_DENIED)
        assertEquals(listOf(ShizukuPermissionResult.GRANTED), newOwner)
        assertEquals(3, keeperEvents)
        assertTrue(ShizukuSystem.requestPermission())
        assertEquals(0x7470, ShizukuTransport.requests.last())
        emitAndDrain(0x7470, PackageManager.PERMISSION_DENIED)
        assertEquals("legacy fixed-code permission answers still wake the keeper", 4, keeperEvents)
        next.observation.close()
        keeper.close()
        drain()
        assertEquals(0, ShizukuTransport.count())
    }

    @Test fun onlyTheMatchingResultIsReportedAndUnknownIsNotReportedAsDenial() {
        val results = mutableListOf<ShizukuPermissionResult>()
        val started = ShizukuSystem.requestPermissionForOwner { results.add(it) } as ShizukuPermissionStart.Started
        val code = ShizukuTransport.requests.last()
        emitAndDrain(code + 1, PackageManager.PERMISSION_DENIED)
        assertTrue(results.isEmpty())
        emitAndDrain(code, 42)
        emitAndDrain(code, PackageManager.PERMISSION_DENIED)
        assertEquals(listOf(ShizukuPermissionResult.UNKNOWN), results)
        started.observation.close()
    }

    @Test fun concurrentOwnersReceiveDistinctCodesAndIndependentResults() {
        val handles = CopyOnWriteArrayList<ShizukuPermissionStart.Started>()
        val replies = CopyOnWriteArrayList<ShizukuPermissionResult>()
        val threads = (0 until 2).map {
            Thread {
                val request = ShizukuSystem.requestPermissionForOwner { replies.add(it) }
                if (request is ShizukuPermissionStart.Started) handles.add(request)
            }.apply { start() }
        }
        threads.forEach { it.join(3_000) }
        assertTrue(threads.none { it.isAlive })
        assertEquals(2, handles.size)
        assertEquals(2, ShizukuTransport.requests.toSet().size)
        ShizukuTransport.requests.forEach { emitAndDrain(it, PackageManager.PERMISSION_DENIED) }
        assertEquals(2, replies.size)
        assertTrue(replies.all { it == ShizukuPermissionResult.DENIED })
        handles.forEach { it.observation.close() }
    }

    @Test fun closeDuringSdkArrayListDispatchNeitherSkipsKeeperNorDeliversQueuedOwnerCallback() {
        lateinit var owner: ShizukuPermissionStart.Started
        var firstKeeper = 0
        var secondKeeper = 0
        var ownerEvents = 0
        // This watcher has no Handler: SDK 13.1.5 calls it synchronously inside ArrayList iteration.
        val first = ShizukuSystem.watch { firstKeeper++; owner.observation.close() }
        owner = ShizukuSystem.requestPermissionForOwner { ownerEvents++ } as ShizukuPermissionStart.Started
        val second = ShizukuSystem.watch { secondKeeper++ }
        val code = ShizukuTransport.requests.last()
        emitAndDrain(code, PackageManager.PERMISSION_GRANTED)
        assertEquals(1, firstKeeper)
        assertEquals("a later keeper is not skipped by reentrant removal", 1, secondKeeper)
        assertEquals("a queued callback cannot outlive close before claiming", 0, ownerEvents)
        assertEquals("owner listener is removed on the next main-queue turn", 2, ShizukuTransport.count())
        first.close(); second.close(); drain()
        assertEquals(0, ShizukuTransport.count())
    }

    @Test fun reservedCodeImmediatelyWakesTheRealKeeperEvenAfterThePageStopsObserving() {
        val permission = AtomicBoolean(false)
        val installed = AtomicBoolean(false)
        val backend = object : HotspotAddressBackend {
            override val id = "shizuku"
            override fun add(iface: String, address: Inet4Address): HotspotAddressBackend.Result {
                if (!permission.get()) return HotspotAddressBackend.Result.PermissionNeeded
                installed.set(true)
                return HotspotAddressBackend.Result.Done
            }
            override fun remove(iface: String, address: Inet4Address) = false
            override fun watch(onChange: () -> Unit) = ShizukuSystem.watch(onChange)
        }
        HotspotExtraAddressKeeper.dependencies = HotspotExtraAddressKeeper.Dependencies(
            hasAddress = { _, _ -> installed.get() },
            openFinder = { object : HotspotExtraAddressKeeper.HotspotFinder {
                override fun find() = "wlan2"
                override fun close() = Unit
            } },
            log = {},
        )
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(condition())
        }
        try {
            val address = checkNotNull(HotspotExtraAddress.parse("100.109.220.253"))
            HotspotExtraAddressKeeper.start(RuntimeEnvironment.getApplication(), address, backend = backend)
            await { HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded }
            val owner = ShizukuSystem.requestPermissionForOwner { fail("a disposed owner must not get a result") }
                as ShizukuPermissionStart.Started
            val code = ShizukuTransport.requests.last()
            owner.observation.close()
            permission.set(true)
            emitAndDrain(code, PackageManager.PERMISSION_GRANTED)
            // Two seconds is shorter than the keeper's five-second fallback poll.
            await { HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.Added("wlan2") }
        } finally {
            HotspotExtraAddressKeeper.stop(removeAddress = false)
            await { ShizukuTransport.count() == 0 }
            HotspotExtraAddressKeeper.dependencies = HotspotExtraAddressKeeper.Dependencies()
        }
    }

    @Test fun aPostedAnswerArrivingBeforeWorkerLaunchReturnsIsDeferredAndDiscardedOnFailure() {
        fun attempt(fail: Boolean): Pair<ShizukuPermissionStart, List<ShizukuPermissionResult>> {
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            ShizukuTransport.requestEntered = entered
            ShizukuTransport.requestGate = gate
            ShizukuTransport.synchronousResult = PackageManager.PERMISSION_DENIED
            ShizukuTransport.failRequest = fail
            val start = AtomicReference<ShizukuPermissionStart>()
            val events = CopyOnWriteArrayList<ShizukuPermissionResult>()
            val worker = Thread { start.set(ShizukuSystem.requestPermissionForOwner { events.add(it) }) }.apply { start() }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                drain() // The SDK result runnable executes while the launch worker is blocked.
                assertTrue("result is not delivered before launch succeeds", events.isEmpty())
            } finally {
                gate.countDown()
                worker.join(3_000)
                ShizukuTransport.requestEntered = null
                ShizukuTransport.requestGate = null
            }
            assertFalse(worker.isAlive)
            drain()
            return requireNotNull(start.get()) to events.toList()
        }
        val (started, delivered) = attempt(fail = false)
        assertTrue(started is ShizukuPermissionStart.Started)
        assertEquals(listOf(ShizukuPermissionResult.DENIED), delivered)
        (started as ShizukuPermissionStart.Started).observation.close()
        val (failed, discarded) = attempt(fail = true)
        assertEquals(ShizukuPermissionStart.Unavailable, failed)
        assertTrue(discarded.isEmpty())
        ShizukuTransport.failRequest = false
        ShizukuTransport.synchronousResult = null
        ShizukuTransport.failAdd = true
        assertEquals(ShizukuPermissionStart.Unavailable, ShizukuSystem.requestPermissionForOwner { fail("registration failed") })
        drain()
        assertEquals("even an add that throws after registration is cleaned up", 0, ShizukuTransport.count())
    }

    @Test fun closingAnObservationDoesNotBlockAnAlreadyClaimedCallbackOrCancelTheSystemRequest() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val started = ShizukuSystem.requestPermissionForOwner {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        } as ShizukuPermissionStart.Started
        val code = ShizukuTransport.requests.last()
        val postedListener = ShizukuTransport.newestListener()
        // The SDK's posted runnable already captured this listener before close was called.
        val event = Thread { postedListener.onRequestPermissionResult(code, PackageManager.PERMISSION_GRANTED) }.apply { start() }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        val closer = Thread { closeEntered.countDown(); started.observation.close(); closed.set(true) }.apply { start() }
        try {
            assertTrue(closeEntered.await(3, TimeUnit.SECONDS))
            closer.join(1_000)
            assertTrue("close must not wait on an owner's external callback", closed.get())
        } finally {
            release.countDown()
            event.join(3_000)
            closer.join(3_000)
        }
        assertTrue(closed.get())
        assertEquals("the original request remains submitted", 1, ShizukuTransport.requests.size)
        drain()
        assertEquals(0, ShizukuTransport.count())
    }

    @Test fun exhaustedCodesNeverWrapOrReuseAnEarlierCode() {
        val codes = ShizukuOwnerRequestCodes(Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, codes.take())
        assertNull(codes.take())
        assertNull(codes.take())
    }
}
