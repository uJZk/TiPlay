package com.shilapi.xcertplay.network

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.isInternalAirPlayPeer
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hosts the AirPlay TCP listener for both NCM/VPN and local-only Wi-Fi transports.
 *
 * The wired path also owns the Android VPN tunnel and NCM IPv6 bridge. VPN consent is requested
 * with [prepare] before binding.
 */
class CarPlayVpnService : VpnService() {
    inner class LocalBinder : Binder() {
        val service: CarPlayVpnService get() = this@CarPlayVpnService
    }

    sealed class AttachResult {
        data object Started : AttachResult()
        data object AlreadyStarted : AttachResult()
        data class Failed(val message: String) : AttachResult()
    }

    private data class AirPlayAttachment(
        val address: InetAddress,
        val config: AirPlayConfig,
        val identity: AirPlayIdentity,
        val pairings: PairingStore,
        val mfi: MfiAuthenticator?,
        val listener: AirPlaySessionListener,
        val media: AirPlayMediaHandler,
        val additionalAddresses: List<InetAddress> = emptyList(),
        val listenerIdentity: AirPlayListenerIdentity? = null,
    )

    private val binder = LocalBinder()
    private val active = AtomicBoolean(false)
    // Only creation/binding is serialized here, including PortSelector's local failed-bind
    // rollback. Never retire published batches, close sessions or call listeners under it.
    private val startupLock = Any()
    private val sessionsLock = Any()
    private val sessions = mutableSetOf<AirPlaySession>()
    @Volatile private var attachment: AirPlayAttachment? = null
    private var serverSocket: ServerSocket? = null
    private var additionalServers: List<ServerSocket> = emptyList()
    private var bridge: Ipv6NcmBridge? = null
    private var tun: ParcelFileDescriptor? = null
    private var attachGeneration = 0
    private var pendingListenerIdentity: AirPlayListenerIdentity? = null
    // Keep the coordinator visible through retirement until its creator finishes local cleanup.
    // Otherwise a third generation could overtake the second generation waiting for that cleanup.
    private var buildingResources: StartingResources? = null

    private data class RetiredResources(
        val servers: List<ServerSocket> = emptyList(),
        val sessions: List<AirPlaySession> = emptyList(),
        val bridge: Ipv6NcmBridge? = null,
        val tun: ParcelFileDescriptor? = null,
        val building: StartingResources? = null,
    ) {
        fun close() {
            var failure: Exception? = null
            fun closeResource(action: () -> Unit) {
                try { action() } catch (error: Exception) {
                    if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
                }
            }
            building?.let { closeResource { it.awaitCompletion() } }
            servers.forEach { server -> closeResource { server.close() } }
            sessions.forEach { session ->
                try { session.close() } catch (error: Exception) {
                    Log.w(TAG, "AirPlay session replacement failed", error)
                }
            }
            bridge?.let { closeResource { it.close() } }
            tun?.let { closeResource { it.close() } }
            failure?.let { throw it }
        }
    }

    private class StartingResources {
        var servers: List<ServerSocket> = emptyList()
        var bridge: Ipv6NcmBridge? = null
        var tun: ParcelFileDescriptor? = null
        var attachment: AirPlayAttachment? = null
        var transferred = false
        val diagnostics = mutableListOf<String>()
        private val finished = CountDownLatch(1)
        fun resources() = RetiredResources(servers = servers, bridge = bridge, tun = tun)
        fun complete() { finished.countDown() }
        fun awaitCompletion() {
            try { finished.await() } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw error
            }
        }
    }

    private data class AcceptedSession(
        val session: AirPlaySession,
        val attachment: AirPlayAttachment,
        val internalPeer: Boolean,
    )

    /** The exception chain behind the latest [AttachResult.Failed], for the diagnostic log. */
    @Volatile var lastAttachFailure: String? = null
        private set

    override fun onBind(intent: Intent?): IBinder = binder

    fun attach(
        ncm: NcmUsbBridge,
        linkLocal: String,
        hostMac: ByteArray,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
    ): AttachResult = replaceAttachment(null) { generation, resources ->
        val address = InetAddress.getByName(linkLocal)
        if (address !is Inet6Address || !address.isLinkLocalAddress) {
            throw IllegalArgumentException("linkLocal must be a link-local IPv6 literal")
        }
        require(hostMac.size == 6) { "hostMac must be 6 bytes" }

        val tunFd = Builder()
            .addAddress(linkLocal, LINK_PREFIX)
            .addRoute(LINK_LOCAL_ROUTE, LINK_PREFIX)
            .setSession(SESSION_NAME)
            .setMtu(TUN_MTU)
            .setBlocking(true)
            // An empty app list routes every UID through this VPN. Scope it before establish;
            // rejection must reach the existing attachment cleanup, never an unscoped retry.
            .addAllowedApplication(packageName)
            .establish()
            ?: throw IOException("VpnService.establish returned null")
        resources.tun = tunFd

        val ipv6Bridge = Ipv6NcmBridge(ncm, tunFd, hostMac) { error ->
            onTransportError(generation, listener, error)
        }
        resources.bridge = ipv6Bridge
        ipv6Bridge.start()
        AirPlayAttachment(scopedToTunnel(address) { resources.diagnostics += it },
            config, identity, pairings, mfi, listener, media)
    }

    /**
     * Starts the AirPlay listener on the local-only Wi-Fi AP address without establishing a VPN or
     * NCM bridge.
     */
    fun attachWireless(
        bindAddress: InetAddress,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
        additionalBindAddresses: List<InetAddress> = emptyList(),
        listenerIdentity: AirPlayListenerIdentity? = null,
    ): AttachResult = replaceAttachment(listenerIdentity) { _, _ ->
        AirPlayAttachment(bindAddress, config, identity, pairings, mfi, listener, media,
            additionalBindAddresses, listenerIdentity)
    }

    /** Releases the active AirPlay listener and whichever VPN/NCM transport resources are active. */
    fun detach() {
        val retired = synchronized(this) { retireLocked() }
        retired.close()
    }

    fun detachWireless(owner: AirPlayListenerIdentity) {
        val retired = synchronized(this) {
            if (attachment?.listenerIdentity === owner || pendingListenerIdentity === owner) retireLocked() else null
        }
        retired?.close()
    }

    /** Updates the next display handshake while retaining the listener and its transport. */
    @Synchronized
    fun prepareWirelessDisplayReconnect(
        owner: AirPlayListenerIdentity,
        display: AirPlayDisplayConfig,
        expectedSession: AirPlaySession,
        afterScreenLoan: Boolean = false,
    ): (() -> Unit)? {
        val current = attachment ?: return null
        if (!active.get() || current.listenerIdentity !== owner || expectedSession.isClosed) return null
        val peer = expectedSession.remoteAddress ?: return null
        val local = expectedSession.localAddress ?: return null
        if (isInternalAirPlayPeer(peer, local)) return null
        if (!synchronized(sessionsLock) { expectedSession in sessions }) return null
        // Claim retirement before handing cleanup to the bootstrap thread. A new main-screen
        // SETUP that already began wins over this old missing-display observation.
        val closeDisplay = if (afterScreenLoan) expectedSession.prepareCloseAfterScreenLoan() ?: return null
            else { { expectedSession.close() } }
        attachment = current.copy(config = current.config.copy(main = display))
        return closeDisplay
    }

    /** A resize burst can update the offer until the replacement external TCP session accepts it. */
    @Synchronized
    fun updatePendingWirelessDisplay(
        owner: AirPlayListenerIdentity,
        display: AirPlayDisplayConfig,
        retiringSession: AirPlaySession,
    ): Boolean {
        val current = attachment ?: return false
        if (!active.get() || current.listenerIdentity !== owner) return false
        val replacementAccepted = synchronized(sessionsLock) {
            sessions.any { session ->
                session !== retiringSession && !session.isClosed &&
                    session.remoteAddress?.let { peer ->
                        session.localAddress?.let { local -> !isInternalAirPlayPeer(peer, local) }
                    } == true
            }
        }
        if (replacementAccepted) return false
        attachment = current.copy(config = current.config.copy(main = display))
        return true
    }

    fun isAttached(): Boolean = active.get() && attachment != null

    /** Port the AirPlay listener actually bound, which may differ from the configured port. */
    fun boundPort(): Int? = attachment?.config?.port

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    /**
     * Linux rejects bind() to a link-local IPv6 address without a scope id (EINVAL). Android 8+
     * IoBridge.bind looks the scope up itself, but Android 7.x binds natively in
     * PlainSocketImpl.socketBind and never derives one, so the unscoped wired listener failed with
     * "Invalid argument". Scope it to the tunnel that owns the address on every version; when no
     * interface owns it, keep the unscoped address and the platform's own behavior.
     */
    private fun scopedToTunnel(address: Inet6Address, diagnostic: (String) -> Unit): InetAddress {
        if (address.scopeId != 0) return address
        var interfaces = emptyList<TunnelCandidate>()
        repeat(TUN_LOOKUP_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(TUN_LOOKUP_DELAY_MILLIS)
            interfaces = tunnelCandidates()
            selectTunnelInterface(address, interfaces)?.let { owner ->
                diagnostic("wired AirPlay listener scope iface=${owner.name} index=${owner.index}")
                return Inet6Address.getByAddress(null, address.address, owner.index)
            }
        }
        val tunnels = interfaces.filter { it.name.startsWith("tun") }.joinToString(",") { it.name }.ifEmpty { "none" }
        diagnostic("wired AirPlay listener scope iface=not_found tun=$tunnels; binding unscoped")
        return address
    }

    private fun tunnelCandidates(): List<TunnelCandidate> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty().map { networkInterface ->
            TunnelCandidate(networkInterface.name, networkInterface.index, Collections.list(networkInterface.inetAddresses))
        }
    }.getOrDefault(emptyList())

    private fun replaceAttachment(
        owner: AirPlayListenerIdentity?,
        prepare: (Int, StartingResources) -> AirPlayAttachment,
    ): AttachResult {
        val (generation, retired) = synchronized(this) {
            val retired = retireLocked()
            active.set(true)
            pendingListenerIdentity = owner
            lastAttachFailure = null
            attachGeneration to retired
        }
        try { retired.close() } catch (error: Exception) { return failAttachment(generation, error) }

        val resources = StartingResources()
        var failure: Exception? = null
        val installed = try {
            synchronized(startupLock) {
                val mayCreate = synchronized(this) {
                    if (!isCurrentStart(generation)) false else {
                        check(buildingResources == null)
                        buildingResources = resources
                        true
                    }
                }
                if (!mayCreate) false else try {
                    val replacement = prepare(generation, resources)
                    resources.attachment = replacement
                    resources.servers = bindAirPlayServers(replacement)
                    synchronized(this) {
                        if (!isCurrentStart(generation)) false else {
                            val server = resources.servers.first()
                            attachment = replacement.copy(config = replacement.config.copy(port = server.localPort))
                            serverSocket = server
                            additionalServers = resources.servers.drop(1)
                            bridge = resources.bridge
                            tun = resources.tun
                            pendingListenerIdentity = null
                            resources.transferred = true
                            buildingResources = null
                            true
                        }
                    }
                } catch (error: Exception) {
                    failure = error
                    false
                }
            }
        } finally {
            // Completion never waits for session/listener callbacks. On failure the creator
            // alone closes its unpublished resources, before signaling any waiting generation.
            try {
                if (!resources.transferred) try { resources.resources().close() } catch (error: Exception) {
                    if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
                }
            } finally {
                synchronized(this) { if (buildingResources === resources) buildingResources = null }
                resources.complete()
            }
        }
        if (!installed) {
            // Finish the build before this error path can retire/wait for the same generation.
            return failure?.let { failAttachment(generation, it) }
                ?: AttachResult.Failed("AirPlay attachment was superseded")
        }

        // Publication transferred this batch to the service. A successor may retire it while
        // callbacks run; only a matching generation may claim it again on startup failure.
        val replacement = requireNotNull(resources.attachment)
        return try {
            resources.servers.forEach { bound ->
                if (isCurrentAttachment(generation)) {
                    Thread({ acceptLoop(generation, bound, replacement.listener) }, "airplay-accept").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
            resources.diagnostics.forEach { message ->
                if (isCurrentAttachment(generation)) runCatching { replacement.listener.onDebugLog(message) }
            }
            resources.servers.forEach { bound ->
                if (isCurrentAttachment(generation)) runCatching { replacement.listener.onDebugLog(
                    "airplay listener ready family=${if (bound.inetAddress is Inet6Address) "IPv6" else "IPv4"} port=${bound.localPort}",
                ) }
            }
            if (isCurrentAttachment(generation)) AttachResult.Started
            else AttachResult.Failed("AirPlay attachment was superseded")
        } catch (error: Exception) {
            failAttachment(generation, error)
        }
    }

    @Synchronized
    private fun isCurrentStart(generation: Int): Boolean =
        active.get() && generation == attachGeneration && attachment == null

    @Synchronized
    private fun isCurrentAttachment(generation: Int): Boolean =
        active.get() && generation == attachGeneration && attachment != null

    private fun failAttachment(generation: Int, error: Exception): AttachResult {
        val retired = synchronized(this) {
            if (generation != attachGeneration) null else {
                lastAttachFailure = attachFailure(error)
                retireLocked()
            }
        }
        try { retired?.close() } catch (cleanup: Exception) { if (cleanup !== error) error.addSuppressed(cleanup) }
        return AttachResult.Failed(error.message ?: error.javaClass.simpleName)
    }

    private fun bindAirPlayServers(replacement: AirPlayAttachment): List<ServerSocket> =
        if (replacement.additionalAddresses.isEmpty()) {
            listOf(AirPlayPortSelector.bind(replacement.address, replacement.config.port) { busy, bound ->
                Log.w(TAG, "AirPlay port $busy is in use; listening on $bound instead")
            })
        } else {
            AirPlayPortSelector.bindAll(listOf(replacement.address) + replacement.additionalAddresses,
                replacement.config.port) { busy, bound ->
                Log.w(TAG, "AirPlay port $busy is in use; listening on $bound instead")
            }
        }

    private fun acceptLoop(
        generation: Int,
        server: ServerSocket,
        listener: AirPlaySessionListener,
    ) {
        try {
            while (active.get()) {
                val socket: Socket = server.accept()
                val acceptedAtNanos = System.nanoTime()
                val family = when (socket.inetAddress) {
                    is Inet4Address -> "IPv4"
                    is Inet6Address -> "IPv6"
                    else -> "unknown"
                }
                Log.i(TAG, "airplay connection accepted family=$family")
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.setSoLinger(true, 0)
                val accepted = synchronized(this) {
                    if (!active.get() || generation != attachGeneration ||
                        (serverSocket !== server && additionalServers.none { it === server })) {
                        null
                    } else attachment?.let { current ->
                        val internalPeer = isInternalAirPlayPeer(socket.inetAddress, socket.localAddress)
                        val session = AirPlaySession(
                            socket = socket,
                            config = current.config,
                            identity = current.identity,
                            pairings = current.pairings,
                            mfi = current.mfi,
                            listener = object : AirPlaySessionListener by current.listener {
                                override fun onSessionActive(session: AirPlaySession) {
                                    if (current.listenerIdentity == null || !internalPeer) current.listener.onSessionActive(session)
                                }

                                override fun onRemoteControlMessage(
                                    session: AirPlaySession,
                                    streamId: Long,
                                    message: Map<String, Any?>,
                                ) {
                                    current.listener.onRemoteControlMessage(session, streamId, message)
                                }

                                override fun onVideoPlaybackUiRequested(session: AirPlaySession) {
                                    current.listener.onVideoPlaybackUiRequested(session)
                                }

                                override fun onSessionEnded(session: AirPlaySession) {
                                    removeSession(session)
                                    if (current.listenerIdentity == null || !internalPeer) current.listener.onSessionEnded(session)
                                }

                                override fun onLegacyConnectionClosed(session: AirPlaySession) {
                                    removeSession(session)
                                }
                            },
                            media = current.media,
                        ).also(::addSession)
                        AcceptedSession(session, current, internalPeer)
                    }
                }
                if (accepted == null) {
                    socket.close()
                    return
                }
                val (session, current, internalPeer) = accepted
                if (isCurrentAttachment(generation) && !session.isClosed) {
                    current.listenerIdentity?.let { owner ->
                        runCatching { current.listener.onTcpAccepted(AirPlayTcpAccepted(
                            owner, internalPeer, acceptedAtNanos,
                        )) }.onFailure { Log.w(TAG, "AirPlay accept observer failed", it) }
                    }
                    if (isCurrentAttachment(generation) && !session.isClosed) runCatching { current.listener.onDebugLog(
                        "airplay TCP accepted family=${if (socket.inetAddress is Inet6Address) "IPv6" else "IPv4"}",
                    ) }
                }
                // An accept observer may synchronously retire or replace this attachment.
                if (isCurrentAttachment(generation) && !session.isClosed) session.start() else session.close()
            }
        } catch (error: IOException) {
            onTransportError(generation, listener, error)
        }
    }

    private fun addSession(session: AirPlaySession) {
        synchronized(sessionsLock) { sessions.add(session) }
    }

    private fun removeSession(session: AirPlaySession?) {
        if (session == null) return
        synchronized(sessionsLock) { sessions.remove(session) }
    }

    private fun onTransportError(
        generation: Int,
        listener: AirPlaySessionListener,
        error: Throwable,
    ) {
        val message = error.message ?: error.javaClass.simpleName
        Thread(
            {
                val (releasedGeneration, retired) = synchronized(this) {
                    if (generation != attachGeneration) return@Thread
                    val retired = retireLocked()
                    attachGeneration to retired
                }
                Log.e(TAG, "CarPlay transport stopped: $message", error)
                try { retired.close() } catch (cleanup: Exception) {
                    Log.w(TAG, "AirPlay transport cleanup failed", cleanup)
                }
                runCatching { listener.onTransportError(message) }
                    .onFailure { Log.w(TAG, "AirPlay transport observer failed", it) }
                synchronized(this) {
                    if (attachGeneration == releasedGeneration && !active.get()) stopSelf()
                }
            },
            "airplay-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /** Claim this exact generation's resources; callbacks and all closes run after releasing locks. */
    private fun retireLocked(): RetiredResources {
        attachGeneration += 1
        active.set(false)
        attachment = null
        pendingListenerIdentity = null
        val servers = listOfNotNull(serverSocket) + additionalServers
        serverSocket = null
        additionalServers = emptyList()
        val retiredSessions = synchronized(sessionsLock) { sessions.toList().also { sessions.clear() } }
        val retired = RetiredResources(servers, retiredSessions, bridge, tun, buildingResources)
        bridge = null
        tun = null
        return retired
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        private const val LINK_PREFIX = 64
        private const val LINK_LOCAL_ROUTE = "fe80::"
        private const val SESSION_NAME = "xcertplay CarPlay"
        private const val TUN_MTU = 1500
        private const val TUN_LOOKUP_ATTEMPTS = 10
        private const val TUN_LOOKUP_DELAY_MILLIS = 50L

        internal data class TunnelCandidate(val name: String, val index: Int, val addresses: List<InetAddress>)

        /**
         * Picks the interface that owns [address]. A tun interface wins when another interface
         * happens to carry the same link-local address.
         */
        internal fun selectTunnelInterface(address: Inet6Address, interfaces: List<TunnelCandidate>): TunnelCandidate? {
            val owners = interfaces.filter { candidate ->
                candidate.index > 0 && candidate.addresses.any { owned ->
                    owned is Inet6Address && owned.address.contentEquals(address.address)
                }
            }
            return owners.firstOrNull { it.name.startsWith("tun") } ?: owners.firstOrNull()
        }

        /** Returns the VPN consent intent, or null when consent is already granted. */
        fun prepare(context: Context): Intent? = VpnService.prepare(context)

        /**
         * Android 7.1 reported only "Invalid argument" when establish failed (#557); name the
         * exception chain and the frame that threw, so the rejected VPN setting can be identified.
         */
        internal fun attachFailure(error: Throwable): String {
            val chain = generateSequence(error) { it.cause }.take(4).joinToString(" <- ") { failure ->
                "${failure.javaClass.simpleName}: ${failure.message ?: "no message"}"
            }
            val origin = error.stackTrace.firstOrNull()
                ?.let { " at ${it.className.substringAfterLast('.')}.${it.methodName}" }.orEmpty()
            return chain + origin
        }
    }
}
