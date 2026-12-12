package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.diagnostics.RawTraffic
import android.util.Log
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.receiver.ReceiverDiscoveryInfo
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.SequenceInputStream
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

data class AirPlayDeviceInfo(
    val name: String,
    val deviceId: String,
    val wifiMac: String,
    val model: String,
)

/** Session lifecycle and command callbacks for the driver/UI layer. */
interface AirPlaySessionListener {
    fun onTcpAccepted(event: AirPlayTcpAccepted) {}
    fun onSessionActive(session: AirPlaySession) {}
    fun onSessionEnded(session: AirPlaySession) {}
    /** Remove an ordinary receiver connection without reporting CarPlay media or UI loss. */
    fun onLegacyConnectionClosed(session: AirPlaySession) {}
    fun onVideoFrameRendered(session: AirPlaySession) {}
    /** Validated downstream; immutable copy of iPhone's top-left grayscale coverage PNG. */
    fun onCornerMask(session: AirPlaySession, png: ByteArray, displayWidth: Int) {}
    fun onTransportError(message: String) {}
    fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {}
    fun onHostUiRequested(session: AirPlaySession) {}
    fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {}
    fun onScreenBorrowChanged(session: AirPlaySession, state: CarPlayScreenBorrowState) {}
    /** Video in car: a playback message on a remote control session (X-Apple-StreamID). */
    fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) {}
    /** A specific playback control stream retired; settings/overlay teardown does not end playback. */
    fun onVideoPlaybackStreamEnded(session: AirPlaySession, streamId: Long) {}
    /** Video in car: requestUI "videoplayback:", the iPhone asks the car to show its video player. */
    fun onVideoPlaybackUiRequested(session: AirPlaySession) {}
    fun onDebugLog(message: String) {}
}

/** Stream transport seam; media decode/render is supplied by a later layer. */
interface AirPlayMediaHandler {
    fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? = null
    fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? = null
    /** CarPlay's main buffered audio (type 103): the SETUP response, or null to decline it. */
    fun onBufferedAudio(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? = null
    /**
     * SETRATE, SETRATEANCHORTIME, GETANCHOR and FLUSHBUFFERED for the buffered stream: the response
     * plist (the anchor), or null for an empty 200.
     */
    fun onBufferedAudioControl(session: AirPlaySession, method: String, body: Map<String, Any?>): Map<String, Any?>? = null
    fun onFeedback(session: AirPlaySession): Map<String, Any?>? = null
    fun onTeardown(session: AirPlaySession, type: Int) {}
    /** A type-130 stream ID retires independently of the iAP and other video streams. */
    fun onDataStreamTeardown(session: AirPlaySession, streamId: Long) {
        if (streamId == 1L) onTeardown(session, 130)
    }
    fun onSessionClosed(session: AirPlaySession) {}
    fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {}
    fun onSetupResponseSent(session: AirPlaySession) {}
}

/**
 * One CarPlay AirPlay control connection.
 *
 * It owns the RTSP framing, pairing/auth/info routing, the encrypted event channel used for HID
 * input, stream SETUP/TEARDOWN routing, the NTP timing exchange, and the keep-alive socket.
 */
class AirPlaySession(
    private val socket: Socket,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val mfi: MfiAuthenticator?,
    private val listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
) : Closeable {
    internal val pairSetup = PairSetup(identity, pairings)
    internal val pairVerify = PairVerify(identity, pairings)
    internal var cipher: ControlCipher? = null
    internal var encBuf = ByteArray(0)
    internal var deviceBtMac = ""
    internal val activeStreams = linkedSetOf<Int>()
    /** Audio streams the iPhone asked for, as "type/audioType", for the summary at close. */
    private val audioSetups = AirPlayAudioSetupDiagnostics()
    private val audioModes = AirPlayAudioModeDiagnostics()
    @Volatile private var recorded = false
    @Volatile private var legacyConnection = false

    /** Counts the iPhone's cluster stream setups; 0 while no cluster stream is up. */
    @Volatile var clusterStream = 0
        private set
    private var clusterStreamSetups = 0
    @Volatile private var mainScreenToken: Any? = null
    private val mainScreenLock = Any()
    private var mainScreenSetups = 0 // guarded by mainScreenLock

    private val closed = AtomicBoolean(false)
    internal val isClosed: Boolean get() = closed.get()
    private val notified = AtomicBoolean(false)
    private var eventServer: ServerSocket? = null
    @Volatile private var eventSocket: Socket? = null
    @Volatile private var eventCipher: ControlCipher? = null
    private var eventCseq = 0
    private var eventGeneration = 0L
    @Volatile private var eventCipherInstalled = false
    private val initialSetupLock = Any()
    private var initialSetup: InitialSetupTransaction? = null
    private val commandResults = CarPlayCommandResults()
    private var pendingNightMode: Boolean? = null
    private val firstTouchSendLogged = AtomicBoolean(false)
    private val touchSendFailureLogged = AtomicBoolean(false)
    private val ntp = NtpClock(::logDebug)
    private var keepAliveSocket: DatagramSocket? = null
    private var keepAliveThread: Thread? = null
    private val eventWriteLock = Any()
    internal var eventWriteTimeoutMillis = 5_000L
    private val eventWriteDeadline = EventWriteDeadline(timeoutMillis = { eventWriteTimeoutMillis })
    // Dispatch may call listeners that send commands, so never hold eventWriteLock around it.
    // Activation takes these locks in the same order to reject retired ownership notifications.
    private val eventReadLock = Any()
    private val eventResourcesLock = Any()
    private val pendingEventSockets = linkedMapOf<ServerSocket, Socket>()
    private val activeEventSockets = linkedSetOf<Socket>()
    private val eventThreads = CopyOnWriteArrayList<Thread>()
    private val screenBorrow = CarPlayScreenBorrow(send = ::sendCommand)
    private val screenBorrowDiagnostics = CarPlayScreenBorrowDiagnostics()
    private val screenBorrowNotificationLock = Any()
    private var lastScreenBorrowNotification = CarPlayScreenBorrowState()

    val host: String = socket.inetAddress?.hostAddress ?: ""
    val localAddress: InetAddress? = socket.localAddress
    private val peerAddress: InetAddress? = socket.inetAddress
    internal val remoteAddress: InetAddress?
        get() = (socket.remoteSocketAddress as? InetSocketAddress)?.address
    val controllerId: String? get() = pairVerify.verifiedControllerId
    val sharedSecret: ByteArray? get() = pairVerify.shared?.copyOf()
    val videoInCar: Boolean get() = videoPlaybackNegotiated
    @Volatile private var videoPlaybackNegotiated = false
    @Volatile private var videoPlaybackAllowed = VideoInCar.allowed
    @Volatile private var videoPlaybackStatus = "idle"
    private val videoStateLock = Any()
    private var videoStatusStreamId: Long? = null // guarded by videoStateLock
    private enum class DataStreamKind { IAP, SETTINGS, PLAYBACK, OVERLAY, OTHER }
    private val dataStreams = ConcurrentHashMap<Long, DataStreamKind>()
    private val nextVideoStreamId = AtomicLong(3L)
    private val settingsStreamIdUsed = AtomicBoolean(false)

    internal fun allocateVideoDataStreamId(settings: Boolean = false): Long? {
        if (closed.get() || !videoPlaybackNegotiated) return null
        return if (settings && settingsStreamIdUsed.compareAndSet(false, true)) 2L
        else nextVideoStreamId.getAndIncrement().takeIf { it >= 3L }
    }
    private val videoPlaybackAvailability = VideoPlaybackAvailability { allowed ->
        sendCommand(
            linkedMapOf(
                "type" to "setVideoPlaybackAllowed",
                "params" to linkedMapOf("videoPlaybackAllowed" to allowed, "playbackStatus" to videoPlaybackStatus),
            ),
        )
    }

    fun syncedNtp(): BigInteger = ntp.syncedNtp()
    fun mediaTimeNanos(senderNanos: Long): Long? = ntp.mediaTimeNanos(senderNanos)
    fun ntpTimeNanos(timestamp: BigInteger): Long? = ntp.ntpTimeNanos(timestamp)

    internal fun logDebug(message: String) = debugLog(message)

    /** Preserve private diagnostics while accepting only the caller's safe summary for logcat. */
    internal fun logSensitiveDebug(message: String, systemMessage: String) =
        debugSensitiveLog(message, systemMessage)

    internal fun videoFrameRendered() {
        if (!closed.get()) listener.onVideoFrameRendered(this)
    }

    internal fun logTrace(message: String) = trace(message)

    fun start() {
        Thread(::runControl, "airplay-control").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        prepareClose()?.invoke()
    }

    private fun close(reason: CarPlayConnectionCloseReason) {
        prepareClose(reason)?.invoke()
    }

    /** Claim retirement under a media ownership lock; perform blocking teardown after releasing it. */
    internal fun prepareClose(reason: CarPlayConnectionCloseReason = CarPlayConnectionCloseReason.UNSPECIFIED): (() -> Unit)? =
        if (closed.compareAndSet(false, true)) ({ finishClose(reason) }) else null

    private fun finishClose(reason: CarPlayConnectionCloseReason) {
        if (legacyConnection) {
            commandResults.retire()
            closeEventResources()
            eventWriteDeadline.close()
            safeClose(socket)
            if (notified.compareAndSet(false, true)) listener.onLegacyConnectionClosed(this)
            return
        }
        val cancelled = commandResults.retire()
        // Native writes hold eventWriteLock and can wait indefinitely for a slow peer. Closing
        // their owned sockets must precede any listener or teardown that might need that lock.
        closeEventResources()
        eventWriteDeadline.close()
        synchronized(videoStateLock) {
            dataStreams.clear()
            videoStatusStreamId = null
            videoPlaybackStatus = "idle"
            videoPlaybackNegotiated = false
        }
        recordCommandResults(cancelled)
        screenBorrowDiagnostics.closed(reason, screenBorrowState)
        screenBorrow.close()
        notifyScreenBorrowChanged()
        synchronized(mainScreenLock) { mainScreenToken = null }
        clearClusterContent()
        safeClose(socket)
        try {
            media.onSessionClosed(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay media stream teardown failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        }
        audioSetups.close()
        if (recorded) {
            logAudioModes()
            debugLog(audioSetups.snapshot().summary(config))
        }
        teardown()
        if (notified.compareAndSet(false, true)) listener.onSessionEnded(this)
    }

    /** Stable identity of the usable primary screen; replaced on SETUP, absent after teardown/close. */
    internal fun mainScreenSessionToken(): Any? = if (closed.get()) null else mainScreenToken

    /** A returned resource without a data stream cannot be kept indefinitely as a usable display. */
    internal fun prepareCloseAfterScreenLoan(): (() -> Unit)? = synchronized(mainScreenLock) {
        if (mainScreenToken != null || mainScreenSetups != 0) return null
        var cleanup: (() -> Unit)? = null
        screenBorrow.claimReturnedScreen {
            cleanup = prepareClose(CarPlayConnectionCloseReason.SCREEN_RETURN_WITHOUT_STREAM)
            cleanup != null
        }
        cleanup
    }

    internal fun screenDataEnded(type: Int, failed: Boolean = false) {
        if (type != STREAM_TYPE_MAIN_SCREEN) return
        synchronized(mainScreenLock) { mainScreenToken = null }
        screenBorrowDiagnostics.screen(if (failed) CarPlayScreenDataBoundary.DATA_FAILED else CarPlayScreenDataBoundary.DATA_EOF,
            false, screenBorrowState)
    }

    /**
     * Asks the iPhone to draw CarPlay's cluster UI on the alt screen (showUI with the display's URL,
     * then a keyframe) or to stop drawing it (stopUI). The stream stays up either way; CarKit handles
     * both as car-initiated commands for a screen UUID.
     */
    fun setClusterUiShown(shown: Boolean): Boolean {
        synchronized(clusterCommandLock) {
            if (closed.get() || clusterStream <= 0) return false
            val content = synchronized(clusterContentLock) { clusterContent } ?: return false
            if (!shown) {
                val sent = sendCommand(mapOf("type" to "stopUI",
                    "params" to mapOf("uuid" to AirPlayInfoPlist.ALT_UUID)))
                return synchronized(clusterContentLock) {
                    val current = clusterContent ?: return false
                    if (closed.get() || current.stream != content.stream) {
                        if (sent) clusterContent = current.copy(displayed = null, shown = false, token = Any())
                        return false
                    }
                    if (sent) clusterContent = current.copy(shown = false)
                    sent
                }
            }
            return showClusterUrl(content, content.requested ?: return false)
        }
    }

    private data class ClusterContent(val stream: Int, val requested: String?, val displayed: String?,
        val shown: Boolean = true, val token: Any = Any())
    private val clusterContentLock = Any()
    private val clusterCommandLock = Any()
    @Volatile private var clusterContent: ClusterContent? = null
    private var requestedClusterUrl = config.cluster?.initialUrl // guarded by clusterContentLock

    /** Last delivered content for this stream. Pending selections never grant wheel zoom eligibility. */
    fun clusterUrl(): String? = clusterContentRoute()?.second

    /** One immutable snapshot keeps content and generation checks consistent without locking keys. */
    internal fun clusterContentRoute(): Triple<Int, String?, Any>? {
        val content = clusterContent ?: return null
        if (closed.get() || content.stream != clusterStream) return null
        return Triple(content.stream, content.displayed, content.token)
    }

    /**
     * Switches the dashboard to another of the iPhone's `altScreenURLs` without reconnecting: `showUI`
     * with that URL and a keyframe (on a Tang this switches map, turn card and both at once). With [send]
     * false (the map is paused) the URL is only kept for the next `showUI`. False without a cluster stream.
     */
    fun setClusterUrl(url: String, send: Boolean): Boolean {
        return synchronized(clusterCommandLock) {
            val content = synchronized(clusterContentLock) {
                val current = clusterContent ?: return false
                if (closed.get() || current.stream != clusterStream || config.cluster == null) return false
                requestedClusterUrl = url
                current.copy(requested = url).also { clusterContent = it }
            }
            if (!send) true else showClusterUrl(content, url)
        }
    }

    /** Seeds a retained controller selection even when this phone has not set up its cluster yet. */
    internal fun restoreClusterUrl(url: String, send: Boolean): Boolean = synchronized(clusterCommandLock) {
        val content = synchronized(clusterContentLock) {
            if (closed.get() || config.cluster == null) return false
            requestedClusterUrl = url
            clusterContent?.copy(requested = url)?.also { clusterContent = it }
        }
        if (content == null || !send || (content.shown && content.displayed == url)) true
        else showClusterUrl(content, url)
    }

    private fun showClusterUrl(content: ClusterContent, url: String): Boolean {
        if (closed.get() || clusterStream != content.stream) return false
        val uuid = AirPlayInfoPlist.ALT_UUID
        val uiSent = sendCommand(mapOf("type" to "showUI", "params" to mapOf("uuid" to uuid, "url" to url)))
        val sent = uiSent && clusterStream == content.stream && !closed.get() &&
            sendCommand(mapOf("type" to "forceKeyFrame", "params" to mapOf("uuid" to uuid)))
        return synchronized(clusterContentLock) {
            val current = clusterContent ?: return false
            if (closed.get() || current.stream != content.stream || clusterStream != content.stream) {
                // A command already in flight can outlast re-SETUP. Its displayed result is unknown.
                if (uiSent) clusterContent = current.copy(displayed = null, token = Any())
                return false
            }
            if (uiSent) clusterContent = current.copy(displayed = if (sent) url else null,
                shown = true, token = Any())
            sent
        }
    }

    private fun beginClusterContent() = synchronized(clusterContentLock) {
        val stream = ++clusterStreamSetups
        val initial = config.cluster?.initialUrl
        clusterContent = ClusterContent(stream, requestedClusterUrl, initial)
        clusterStream = stream
    }

    private fun clearClusterContent() = synchronized(clusterContentLock) {
        clusterStream = 0
        clusterContent = null
    }

    // Re-SETUP starts at initialURL. Reapply the saved live selection only after SETUP was answered,
    // or the event channel becomes ready, without claiming it was displayed before delivery.
    private fun reapplyClusterContent() {
        synchronized(clusterCommandLock) {
            val content = clusterContent ?: return
            val requested = content.requested ?: return
            if (content.shown && requested != content.displayed) showClusterUrl(content, requested)
        }
    }

    /**
     * Zooms CarPlay's dashboard map one step, as a car's own zoom controls do: the car command
     * changeMapZoomLevel for the cluster screen's UUID. Seen with Apple Maps on a Tang: zoomDirection 0
     * zooms in, 1 zooms out. Sent only while the cluster stream is up.
     */
    fun changeMapZoomLevel(zoomIn: Boolean): Boolean = clusterStream > 0 && sendCommand(
        linkedMapOf(
            "type" to "changeMapZoomLevel",
            "params" to linkedMapOf(
                "uuid" to AirPlayInfoPlist.ALT_UUID,
                "zoomDirection" to if (zoomIn) ZOOM_DIRECTION_IN else ZOOM_DIRECTION_OUT,
            ),
        ),
    )

    /** Moves CarPlay on the main screen to one of its declared view areas, without reconnecting. */
    fun showViewArea(index: Int): Boolean =
        sendCommand(AirPlayInfoPlist.viewAreaCommand(index, config.main.viewAreas?.size ?: 1))

    fun sendCommand(command: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        sendCommandLocked(command)
    }

    val screenBorrowState: CarPlayScreenBorrowState get() = screenBorrow.snapshot()

    /** Borrow only the screen; the controller, streams, iAP tunnel, timing and audio remain alive. */
    fun setScreenBorrowed(borrowed: Boolean): CarPlayScreenBorrowState {
        screenBorrow.setDesired(borrowed)
        notifyScreenBorrowChanged()
        return screenBorrowState
    }

    private fun notifyScreenBorrowChanged() {
        val state = synchronized(screenBorrowNotificationLock) {
            val next = screenBorrowState
            if (next == lastScreenBorrowNotification) return
            lastScreenBorrowNotification = next
            screenBorrowDiagnostics.changed(next)
            next
        }
        debugLog("CarPlay screen desired=${state.desired} sent=${state.sent} owner=${state.owner} pending=${state.pending}")
        listener.onScreenBorrowChanged(this, state)
    }

    /**
     * A message on a video in car remote control session, framed like the iPhone's own: POST /command
     * with X-Apple-StreamID and {params: {data: bplist(message)}}.
     */
    fun sendRemoteControlMessage(streamId: Long, message: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        val kind = dataStreams[streamId]
        if (closed.get() || kind != DataStreamKind.PLAYBACK && kind != DataStreamKind.OVERLAY) return false
        sendCommandLocked(
            linkedMapOf("params" to linkedMapOf("data" to BplistCodec.encode(message))),
            "X-Apple-StreamID: $streamId\r\n",
        )
    }

    /**
     * Video in car: retains whether video may play now and sends the latest value once SETUP has
     * enabled video and the event channel is ready. An iPhone without the feature gets no command.
     */
    internal fun setVideoPlaybackAllowed(allowed: Boolean): VideoPlaybackDelivery {
        videoPlaybackAllowed = allowed
        return videoPlaybackAvailability.setDesired(allowed)
    }

    /** Only the current playback stream may report its confirmed picture/audio-only state. */
    internal fun setVideoPlaybackStatus(streamId: Long, status: String): Boolean {
        val changed = synchronized(videoStateLock) {
            if (closed.get() || dataStreams[streamId] != DataStreamKind.PLAYBACK ||
                status !in setOf("idle", "video", "audioOnly")) return false
            (videoPlaybackStatus != status || videoStatusStreamId != streamId).also {
                videoStatusStreamId = streamId
                videoPlaybackStatus = status
            }
        }
        if (changed) videoPlaybackAvailability.refresh()
        return true
    }

    private fun registerDataStream(stream: Map<String, Any?>, response: Map<String, Any?>): Boolean = synchronized(videoStateLock) {
        val id = (response["streamID"] as? Number)?.toLong()?.takeIf { it > 0 } ?: return false
        if (closed.get()) return false
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase()
        val kind = when {
            id == 1L -> DataStreamKind.IAP
            uuid == VideoInCar.SETTINGS_CHANNEL_UUID -> DataStreamKind.SETTINGS
            uuid == VideoInCar.PLAYBACK_UUID -> DataStreamKind.PLAYBACK
            uuid in VideoInCar.REMOTE_CONTROL_UUIDS -> DataStreamKind.OVERLAY
            else -> DataStreamKind.OTHER
        }
        if (kind == DataStreamKind.SETTINGS) dataStreams.entries.removeAll { it.value == DataStreamKind.SETTINGS }
        if (dataStreams.size >= MAX_DATA_STREAMS && !dataStreams.containsKey(id)) return false
        dataStreams[id] = kind
        true
    }

    private fun retireDataStreams(ids: Collection<Long>, closeMedia: Boolean) {
        val retired = synchronized(videoStateLock) {
            ids.mapNotNull { id -> dataStreams.remove(id)?.let { id to it } }.also { entries ->
                if (entries.any { it.first == videoStatusStreamId }) {
                    videoStatusStreamId = null
                    videoPlaybackStatus = "idle"
                }
            }
        }
        for ((id, kind) in retired) {
            if (closeMedia) media.onDataStreamTeardown(this, id)
            if (kind == DataStreamKind.PLAYBACK) listener.onVideoPlaybackStreamEnded(this, id)
        }
        // The peer already knows it retired this stream. Do not delay resource/UI cleanup on an
        // unrelated blocked event write; the next permission/status update carries the idle state.
    }

    private fun sendCommandLocked(command: Map<String, Any?>, extraHeaders: String = ""): Boolean {
        if (closed.get()) return false
        val socket = eventSocket ?: return false
        val cipher = eventCipher ?: return false
        eventCseq++
        val cseq = eventCseq
        val generation = eventGeneration
        val screenRequest = if (command["type"] == "changeModes") {
            ((command["params"] as? Map<*, *>)?.get("resources") as? List<*>)
                ?.filterIsInstance<Map<*, *>>()?.firstOrNull { (it["resourceID"] as? Number)?.toInt() == 1 }
                ?.get("transferType") as? Number
        } else null
        val borrowed = when (screenRequest?.toInt()) { 3 -> true; 4 -> false; else -> null }
        val body = BplistCodec.encode(command)
        val head = "POST /command RTSP/1.0\r\n" + extraHeaders +
            "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "CSeq: $cseq\r\n\r\n"
        trace("airplay event tx headers=$head bodyHex=${body.toHex()}")
        if (borrowed != null) recordCommandResults(commandResults.request(generation, cseq, borrowed))
        return try {
            val bytes = cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body)
            val output = RawTraffic.output("iphone/AirPlaySession/${socket.remoteSocketAddress}/${socket.localPort}/out", socket.getOutputStream())
            eventWriteDeadline.write(socket) {
                output.write(bytes)
                output.flush()
            }
            if (borrowed != null) recordCommandResults(commandResults.written(generation, cseq))
            true
        } catch (error: Exception) {
            if (borrowed != null) recordCommandResults(commandResults.failed(generation, cseq))
            Log.w(TAG, "airplay event command failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
            if (eventSocket === socket && eventGeneration == generation)
                close(CarPlayConnectionCloseReason.EVENT_SEND_FAILED)
            false
        }
    }

    private fun recordCommandResults(events: List<CarPlayCommandResults.Event>) {
        for (event in events) {
            screenBorrowDiagnostics.command(event, screenBorrowState)
            debugLog("CarPlay screen command ${event.boundary} generation=${event.generation} " +
                "cseq=${event.cseq} borrowed=${event.borrowed} result=${event.result} " +
                "rtspStatus=${event.rtspStatus ?: "unknown"} commandStatus=${event.commandStatus ?: "unknown"}",
                uiVisible = false)
        }
    }

    fun sendTouch(contacts: List<AirPlayContact>): Boolean {
        val scaled = contacts.map {
            it.copy(x = it.x * config.main.widthPixels, y = it.y * config.main.heightPixels)
        }
        val report = AirPlayHid.touchReport(scaled)
        val sendStartNs = System.nanoTime()
        val sent = sendHidReport(AirPlayHid.TOUCH_HID_UID, report)
        if (sent) com.shilapi.xcertplay.media.TouchLatencyProbe.onTouchSent(sendStartNs, System.nanoTime() - sendStartNs)
        if (sent && firstTouchSendLogged.compareAndSet(false, true)) {
            Log.i(TAG, "airplay touch report sent contacts=${scaled.size} reportBytes=${report.size}")
        } else if (!sent && touchSendFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "airplay touch dropped: event channel is not ready")
        }
        return sent
    }

    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true) {
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(state))
        if (momentary) sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState()))
    }

    fun sendKnobSelect(down: Boolean) =
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState(select = down)))

    fun sendMedia(index: Int) {
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(index))
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(0))
    }

    fun sendTelephony(index: Int) {
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(index))
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(0))
    }

    fun invokeSiri() {
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 2)))
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 3)))
    }

    fun sendIapMessage(data: ByteArray, timeoutMillis: Long = 0L): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val command = linkedMapOf<String, Any?>(
            "type" to "iAPSendMessage",
            "params" to linkedMapOf("data" to data),
        )
        if (timeoutMillis == 0L) return sendCommand(command)

        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        while (true) {
            val sent = synchronized(eventWriteLock) {
                if (eventSocket == null || eventCipher == null) {
                    null
                } else {
                    sendCommandLocked(command)
                }
            }
            if (sent != null) return sent
            if (closed.get()) return false

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) return false
            val sleepMillis = minOf(
                EVENT_READY_POLL_MILLIS,
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
            ).coerceAtLeast(1)
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun setNightMode(night: Boolean): Boolean = synchronized(eventWriteLock) {
        pendingNightMode = night
        sendPendingNightModeLocked()
    }

    private fun sendPendingNightModeLocked(): Boolean {
        val night = pendingNightMode ?: return true
        val sent = sendCommandLocked(
            linkedMapOf("type" to "setNightMode", "params" to linkedMapOf("nightMode" to night)),
        )
        if (sent) pendingNightMode = null
        return sent
    }

    private fun sendHidReport(uid: Int, report: ByteArray): Boolean =
        sendCommand(
            linkedMapOf(
                "type" to "hidSendReport",
                "uuid" to uid.toString(16),
                "hidReport" to report,
            ),
        )

    private fun runControl() {
        var accumulated = ByteArray(0)
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var closeReason = "session closed"
        var closeBoundary = CarPlayConnectionCloseReason.CONTROL_STOPPED
        var carPlayProtocolSelected = false
        var receiverDiscovery: ReceiverDiscoveryInfo.Discovery? = null
        try {
            if (closed.get()) return
            com.shilapi.xcertplay.network.TcpLiveness.configure(socket) { debugLog(it) }
            val input = BufferedInputStream(RawTraffic.input("iphone/AirPlaySession/${socket.remoteSocketAddress}/${socket.localPort}/in", socket.getInputStream()))
            val output = BufferedOutputStream(RawTraffic.output("iphone/AirPlaySession/${socket.remoteSocketAddress}/${socket.localPort}/out", socket.getOutputStream()))
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) {
                    closeReason = "peer EOF"
                    closeBoundary = CarPlayConnectionCloseReason.PEER_EOF
                    break
                }
                var plaintext = buffer.copyOf(count)
                val activeCipher = cipher
                if (activeCipher != null) {
                    encBuf += plaintext
                    val decrypted = try {
                        activeCipher.decrypt(encBuf)
                    } catch (error: Exception) {
                        closeReason = "control decrypt failed: ${error.message ?: error.javaClass.simpleName}"
                        closeBoundary = CarPlayConnectionCloseReason.CONTROL_DECRYPT_FAILED
                        Log.e(TAG, "airplay control decrypt failed encrypted=${encBuf.size} type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
                        break
                    }
                    encBuf = decrypted.rest
                    plaintext = decrypted.data
                }
                accumulated += plaintext
                val parsed = RtspMessage.parseMessages(accumulated)
                accumulated = parsed.rest
                for ((requestIndex, request) in parsed.messages.withIndex()) {
                    val unselectedPlaintext = !carPlayProtocolSelected && cipher == null &&
                        !pairSetup.complete && !pairVerify.isVerified && !recorded && activeStreams.isEmpty()
                    if (unselectedPlaintext &&
                        ReceiverDiscoveryInfo.isLegacyStart(request)) {
                        legacyConnection = true
                        output.flush()
                        val queued = parsed.messages.drop(requestIndex)
                        val legacyInput = SequenceInputStream(ByteArrayInputStream(accumulated), input)
                        debugLog("airplay legacy handoff queuedRequests=${queued.size} bufferedBytes=${accumulated.size}")
                        val served = ReceiverDiscoveryInfo.serveLegacyConnection(socket, legacyInput, queued, receiverDiscovery)
                        if (!served) {
                            val response = RtspMessage.Response(status = 503, statusText = "Service Unavailable")
                            output.write(RtspMessage.buildResponse(request, response))
                            output.flush()
                        }
                        closeReason = if (served) "legacy receiver completed" else "legacy receiver unavailable"
                        return
                    }
                    val bluetoothProbe = unselectedPlaintext && ReceiverDiscoveryInfo.isBluetoothProbe(request)
                    if (bluetoothProbe) legacyConnection = true else {
                        carPlayProtocolSelected = true
                        legacyConnection = false
                    }
                    val cseq = request.headers["cseq"] ?: "-"
                    val path = request.path.lowercase()
                    val showInDebugOverlay =
                        !path.endsWith("/feedback") &&
                            !(request.method == "POST" && path.endsWith("/command"))
                    debugSensitiveLog(
                        "airplay rx ${request.method} ${request.path} cseq=$cseq body=${request.body.size}",
                        AirPlayControlDiagnostics.request(request.method, request.path, request.body.size),
                        showInDebugOverlay,
                    )
                    if (showInDebugOverlay) debugLog(
                        AirPlayControlDiagnostics.request(request.method, request.path, request.body.size),
                        false,
                    )
                    trace(
                        "airplay control rx headers=${request.headers} " +
                            "bodyHex=${request.body.toHex()}",
                    )
                    val response = try {
                        if (bluetoothProbe) {
                            val discovery = requireNotNull(ReceiverDiscoveryInfo.discover(request, receiverDiscovery))
                            receiverDiscovery = discovery
                            discovery.response
                        } else handle(request)
                    } catch (error: Exception) {
                        Log.e(TAG, "airplay handler failed " +
                            AirPlayControlDiagnostics.request(request.method, request.path, request.body.size) +
                            " type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
                        RtspMessage.Response(status = 500)
                    }
                    debugSensitiveLog(
                        "airplay tx status=${response.status ?: 200} cseq=$cseq body=${response.body.size}",
                        "airplay tx status=${response.status ?: 200} bodyBytes=${response.body.size}",
                        showInDebugOverlay,
                    )
                    if (showInDebugOverlay) debugLog(
                        "airplay control response status=${response.status ?: 200} contentBytes=${response.body.size}",
                        false,
                    )
                    val wire = RtspMessage.buildResponse(request, response)
                    trace("airplay control tx wireHex=${wire.toHex()}")
                    output.write(cipher?.encrypt(wire) ?: wire)
                    if (cipher == null && pairVerify.controlKeys != null) {
                        val keys = pairVerify.controlKeys!!
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        debugLog("airplay control encryption enabled")
                    }
                }
                output.flush()
                if (!legacyConnection) notifySetupResponseSent()
            }
        } catch (error: Exception) {
            closeReason = "control I/O failed: ${error.message ?: error.javaClass.simpleName}"
            closeBoundary = CarPlayConnectionCloseReason.CONTROL_IO_FAILED
            if (!closed.get()) Log.e(TAG, "airplay control I/O failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        } finally {
            debugSensitiveLog("airplay control closing reason=$closeReason activeStreams=$activeStreams",
                "airplay control closing boundary=$closeBoundary activeStreamCount=${activeStreams.size}")
            close(closeBoundary)
        }
    }

    private fun handle(request: RtspMessage.Request): RtspMessage.Response {
        when (request.method) {
            "SETUP" -> return handleSetup(request)
            "SET_PARAMETER" -> {
                // iOS can replace the mask when the display changes; never decode PNG on RTSP.
                if (config.main.useIphoneCornerMask && request.body.size <=
                    IPhoneCornerMaskWireLimit.MAX_PNG_BYTES + 64 * 1024) {
                    val value = runCatching { BplistCodec.decode(request.body) }.getOrNull()
                    findIphoneCornerMask(value)?.let(::notifyCornerMask)
                }
                return RtspMessage.Response(status = 200)
            }
            "RECORD" -> {
                recorded = true
                debugLog(AirPlayAudioDiagnostics.recorded(config))
                logAudioModes()
                listener.onSessionActive(this)
                return RtspMessage.Response(status = 200)
            }
            "TEARDOWN" -> return handleTeardown(request)
        }

        if (config.bufferedAudioOutputEnabled && request.method in BUFFERED_AUDIO_METHODS) {
            val body = if (request.body.isEmpty() && request.method == "GETANCHOR") emptyMap() else {
                runCatching { asMap(BplistCodec.decode(request.body)) }.getOrNull()
                    ?: return RtspMessage.Response(status = 400)
            }
            if (request.method == "FLUSHBUFFERED" &&
                (body.containsKey("flushFromSeq") || body.containsKey("flushFromTS"))) {
                // A deferred range must preserve playback before its future boundary,
                // including audio already relayed to the browser. Do not treat it as
                // an immediate flush until that timed protocol is implemented.
                debugLog("airplay FLUSHBUFFERED rejected reason=deferred-range-unsupported")
                return RtspMessage.Response(status = 501, statusText = "Not Implemented")
            }
            val response = media.onBufferedAudioControl(this, request.method, body)
            if (request.method != "GETANCHOR") debugSensitiveLog(
                "airplay ${request.method} $body -> ${response ?: "ok"}",
                "airplay buffered audio control received responsePresent=${response != null}")
            return if (response == null) RtspMessage.Response(status = 200) else RtspMessage.Response(
                headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                body = BplistCodec.encode(response),
            )
        }

        val path = request.path.lowercase()
        return when {
            path.endsWith("/pair-setup") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairSetup.handle(request.body),
            )
            path.endsWith("/pair-verify") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairVerify.handle(request.body),
            )
            path.endsWith("/auth-setup") -> {
                val body = mfi?.let { MfiSapAuthSetup.handle(request.body, it) }
                if (body == null) RtspMessage.Response(status = 400)
                else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
            }
            path.endsWith("/info") -> {
                val info = AirPlayInfoPlist.build(config, videoPlaybackNegotiated, videoPlaybackAllowed)
                if (request.body.isNotEmpty()) {
                    val requestInfo = try {
                        BplistCodec.decode(request.body).toString()
                    } catch (_: Exception) {
                        "<unparseable ${request.body.size} bytes>"
                    }
                    debugSensitiveLog("airplay /info request=$requestInfo",
                        "airplay /info request bodyBytes=${request.body.size}")
                }
                Log.i(
                    TAG,
                    "airplay /info features=${info["features"]} " +
                        "audioFormats=${(info["audioFormats"] as? List<*>)?.size ?: 0} " +
                        "audioLatencies=${(info["audioLatencies"] as? List<*>)?.size ?: 0}",
                )
                debugLog(AirPlayAudioDiagnostics.info(config, info))
                debugLog("airplay /info videoInCar=${config.videoInCar} negotiated=$videoPlaybackNegotiated " +
                    "videoPlaybackInfo=${info.containsKey("videoPlaybackInfo")} videoPlaybackAllowed=$videoPlaybackAllowed")
                debugSensitiveLog("airplay /info displays=${info["displays"]}",
                    "airplay /info displayCount=${(info["displays"] as? List<*>)?.size ?: 0}")
                RtspMessage.Response(
                    headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                    body = BplistCodec.encode(info),
                )
            }
            request.method == "POST" && path.endsWith("/command") -> handleCommand(request)
            request.method == "POST" && path.endsWith("/feedback") -> {
                val body = media.onFeedback(this)
                if (body == null) {
                    RtspMessage.Response(status = 200)
                } else {
                    RtspMessage.Response(
                        headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                        body = BplistCodec.encode(body),
                    )
                }
            }
            else -> RtspMessage.Response(status = 200)
        }
    }

    private fun notifySetupResponseSent() {
        try {
            media.onSetupResponseSent(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay SETUP response callback failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        }
        reapplyClusterContent()
    }

    private fun debugLog(message: String, uiVisible: Boolean = true) {
        Log.i(TAG, message)
        if (!uiVisible) return
        try {
            listener.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(TAG, "debug log callback failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        }
    }

    /** Raw protocol metadata remains available to the diagnostic callback, never to logcat. */
    private fun debugSensitiveLog(message: String, systemMessage: String, uiVisible: Boolean = true) {
        Log.i(TAG, systemMessage)
        if (!uiVisible) return
        try {
            listener.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(TAG, "debug log callback failed type=" +
                com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        }
    }

    private fun trace(message: String) {
        try {
            listener.onDebugLog("TRACE $message")
        } catch (error: Exception) {
            Log.w(TAG, "trace log callback failed type=" +
                com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        }
    }

    private fun handleSetup(request: RtspMessage.Request): RtspMessage.Response {
        val dict = try {
            asMap(BplistCodec.decode(request.body)) ?: return RtspMessage.Response(status = 400)
        } catch (error: Exception) {
            Log.e(TAG, "airplay SETUP plist decode failed bodyBytes=${request.body.size} type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
            return RtspMessage.Response(status = 400)
        }
        debugSensitiveLog("airplay SETUP keys=${dict.keys.sorted()}",
            "airplay SETUP fieldCount=${dict.size}")
        val streams = dict["streams"] as? List<*>
        if (streams != null) {
            val responseStreams = handleStreams(streams)
            debugSensitiveLog("airplay SETUP response streams=$responseStreams",
                "airplay SETUP response streamCount=${responseStreams.size}")
            val body = BplistCodec.encode(linkedMapOf("streams" to responseStreams))
            trace("airplay SETUP response bplistHex=${body.toHex()}")
            return RtspMessage.Response(headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE), body = body)
        }

        synchronized(initialSetupLock) {
            if (closed.get()) return invalidSetupState()
            val cseq = request.headers["cseq"]?.takeIf { it.isNotEmpty() }
                ?: return RtspMessage.Response(status = 400)
            val digest = MessageDigest.getInstance("SHA-256").digest(request.body)
            initialSetup?.let { previous ->
                return if (previous.cseq == cseq && previous.path == request.path &&
                    previous.protocol == request.protocol && previous.bodyDigest.contentEquals(digest)) {
                    previous.response.copy(headers = previous.response.headers.toMap(), body = previous.response.body.copyOf())
                } else invalidSetupState()
            }
            if (eventCipherInstalled) return invalidSetupState()
            val response = initializeSessionSetup(dict)
            initialSetup = InitialSetupTransaction(cseq, request.path, request.protocol, digest,
                response.copy(headers = response.headers.toMap(), body = response.body.copyOf()))
            return response
        }
    }

    private fun initializeSessionSetup(dict: Map<String, Any?>): RtspMessage.Response {
        val name = string(dict["name"])
        val deviceId = string(dict["deviceID"])
        val wifiMac = string(dict["macAddress"]).lowercase()
        val model = string(dict["model"])
        debugSensitiveLog(
            AirPlayPeerDiagnostics.summary(model, string(dict["osVersion"]), string(dict["sourceVersion"])),
            "Phone display peer modelReported=${model.isNotEmpty()} " +
                "osVersionReported=${string(dict["osVersion"]).isNotEmpty()} " +
                "sourceVersionReported=${string(dict["sourceVersion"]).isNotEmpty()}",
        )
        if (deviceId.isNotEmpty()) deviceBtMac = deviceId
        if (name.isNotEmpty() || deviceId.isNotEmpty() || wifiMac.isNotEmpty()) {
            listener.onDeviceInfo(this, AirPlayDeviceInfo(name, deviceId, wifiMac, model))
        }

        val peerTimingPort = long(dict["timingPort"])?.toInt() ?: 0
        val response = linkedMapOf<String, Any?>(
            "timingPort" to openTiming(peerTimingPort),
            "eventPort" to openEvent(),
        )
        if (dict["keepAliveLowPower"] == true || dict["keepAliveLowPower"] == 1L) {
            response["keepAlivePort"] = openKeepAlive()
        }
        val features = setupEnabledFeatures(config, dict["features"] as? List<*>)
        val videoPlaybackEnabled = VideoInCar.FEATURE in features
        videoPlaybackNegotiated = videoPlaybackEnabled
        val videoDelivery = videoPlaybackAvailability.setFeatureEnabled(videoPlaybackEnabled)
        debugLog("airplay video playback negotiated=$videoPlaybackEnabled availability=$videoDelivery")
        response["enabledFeatures"] = features
        return RtspMessage.Response(
            headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
            body = BplistCodec.encode(response),
        )
    }

    private fun handleStreams(streams: List<*>): List<Any?> {
        val result = arrayListOf<Any?>()
        for (entry in streams) {
            val stream = asMap(entry) ?: continue
            val type = long(stream["type"])?.toInt() ?: continue
            debugSensitiveLog("airplay SETUP stream type=$type payload=$stream",
                "airplay SETUP stream type=$type")
            when (type) {
                STREAM_TYPE_MAIN_SCREEN, STREAM_TYPE_ALT_SCREEN -> {
                    val primary = type == STREAM_TYPE_MAIN_SCREEN
                    val install = !primary || synchronized(mainScreenLock) {
                        if (closed.get()) false else { mainScreenSetups++; true }
                    }
                    if (!install) continue
                    val port = try {
                        media.onScreen(this, type, stream).also { accepted ->
                            if (primary && accepted != null) synchronized(mainScreenLock) {
                                if (!closed.get()) mainScreenToken = Any()
                            }
                        }
                    } finally {
                        if (primary) synchronized(mainScreenLock) { mainScreenSetups-- }
                    }
                    if (primary && port != null && !closed.get())
                        screenBorrowDiagnostics.screen(CarPlayScreenDataBoundary.SETUP, true, screenBorrowState)
                    debugLog("airplay screen stream type=$type dataPort=${port ?: "rejected"}")
                    if (port != null) {
                        if (type == STREAM_TYPE_MAIN_SCREEN && config.main.useIphoneCornerMask) {
                            findIphoneCornerMask(stream)?.let(::notifyCornerMask)
                        }
                        activeStreams.add(type)
                        if (type == STREAM_TYPE_ALT_SCREEN) beginClusterContent()
                        result.add(linkedMapOf("type" to type, "dataPort" to port))
                    }
                }
                STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO -> {
                    // Car Bluetooth sound: the iPhone should not open audio streams; decline one it opens anyway.
                    val streamResponse = if (config.receivesAudio) media.onAudio(this, type, stream) else null
                    audioSetups.record(type, stream, streamResponse != null)
                    debugLog(AirPlayAudioDiagnostics.setup(config, type, stream, streamResponse))
                    logAudioModes()
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                STREAM_TYPE_MAIN_BUFFERED_AUDIO -> {
                    val streamResponse = if (config.bufferedAudioOutputEnabled) media.onBufferedAudio(this, stream) else null
                    audioSetups.record(type, stream, streamResponse != null)
                    debugLog(AirPlayAudioDiagnostics.setup(config, type, stream, streamResponse))
                    logAudioModes()
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                STREAM_TYPE_DATA -> {
                    val uuid = (stream["clientTypeUUID"] as? String)?.uppercase()
                    val needsVideo = uuid == VideoInCar.SETTINGS_CHANNEL_UUID || uuid in VideoInCar.REMOTE_CONTROL_UUIDS
                    val offeredResponse = if (needsVideo && !videoPlaybackNegotiated) null else media.onDataStream(this, stream)
                    val streamResponse = offeredResponse?.takeIf { registerDataStream(stream, it) }
                    if (offeredResponse != null && streamResponse == null) {
                        (offeredResponse["streamID"] as? Number)?.toLong()?.let { media.onDataStreamTeardown(this, it) }
                    }
                    debugLog(
                        "airplay data stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                else -> debugLog("airplay unsupported stream type=$type")
            }
        }
        return result
    }

    private fun handleCommand(request: RtspMessage.Request): RtspMessage.Response {
        val body = try {
            asMap(BplistCodec.decode(request.body)) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap<String, Any?>()
        }
        val type = string(body["type"])
        val params = asMap(body["params"]) ?: emptyMap()
        debugSensitiveLog("airplay command type=$type keys=${params.keys.sorted()}",
            "airplay command received fieldCount=${params.size}")
        if (type == "modesChanged") {
            audioModes.onModesChanged(params)
            logAudioModes()
            screenBorrow.onModesChanged(params)
            notifyScreenBorrowChanged()
        }
        val streamId = request.headers["x-apple-streamid"]?.toLongOrNull()
        val data = params["data"] as? ByteArray
        if (streamId != null && data != null) {
            val message = runCatching { asMap(BplistCodec.decode(data)) }.getOrNull()
            if (!closed.get() && message != null) when (dataStreams[streamId]) {
                DataStreamKind.PLAYBACK -> listener.onRemoteControlMessage(this, streamId, message)
                DataStreamKind.OVERLAY -> if (message["kind"] == "request") {
                    val reply = message.filterKeys { it in setOf("type", "messageID", "controlMessage", "property") } + ("kind" to "response")
                    sendRemoteControlMessage(streamId, reply)
                }
                else -> Unit // Settings, iAP and retired IDs cannot control the video player.
            }
            return RtspMessage.Response(status = 200)
        }
        if (type == "changeVideoPlaybackToAudioOnly" && videoPlaybackNegotiated) {
            val streams = dataStreams.filterValues { it == DataStreamKind.PLAYBACK }.keys.toList()
            streams.forEach { id -> listener.onRemoteControlMessage(this, id, mapOf("type" to type)) }
        }
        if (type == "requestUI" && string(params["url"]) == VideoInCar.UI_URL) {
            if (videoPlaybackNegotiated && dataStreams.containsValue(DataStreamKind.PLAYBACK)) listener.onVideoPlaybackUiRequested(this)
        } else if (type == "requestUI") {
            listener.onHostUiRequested(this)
        }
        listener.onCommand(this, type, params)
        return RtspMessage.Response(status = 200)
    }

    private fun handleTeardown(request: RtspMessage.Request): RtspMessage.Response {
        val decodedBody = if (request.body.isEmpty()) emptyMap<String, Any?>() else try {
            BplistCodec.decode(request.body) as? Map<*, *> ?: return RtspMessage.Response(status = 400)
        } catch (_: Exception) {
            return RtspMessage.Response(status = 400)
        }
        if (decodedBody.containsKey("streams") && decodedBody["streams"] !is List<*>) return RtspMessage.Response(status = 400)
        val types = teardownStreamTypes(decodedBody)
        val ids = ((decodedBody["streams"] as? List<*>).orEmpty()).filterIsInstance<Map<*, *>>()
            .filter { (it["type"] as? Number)?.toLong() == STREAM_TYPE_DATA.toLong() }
            .mapNotNull { (it["streamID"] as? Number)?.toLong()?.takeIf { id -> id > 0 } }

        debugSensitiveLog(
            "airplay TEARDOWN types=${types ?: "all"} activeBefore=$activeStreams " +
                "body=${request.body.size} bytes payload=$decodedBody",
            "airplay TEARDOWN all=${types == null} streamTypeCount=${types?.size ?: 0} " +
                "activeStreamCount=${activeStreams.size} bodyBytes=${request.body.size}",
        )
        trace("airplay TEARDOWN raw${request.body.size}Hex=${request.body.toHex()}")

        // Restore wheel input before releasing media resources, which may take time to close.
        if (types == null || STREAM_TYPE_MAIN_SCREEN in types) {
            synchronized(mainScreenLock) { mainScreenToken = null }
            screenBorrowDiagnostics.screen(CarPlayScreenDataBoundary.TEARDOWN, false, screenBorrowState)
        }
        if (types == null || STREAM_TYPE_ALT_SCREEN in types) clearClusterContent()
        if (types == null || STREAM_TYPE_DATA in types) retireDataStreams(dataStreams.keys.toList(), closeMedia = false)
        else retireDataStreams(ids, closeMedia = true)
        if (types != null && STREAM_TYPE_DATA !in types && dataStreams.isEmpty()) activeStreams.remove(STREAM_TYPE_DATA)
        if (types == null) {
            activeStreams.toList().forEach { media.onTeardown(this, it) }
            activeStreams.clear()
        } else {
            types.forEach { type -> if (activeStreams.remove(type)) media.onTeardown(this, type) }
        }
        if (STREAM_TYPE_ALT_SCREEN !in activeStreams) clearClusterContent()
        audioSetups.retire(types)
        logAudioModes()
        return RtspMessage.Response(status = 200)
    }

    private fun logAudioModes() {
        audioModes.changed(config, audioSetups.snapshot())?.let { debugLog(it) }
    }

    private fun notifyCornerMask(png: ByteArray) {
        if (png.size !in 45..IPhoneCornerMaskWireLimit.MAX_PNG_BYTES) return
        listener.onCornerMask(this, png.copyOf(), config.main.widthPixels)
    }

    private fun openTiming(peerPort: Int): Int {
        val port = ntp.listen()
        peerAddress?.let { ntp.start(it, peerPort) }
        return port
    }

    internal fun openKeepAlive(): Int {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            val port = socket.localPort
            val previous = synchronized(eventResourcesLock) {
                if (closed.get()) throw IOException("CarPlay session is closed")
                val previous = keepAliveSocket to keepAliveThread
                keepAliveSocket = socket
                keepAliveThread = Thread({ runKeepAlive(socket) }, "airplay-keepalive").apply {
                    isDaemon = true
                    start()
                }
                previous
            }
            safeClose(previous.first)
            previous.second?.interrupt()
            return port
        } catch (error: Exception) {
            safeClose(socket)
            throw error
        }
    }

    private fun runKeepAlive(socket: DatagramSocket) {
        val buffer = ByteArray(512)
        try {
            while (!closed.get() && !socket.isClosed) {
                RawTraffic.receive(socket, DatagramPacket(buffer, buffer.size))
            }
        } catch (_: Exception) {
            // Closing/replacing this UDP socket is terminal for its worker. Retrying a closed
            // socket would spin while an otherwise healthy CarPlay control session stays alive.
        } finally {
            safeClose(socket)
            synchronized(eventResourcesLock) {
                if (keepAliveSocket === socket) {
                    keepAliveSocket = null
                    keepAliveThread = null
                }
            }
        }
    }

    internal fun openEvent(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("::"))
        val port = server.localPort
        try {
            synchronized(eventReadLock) {
                // Events HKDF uses the pair-verify secret and fixed labels. Resetting a second
                // cipher to nonce zero in this control session would reuse the AEAD key/nonce.
                if (eventCipherInstalled) throw IOException("Event recovery requires a new CarPlay control session")
                val previous = synchronized(eventResourcesLock) {
                    if (closed.get()) throw IOException("CarPlay session is closed")
                    (eventServer to pendingEventSockets.values.toList()).also {
                        eventServer = server
                        pendingEventSockets.clear()
                    }
                }
                // A new SETUP retires the unused old listener without touching its active
                // event socket; that socket lives until the replacement actually connects.
                safeClose(previous.first)
                previous.second.forEach(::safeClose)
                if (!spawnEvent("airplay-event-accept") { acceptEvent(server) }) {
                    throw IOException("CarPlay session is closed")
                }
            }
            return port
        } catch (error: Exception) {
            safeClose(server)
            throw error
        }
    }

    private fun teardown() {
        screenBorrow.setEventReady(false)
        videoPlaybackAvailability.setEventReady(false)
        videoPlaybackAvailability.setFeatureEnabled(false)
        ntp.close()
    }

    private fun closeEventResources() {
        val resources = synchronized(eventResourcesLock) {
            EventResources(eventServer, keepAliveSocket, keepAliveThread, eventThreads.toList(),
                pendingEventSockets.values.toList() + activeEventSockets).also {
                eventServer = null
                keepAliveSocket = null
                keepAliveThread = null
                eventThreads.clear()
                pendingEventSockets.clear()
                activeEventSockets.clear()
            }
        }
        val socket = eventSocket
        eventSocket = null
        eventCipher = null
        safeClose(resources.keepAlive)
        resources.keepAliveThread?.interrupt()
        safeClose(resources.server)
        resources.pending.forEach(::safeClose)
        safeClose(socket)
        resources.workers.forEach { it.interrupt() }
    }

    private fun acceptEvent(server: ServerSocket) {
        var accepted: Socket? = null
        try {
            val socket = server.accept()
            accepted = socket
            val candidate = synchronized(eventResourcesLock) {
                if (closed.get() || eventServer !== server) false
                else { pendingEventSockets[server] = socket; true }
            }
            if (!candidate) return
            // The advertised port accepts exactly one encrypted event connection.
            safeClose(server)
            socket.setSoLinger(true, 0)
            // Avoid Nagle coalescing on this interactive event connection: small HID/event writes
            // need not wait for earlier unacknowledged data.
            socket.tcpNoDelay = true
            debugSensitiveLog("airplay event connection accepted from ${socket.remoteSocketAddress} noDelay=${socket.tcpNoDelay}",
                "airplay event connection accepted noDelay=${socket.tcpNoDelay}")
            val shared = pairVerify.shared
            if (shared == null) {
                Log.e(TAG, "airplay event rejected: pair-verify shared secret unavailable")
                safeClose(socket)
                closeForEventAcceptFailure(server, CarPlayConnectionCloseReason.EVENT_AUTH_UNAVAILABLE)
                return
            }
            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Read-Encryption-Key".asciiBytes(),
                32,
            )
            val cipher: ControlCipher
            val generation: Long
            val previous: Socket?
            synchronized(eventReadLock) {
                val current = synchronized(eventResourcesLock) { eventServer === server && !closed.get() }
                if (!current) return
                // Reset outside eventWriteLock: availability delivery can itself write commands.
                videoPlaybackAvailability.setEventReady(false)
                screenBorrow.setEventReady(false)
                synchronized(eventWriteLock) {
                    if (closed.get()) { safeClose(socket); return }
                    if (eventCipherInstalled) return
                    eventCipherInstalled = true
                    cipher = ControlCipher(readKey, writeKey)
                    previous = eventSocket
                    val opened = commandResults.open()
                    generation = opened.first
                    recordCommandResults(opened.second)
                    eventGeneration = generation
                    eventSocket = socket
                    eventCipher = cipher
                    synchronized(eventResourcesLock) {
                        pendingEventSockets.remove(server)
                        activeEventSockets += socket
                    }
                    sendPendingNightModeLocked()
                }
                safeClose(previous)
                val videoDelivery = videoPlaybackAvailability.setEventReady(true)
                debugLog("airplay video event ready availability=$videoDelivery")
                screenBorrow.setEventReady(true)
                notifyScreenBorrowChanged()
                reapplyClusterContent()
            }
            runEventRead(socket, cipher, generation)
        } catch (error: Exception) {
            if (!closed.get()) {
                Log.e(TAG, "airplay event accept failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
                closeForEventAcceptFailure(server, CarPlayConnectionCloseReason.EVENT_ACCEPT_FAILED)
            }
        } finally {
            safeClose(server)
            safeClose(accepted)
            synchronized(eventResourcesLock) {
                pendingEventSockets.remove(server)
                activeEventSockets.remove(accepted)
                if (eventServer === server) eventServer = null
            }
        }
    }

    private fun closeForEventAcceptFailure(server: ServerSocket, reason: CarPlayConnectionCloseReason) {
        val cleanup = synchronized(eventReadLock) {
            val current = synchronized(eventResourcesLock) { eventServer === server }
            synchronized(eventWriteLock) {
                // A retired listener (or a failed replacement of an already working event
                // connection) must not close the established controller and independent audio.
                if (current && eventSocket == null) prepareClose(reason) else null
            }
        }
        cleanup?.invoke()
    }

    private fun runEventRead(socket: Socket, cipher: ControlCipher, generation: Long) {
        var closeBoundary = CarPlayConnectionCloseReason.EVENT_STOPPED
        try {
            val input = BufferedInputStream(RawTraffic.input("iphone/AirPlaySession/${socket.remoteSocketAddress}/${socket.localPort}/in", socket.getInputStream()))
            val output = BufferedOutputStream(RawTraffic.output("iphone/AirPlaySession/${socket.remoteSocketAddress}/${socket.localPort}/out", socket.getOutputStream()))
            var encrypted = ByteArray(0)
            var plaintext = ByteArray(0)
            val buffer = ByteArray(READ_CHUNK_BYTES)
            // Poll only to retire bounded command records; an idle event channel is healthy.
            socket.soTimeout = 1_000
            while (!closed.get()) {
                recordCommandResults(commandResults.expire(generation))
                val count = try { input.read(buffer) } catch (_: SocketTimeoutException) { continue }
                if (count < 0) {
                    closeBoundary = CarPlayConnectionCloseReason.EVENT_EOF
                    break
                }
                if (!isCurrentEvent(socket, generation)) break
                encrypted += buffer.copyOf(count)
                val decrypted = try {
                    cipher.decrypt(encrypted)
                } catch (error: Exception) {
                    closeBoundary = CarPlayConnectionCloseReason.EVENT_DECRYPT_FAILED
                    Log.e(TAG, "airplay event decrypt failed encrypted=${encrypted.size} type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
                    break
                }
                encrypted = decrypted.rest
                plaintext += decrypted.data
                val parsed = RtspMessage.parseMessages(plaintext)
                plaintext = parsed.rest
                for (message in parsed.messages) {
                    if (!isCurrentEvent(socket, generation)) break
                    synchronized(eventReadLock) {
                        if (!isCurrentEvent(socket, generation)) return@synchronized
                        if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) {
                            recordCommandResults(commandResults.response(generation, message))
                            return@synchronized
                        }
                        debugSensitiveLog(
                            "airplay event rx ${message.method} ${message.path} cseq=${message.headers["cseq"] ?: "-"} body=${message.body.size}",
                            "airplay event rx " + AirPlayControlDiagnostics.request(message.method, message.path, message.body.size),
                        )
                        val reply = try {
                            if (message.method == "POST" && message.path.lowercase().endsWith("/command")) {
                                handleCommand(message)
                            } else RtspMessage.Response(status = 200)
                        } catch (error: Exception) {
                            Log.e(TAG, "airplay event command failed type=" +
                                com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
                            RtspMessage.Response(status = 500)
                        }
                        val response = RtspMessage.buildResponse(message, reply)
                        trace(
                            "airplay event rx headers=${message.headers} " +
                                "bodyHex=${message.body.toHex()}",
                        )
                        trace("airplay event tx wireHex=${response.toHex()}")
                        synchronized(eventWriteLock) {
                            eventWriteDeadline.write(socket) {
                                output.write(cipher.encrypt(response))
                                output.flush()
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            closeBoundary = CarPlayConnectionCloseReason.EVENT_IO_FAILED
            if (!closed.get()) Log.e(TAG, "airplay event read failed type=" + com.shilapi.xcertplay.diagnostics.DiagnosticErrorText.types(error))
        } finally {
            debugLog("airplay event connection closed")
            // The old reader may finish after a replacement SETUP installs another event socket.
            // Claim closure while checking identity; it must never retire its successor.
            val cleanup = synchronized(eventWriteLock) {
                recordCommandResults(commandResults.close(generation))
                if (eventSocket === socket && eventGeneration == generation) {
                    eventSocket = null
                    eventCipher = null
                    prepareClose(closeBoundary)
                } else null
            }
            safeClose(socket)
            cleanup?.invoke()
        }
    }

    private fun isCurrentEvent(socket: Socket, generation: Long): Boolean = synchronized(eventWriteLock) {
        !closed.get() && eventSocket === socket && eventGeneration == generation
    }

    private fun spawnEvent(name: String, body: () -> Unit): Boolean {
        val thread = Thread({
            try { body() } finally {
                synchronized(eventResourcesLock) { eventThreads.remove(Thread.currentThread()) }
            }
        }, name).apply { isDaemon = true }
        synchronized(eventResourcesLock) {
            if (closed.get()) return false
            eventThreads.add(thread)
            thread.start()
        }
        return true
    }

    private data class EventResources(val server: ServerSocket?, val keepAlive: DatagramSocket?,
        val keepAliveThread: Thread?, val workers: List<Thread>, val pending: List<Socket>)

    private data class InitialSetupTransaction(val cseq: String, val path: String, val protocol: String,
        val bodyDigest: ByteArray, val response: RtspMessage.Response)

    private fun invalidSetupState() = RtspMessage.Response(status = 455,
        statusText = "Method Not Valid in This State")

    private companion object {
        const val TAG = "xcertplay-usb"
        const val PLIST_CONTENT_TYPE = "application/x-apple-binary-plist"
        const val PAIRING_CONTENT_TYPE = "application/pairing+tlv8"
        const val OCTET_CONTENT_TYPE = "application/octet-stream"

        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130
        const val STREAM_TYPE_MAIN_BUFFERED_AUDIO = 103
        private val BUFFERED_AUDIO_METHODS = setOf("SETRATE", "SETRATEANCHORTIME", "GETANCHOR", "FLUSHBUFFERED")

        const val MAX_DATA_STREAMS = 32
        const val READ_CHUNK_BYTES = 16 * 1024
        const val ZOOM_DIRECTION_IN = 0
        const val ZOOM_DIRECTION_OUT = 1
        const val EVENT_READY_POLL_MILLIS = 25L
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** The session feature the iPhone proposes for main buffered audio. */
internal const val MAIN_BUFFERED_FEATURE = "mainBuffered"

internal object IPhoneCornerMaskWireLimit {
    const val MAX_PNG_BYTES = 512 * 1024
}

/** The mask may arrive inside the screen stream SETUP entry or in a runtime parameter plist. */
internal fun findIphoneCornerMask(value: Any?, depth: Int = 0): ByteArray? {
    if (depth > 6) return null
    return when (value) {
        is Map<*, *> -> {
            val candidate = value["topLeftCornerMask"] as? ByteArray
            if (candidate != null) candidate
            else value.values.firstNotNullOfOrNull { findIphoneCornerMask(it, depth + 1) }
        }
        is List<*> -> value.firstNotNullOfOrNull { findIphoneCornerMask(it, depth + 1) }
        else -> null
    }
}

/** The features SETUP enables; video in car only when configured and the iPhone [proposed] it. */
internal fun setupEnabledFeatures(config: AirPlayConfig, proposed: List<*>?): List<String> {
    val features = mutableListOf<String>()
    if (config.hevc) features.add("hevc")
    features.add("iAPChannel")
    features.add("viewAreas")
    if (config.cluster != null) features.add("altScreen")
    if (config.main.useIphoneCornerMask && proposed.orEmpty().contains("cornerMasks")) features.add("cornerMasks")
    if (config.videoInCar && proposed.orEmpty().contains(VideoInCar.FEATURE)) features.add(VideoInCar.FEATURE)
    if (config.bufferedAudioOutputEnabled && proposed.orEmpty().contains(MAIN_BUFFERED_FEATURE)) features.add(MAIN_BUFFERED_FEATURE)
    return features
}

/**
 * The stream types a TEARDOWN body closes, or null when it names none (the whole session). Several
 * type-130 streams can be open, the iAP tunnel (streamID 1) and video in car's data streams; tearing
 * down one of the latter must not close the iAP tunnel.
 */
internal fun teardownStreamTypes(body: Any?): List<Int>? {
    val streams = ((body as? Map<*, *>)?.get("streams") as? List<*>) ?: return null
    if (streams.isEmpty()) return null
    return streams.mapNotNull { entry ->
        val stream = entry as? Map<*, *> ?: return@mapNotNull null
        val type = (stream["type"] as? Number)?.toLong()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            ?: return@mapNotNull null
        // A specific data stream ID has its own lifecycle; it must never become group teardown.
        if (type == 130 && stream.containsKey("streamID")) null else type
    }.distinct()
}

internal fun safeClose(closeable: Closeable?) {
    try {
        closeable?.close()
    } catch (_: Exception) {
        // Best-effort close.
    }
}

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun asMap(value: Any?): Map<String, Any?>? {
    val map = value as? Map<*, *> ?: return null
    val result = LinkedHashMap<String, Any?>(map.size)
    for ((key, entry) in map) result[key.toString()] = entry
    return result
}

private fun string(value: Any?): String = value as? String ?: ""

private fun long(value: Any?): Long? = (value as? Number)?.toLong()
