package com.shilapi.xcertplay

import android.content.Context
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Per-test reader used by the real background probe; all results are synthetic. */
internal class A2uiTestHotspotReader {
    @Volatile var gate: CountDownLatch? = null
    @Volatile var entered = CountDownLatch(1)
    @Volatile var result: LocalHotspotSettings.Credentials? = null
    @Volatile var calledOnMain = false
    val reads = AtomicInteger()
    val completed = AtomicBoolean(false)
    val finished: AtomicBoolean get() = completed

    fun readExplicit(context: Context): LocalHotspotSettings.Credentials? {
        calledOnMain = Looper.myLooper() === Looper.getMainLooper()
        reads.incrementAndGet()
        entered.countDown()
        gate?.await(10, TimeUnit.SECONDS)
        completed.set(true)
        return result
    }

    fun reset() {
        gate = null
        entered = CountDownLatch(1)
        result = null
        calledOnMain = false
        reads.set(0)
        completed.set(false)
    }
}
