package com.shilapi.xcertplay

import com.shilapi.xcertplay.web.BrowserVideoCapabilities
import com.shilapi.xcertplay.web.BrowserAudioCapabilities
import com.shilapi.xcertplay.web.BrowserViewport
import org.junit.Assert.*
import org.junit.Test

class BrowserCarPlayReadinessTest {
    private var now = 0L
    private val readiness = BrowserCarPlayReadiness { now }
    private val viewport = BrowserViewport(1920, 1080, 960.0, 540.0, 2.0,
        BrowserVideoCapabilities(true, true, 1920, 1080))

    @Test fun requiresLivePageAndSuccessfulDecoderReport() {
        readiness.report(viewport)
        assertNull(readiness.readyViewport())
        readiness.seen("page")
        assertNull(readiness.readyViewport())
        readiness.report(viewport.copy(videoCapabilities = null))
        assertNull(readiness.readyViewport())
        readiness.report(viewport.copy(videoCapabilities = BrowserVideoCapabilities(false, false, 0, 0)))
        assertNull(readiness.readyViewport())
        readiness.report(viewport)
        assertEquals(viewport, readiness.readyViewport())
    }

    @Test fun statusSeparatesAuthenticatedConnectionAndVideoCapability() {
        assertEquals(BrowserCarPlayReadiness.State.DISCONNECTED, readiness.state())
        readiness.seen("page")
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.state())
        readiness.report(viewport.copy(videoCapabilities = null))
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.state())
        readiness.report(viewport.copy(videoCapabilities = BrowserVideoCapabilities(false, false, 0, 0)))
        assertEquals(BrowserCarPlayReadiness.State.UNSUPPORTED, readiness.state())
        assertNull(readiness.readyViewport())
        readiness.report(viewport)
        assertEquals(BrowserCarPlayReadiness.State.READY, readiness.state())
        assertEquals(viewport, readiness.readyViewport())
        now = BrowserCarPlayReadiness.TIMEOUT_MILLIS
        assertEquals(BrowserCarPlayReadiness.State.DISCONNECTED, readiness.state())
        readiness.seen("page")
        assertEquals(BrowserCarPlayReadiness.State.READY, readiness.state())
        readiness.seen("replacement")
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.state())
        readiness.gone("page")
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.state())
        now += BrowserCarPlayReadiness.TIMEOUT_MILLIS
        assertEquals(BrowserCarPlayReadiness.State.DISCONNECTED, readiness.state())
        assertNull(readiness.readyViewport())
    }

    @Test fun heartbeatExpiryAndByeBlockFurtherAttempts() {
        readiness.seen("page")
        readiness.report(viewport)
        now = BrowserCarPlayReadiness.TIMEOUT_MILLIS
        assertNull(readiness.readyViewport())
        readiness.seen("page")
        assertEquals(viewport, readiness.readyViewport())
        readiness.gone("other-page")
        assertEquals(viewport, readiness.readyViewport())
        readiness.gone("page")
        assertNull(readiness.readyViewport())
    }

    @Test fun replacementAndServerRestartRequireNewCapabilities() {
        readiness.seen("old")
        readiness.report(viewport)
        readiness.seen("new")
        assertNull(readiness.readyViewport())
        readiness.report(viewport)
        assertEquals(viewport, readiness.readyViewport())
        readiness.clear()
        readiness.seen("new")
        assertNull(readiness.readyViewport())
    }

    @Test fun audioOnlyCapabilitiesRequireAFreshAuthenticatedPageButNoVideoDecoder() {
        val audioOnly = viewport.copy(videoCapabilities = BrowserVideoCapabilities(false, false, 0, 0),
            audioCapabilities = BrowserAudioCapabilities(1L shl 25))
        readiness.report(audioOnly)
        assertNull(readiness.liveViewport())
        readiness.seen("audio-page")
        assertNull(readiness.liveViewport())
        readiness.report(audioOnly)
        assertEquals(audioOnly, readiness.liveViewport())
        assertNull(readiness.readyViewport())
        now = BrowserCarPlayReadiness.TIMEOUT_MILLIS - 1
        assertEquals(audioOnly, readiness.liveViewport())
        now++
        assertNull(readiness.liveViewport())
        readiness.seen("audio-page")
        assertEquals(audioOnly, readiness.liveViewport())
        readiness.gone("audio-page")
        assertNull(readiness.liveViewport())
    }

    @Test fun mirrorCodecWarningUsesOnlyFreshReportsOfBothMissingCodecs() {
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.seen("page")
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.snapshot().state)
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.report(viewport.copy(videoCapabilities = BrowserVideoCapabilities(false, false, 0, 0)))
        assertTrue(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.report(viewport.copy(videoCapabilities = BrowserVideoCapabilities(true, false, 0, 0)))
        assertEquals(BrowserCarPlayReadiness.State.UNSUPPORTED, readiness.snapshot().state)
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.report(viewport)
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.report(viewport.copy(videoCapabilities = BrowserVideoCapabilities(false, false, 0, 0)))
        now = BrowserCarPlayReadiness.TIMEOUT_MILLIS
        assertEquals(BrowserCarPlayReadiness.State.DISCONNECTED, readiness.snapshot().state)
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
        readiness.seen("replacement")
        assertEquals(BrowserCarPlayReadiness.State.PROBING, readiness.snapshot().state)
        assertFalse(readiness.snapshot().airPlayMirrorCodecsUnsupported)
    }

}
