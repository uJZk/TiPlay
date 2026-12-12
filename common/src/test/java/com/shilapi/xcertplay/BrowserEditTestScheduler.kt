package com.shilapi.xcertplay

internal class BrowserEditTestScheduler : BrowserEditScheduler {
    private class Pending(val action: Runnable, val due: Long)
    private val pending = mutableListOf<Pending>()
    private var now = 0L
    var lastDelay = -1L
        private set
    val pendingCount get() = pending.size

    override fun postDelayed(action: Runnable, delayMillis: Long) {
        require(delayMillis >= 0)
        lastDelay = delayMillis
        pending.add(Pending(action, now + delayMillis))
    }
    override fun remove(action: Runnable) { pending.removeAll { it.action === action } }
    fun advance(millis: Long) {
        require(millis >= 0)
        val target = now + millis
        while (true) {
            val next = pending.filter { it.due <= target }.minByOrNull { it.due } ?: break
            pending.remove(next)
            now = next.due
            next.action.run()
        }
        now = target
    }
}
