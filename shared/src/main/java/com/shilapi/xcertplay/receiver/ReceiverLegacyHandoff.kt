package com.shilapi.xcertplay.receiver

import com.shilapi.xcertplay.airplay.RtspMessage
import java.io.Closeable
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** Admits legacy AirPlay connections to the current ordinary receiver. */
internal object ReceiverLegacyHandoff {
    private class Registration(val provider: () -> ReceiverConfig?,
        val serveLegacyConnection: ((Socket, InputStream, List<RtspMessage.Request>) -> Boolean)?)
    private class Lease(val registration: Registration) : Closeable {
        override fun close() { current.compareAndSet(registration, null) }
    }
    private val current = AtomicReference<Registration?>()

    /** A retired receiver can release only its own registration, never its replacement's. */
    fun register(provider: () -> ReceiverConfig?): Closeable {
        return attach(provider, null)
    }

    fun register(provider: () -> ReceiverConfig?,
        serveLegacyConnection: (Socket, InputStream, List<RtspMessage.Request>) -> Boolean): Closeable =
        attach(provider, serveLegacyConnection)

    private fun attach(provider: () -> ReceiverConfig?,
        serveLegacyConnection: ((Socket, InputStream, List<RtspMessage.Request>) -> Boolean)?): Closeable {
        val registration = Registration(provider, serveLegacyConnection)
        current.set(registration)
        return Lease(registration)
    }

    fun isCurrent(lease: Closeable?): Boolean = lease is Lease && current.get() === lease.registration

    fun isLegacyStart(request: RtspMessage.Request): Boolean = request.method == "POST" &&
        request.protocol == "RTSP/1.0" && request.path == "/fp-setup"

    /** Runs the receiver on the accepted socket; no loopback proxy or peer replacement. */
    fun serveLegacyConnection(socket: Socket, input: InputStream,
        initialRequests: List<RtspMessage.Request>): Boolean {
        if (initialRequests.firstOrNull()?.let(::isLegacyStart) != true) return false
        val registration = current.get() ?: return false
        val serve = registration.serveLegacyConnection ?: return false
        if (runCatching { registration.provider() }.getOrNull() == null || current.get() !== registration) return false
        return serve(socket, input, initialRequests)
    }

}
