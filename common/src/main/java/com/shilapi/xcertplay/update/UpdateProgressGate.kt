package com.shilapi.xcertplay.update

import java.util.concurrent.atomic.AtomicInteger

/** At most one UI post per increasing integer percentage, even with concurrent callbacks. */
internal class UpdateProgressGate {
    private val last = AtomicInteger(-1)
    fun shouldPost(percent: Int): Boolean {
        while (true) {
            val previous = last.get()
            if (percent <= previous) return false
            if (last.compareAndSet(previous, percent)) return true
        }
    }
}
