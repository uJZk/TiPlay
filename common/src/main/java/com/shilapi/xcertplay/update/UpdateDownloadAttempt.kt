package com.shilapi.xcertplay.update

import java.util.concurrent.atomic.AtomicReference

/** Process-local ownership. Changing owners never waits for network or storage. */
internal object UpdateDownloadAttempt {
    internal class Token private constructor() {
        companion object { fun create() = Token() }
    }
    private val current = AtomicReference<Token?>()
    fun begin(): Token = Token.create().also(current::set)
    fun isCurrent(token: Token): Boolean = current.get() === token
    fun invalidate(token: Token) { current.compareAndSet(token, null) }
    fun invalidateAll() { current.set(null) }
}
