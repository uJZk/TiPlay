// SPDX-License-Identifier: AGPL-3.0-only
// UI copy and visual language adapted from DiAuto. See docs/Third-party-notices.md.
package com.shilapi.xcertplay

import android.Manifest
import android.app.AlertDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.view.Window
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.doOnLayout
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.CarPlayDisplayScale
import com.shilapi.xcertplay.airplay.ClusterSpeedometerOverlay
import com.shilapi.xcertplay.airplay.ClusterTurnCardOverlay
import com.shilapi.xcertplay.backup.SettingsBackupCodec
import com.shilapi.xcertplay.backup.SettingsBackupEndpoint
import com.shilapi.xcertplay.backup.SettingsBackupServer
import com.shilapi.xcertplay.backup.SettingsQrCode
import com.shilapi.xcertplay.compat.closeCompat
import com.shilapi.xcertplay.hud.BydAdbAccess
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.BydFieldSource
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.hud.BydVehicleCapabilities
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import com.shilapi.xcertplay.hud.BydVehicleField
import com.shilapi.xcertplay.hud.BydVehicleFieldStore
import com.shilapi.xcertplay.hud.BydVehicleProbeOutcome
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.media.AmbientColorMode
import com.shilapi.xcertplay.media.AmbientColorSpeed
import com.shilapi.xcertplay.media.AmbientIdleBehavior
import com.shilapi.xcertplay.media.AmbientMusicController
import com.shilapi.xcertplay.media.AmbientColorSource
import com.shilapi.xcertplay.media.AmbientMusicSettings
import com.shilapi.xcertplay.media.MtkDecoderTuning
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.network.CarHotspotTethering
import com.shilapi.xcertplay.network.WifiP2pChannels
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.settings.SettingsTheme
import com.shilapi.xcertplay.settings.SettingsWidgets
import com.shilapi.xcertplay.setup.DiLinkGeneration
import com.shilapi.xcertplay.setup.SetupGuide
import com.shilapi.xcertplay.transport.EvChargingConnectors
import com.shilapi.xcertplay.update.BackgroundUpdateScheduler
import com.shilapi.xcertplay.update.InternetNetworkSelector
import com.shilapi.xcertplay.update.UpdateApkExport
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateCatalog
import com.shilapi.xcertplay.update.UpdateChecksums
import com.shilapi.xcertplay.update.UpdateClient
import com.shilapi.xcertplay.update.UpdateRelease
import com.shilapi.xcertplay.update.UpdateCheck
import com.shilapi.xcertplay.update.UpdateCheckResult
import com.shilapi.xcertplay.update.UpdateCheckOutcome
import com.shilapi.xcertplay.update.UpdateChannel
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal enum class SettingsCategory {
    OVERVIEW, CONNECTION, DISPLAY, AUDIO, NAVIGATION, VEHICLE, LANGUAGE, DIAGNOSTICS, ADVANCED, ABOUT,
}

/** A settings card. Every entry needs one category in [SettingsInformationArchitecture]; see AGENTS.md. */
internal enum class SettingsSection {
    CARPLAY_CONTROLS,
    WHEEL_KEYS,
    CONNECTION_SETUP,
    TESLA_BROWSER,
    DIAGNOSTICS,
    AUTOMATIC_CONNECTION,
    USB_CONNECTION,
    BYD_ADB,
    DISPLAY_AND_PERFORMANCE,
    EXPERIMENTAL_DISPLAY,
    ADVANCED_MEDIA,
    AMBIENT_LIGHTING,
    CAR_BUTTON,
    AUDIO_ROUTING,
    NAVIGATION_WHEEL,
    LOCATION,
    CLUSTER_MAP,
    BYD_NAVIGATION,
    PERMISSIONS_AND_HELP,
    LANGUAGE,
}

internal object SettingsInformationArchitecture {
    val sectionsByCategory: Map<SettingsCategory, Set<SettingsSection>> = mapOf(
        SettingsCategory.OVERVIEW to emptySet(),
        SettingsCategory.LANGUAGE to setOf(SettingsSection.LANGUAGE),
        SettingsCategory.ABOUT to emptySet(),
        SettingsCategory.CONNECTION to setOf(
            SettingsSection.CONNECTION_SETUP,
            SettingsSection.TESLA_BROWSER,
            SettingsSection.AUTOMATIC_CONNECTION,
            SettingsSection.USB_CONNECTION,
            SettingsSection.BYD_ADB,
            SettingsSection.PERMISSIONS_AND_HELP,
        ),
        SettingsCategory.DISPLAY to setOf(SettingsSection.DISPLAY_AND_PERFORMANCE),
        SettingsCategory.AUDIO to setOf(SettingsSection.AUDIO_ROUTING),
        SettingsCategory.NAVIGATION to setOf(SettingsSection.LOCATION, SettingsSection.BYD_NAVIGATION),
        SettingsCategory.VEHICLE to setOf(
            SettingsSection.CARPLAY_CONTROLS,
            SettingsSection.WHEEL_KEYS,
            SettingsSection.CAR_BUTTON,
        ),
        SettingsCategory.DIAGNOSTICS to setOf(SettingsSection.DIAGNOSTICS),
        SettingsCategory.ADVANCED to setOf(
            SettingsSection.CLUSTER_MAP,
            SettingsSection.EXPERIMENTAL_DISPLAY,
            SettingsSection.ADVANCED_MEDIA,
            SettingsSection.NAVIGATION_WHEEL,
            SettingsSection.AMBIENT_LIGHTING,
        ),
    )

    /** Cards for BYD head-unit hardware; the phone + browser run mode hides them. */
    val headUnitOnlySections: Set<SettingsSection> = setOf(
        SettingsSection.WHEEL_KEYS,
        SettingsSection.BYD_ADB,
        SettingsSection.CLUSTER_MAP,
        SettingsSection.BYD_NAVIGATION,
    )
}

/** DiAuto's visual language, with a connection flow for an independent CarPlay receiver. */
class DiPlayActivity : ComponentActivity(), AppAppearanceOwner {
    private val handler = Handler(Looper.getMainLooper())
    private var appNight = true
    override val currentAppNight: Boolean get() = appNight
    private var palette = DiPlayPalette.DARK
    private var appearanceObserverRemoval: (() -> Unit)? = null
    private var appearanceUpdatesResumed = false
    private var appearanceRenderPending = false
    private var appearanceButtonFocusPending = false
    private var windowLearning: WindowKeyLearning? = null
    private val windowLearningPresses = WheelKeyPresses()
    private val endWindowLearning = Runnable { cancelKeyLearning() }
    private var page = "home"
    internal var ambientSupportCheck: (Context) -> java.util.concurrent.CompletableFuture<Boolean> = AmbientMusicController::checkSupport
    private var settingsCategory = SettingsCategory.OVERVIEW
    private var connectionSettingsReturnCategory: SettingsCategory? = null
    private var setupStep = SetupGuide.STEP_CAR
    private var setupFromSettings = false
    private var settingsSectionFilter: Set<SettingsSection>? = null
    private var hostSettingsPage = false
    private var logDialog: DiagnosticLogDialog? = null
    private var capturePromptShown = false
    private var browserAdvancedPage: BrowserAdvancedPage? = null
    private var clusterSafeAreaDialog: Dialog? = null
    private var clusterContentRequestVersion = 0L
    private var pendingCarHotspotSetup = false
    private var hotspotJoinControls: HotspotJoinControls? = null
    private var setupError: String? = null
    private var status: TextView? = null
    private var homeCardTitle: TextView? = null
    private var homeConnectionHint: TextView? = null
    private var connectButton: Button? = null
    private var disconnectButton: Button? = null
    private var lastRunning: Boolean? = null
    private var pendingWireless = false
    private var bluetoothSettingsVisited = false
    private var initialLaunch = true
    private var notificationTransport = true
    private var exportInProgress = false
    private var usbPermissionOperation: UsbPermissionSetup.Operation? = null
    private var usbPermissionDialog: AlertDialog? = null
    internal var usbPermissionOperationFactory: (Context) -> UsbPermissionSetup.Operation = {
        UsbPermissionSetup.Operation(it.applicationContext)
    }
    internal var selectedMtkDecoderName: (String) -> String? = MtkDecoderTuning::selectedDecoderName
    private var navigationStreamType = 14
    private var testToneTrack: AudioTrack? = null
    private var toneStop: Runnable? = null
    private var exportButton: Button? = null
    private var rootScroll: ScrollView? = null
    private var settingsRailScroll: ScrollView? = null
    private var reconnectBar: View? = null
    private var readinessCard: LinearLayout? = null
    private var searchIndexSink: MutableList<String>? = null
    private var settingsSearchBox: EditText? = null
    private var settingsSearchPopup: PopupWindow? = null
    private var settingsSearchIndex: List<SettingsSearchResult>? = null
    private var settingsSearchQuery = ""
    private var settingsSearchExpanded = false
    private var settingsSearchIndexing = false
    private var settingsSearchRestoreFocus = false
    private var renderedReadiness: SettingsReadiness? = null
    private var renderedPage: String? = null
    private var renderedSettingsCategory: SettingsCategory? = null
    private var pendingScrollY: Int? = null
    private var pendingRailScrollY: Int? = null
    private var pendingRailFocus = false
    private var bydVehicleAdvancedExpanded = false
    private var adbAccessState: BydAdbAccess.State? = null
    private var adbCheckInProgress = false
    private var adbCheckMayAsk = false
    private var adbCheckFailed = false
    private var vehicleProbeAuthorizationInProgress = false
    private var vehicleProbeInProgress = false
    private var vehicleProbeOutcome: BydVehicleProbeOutcome? = null
    private var adbCheckGeneration = 0
    private var adbStatus: TextView? = null
    private var availableUpdate: UpdateRelease? = null
    private var updateSubscription: AutoCloseable? = null
    private var updateRowHost: FrameLayout? = null
    private var aboutDownloadProgress: A2uiDownloadProgressView? = null
    internal var postAboutProgressSync: (View, Runnable) -> Unit = { view, task -> view.post(task) }
    private class DownloadProgressOwner(
        val generation: Int,
        val channel: UpdateAvailability.ChannelSnapshot,
        val release: UpdateRelease,
        val installedVersion: String,
        val attempt: com.shilapi.xcertplay.update.UpdateDownloadAttempt.Token,
    ) {
        override fun toString() = "Download progress owner (redacted)"
    }
    private var downloadProgressOwner: DownloadProgressOwner? = null
    private var updateStatusControl: A2uiUpdateStatusView? = null
    private var updateCheckFeedbackControl: A2uiUpdateFeedbackView? = null
    private var updateChannelFeedbackControl: A2uiUpdateFeedbackView? = null
    private var updateChannelStatusControl: A2uiUpdateStatusView? = null
    private var aboutCheckGeneration: Int? = null
    private var aboutCheckTrigger: UpdateCheckTrigger? = null
    private var aboutCheckVisit: Long? = null
    private var aboutCheckSnapshot: UpdateAvailability.ChannelSnapshot? = null
    private var displayedChannelChecking = false
    private var aboutChannelFeedbackHost: FrameLayout? = null
    private var displayedChannelFeedback: CheckFeedback? = null
    private var aboutStableManualFeedbackHost: FrameLayout? = null
    private var displayedStableManualFeedback: CheckFeedback? = null
    private var aboutUpdateHints: A2uiPageHintsView? = null
    private var aboutVisitActive = false
    private var aboutVisitEpoch = 0L
    private enum class UpdateCheckTrigger { BUTTON, CHANNEL }
    private data class CheckFeedback(
        val generation: Int,
        val channel: UpdateAvailability.ChannelSnapshot,
        val trigger: UpdateCheckTrigger,
        val owner: UpdateAvailability.RequestSnapshot,
        val visit: Long,
        val kind: UpdateCheckFeedback,
        val release: UpdateRelease? = null,
    )
    private var updateCheckFeedback: CheckFeedback? = null
    private var updateChannelControl: A2uiUpdateChannelView? = null
    private var updateChannelSnapshot: UpdateAvailability.ChannelSnapshot? = null
    // Updated synchronously at Activity lifecycle callbacks before processing old dialog events.
    private var updateChannelHostResumed = false
    private var updateCheckControl: A2uiUpdateCheckActionView? = null
    internal var aboutViewportCheckReadyGate: ((() -> Unit) -> Unit) = { it() }
    internal var aboutViewportHintReadyGate: ((() -> Unit) -> Unit) = { it() }
    internal var aboutViewportRevealCount = 0
        private set
    private var aboutViewportTicket: AboutViewportTicket? = null
    private var aboutViewportInputSerial = 0L
    private var aboutViewportTouchActive = false
    private var aboutCheckFeedbackLease: AboutCheckFeedbackLease? = null
    /** A check click may reveal its own later failure only while this exact viewport is untouched. */
    private inner class AboutCheckFeedbackLease(
        val control: A2uiUpdateCheckActionView,
        val scroll: android.widget.ScrollView,
        val serial: Long,
        val x: Int,
        val y: Int,
        val windowToken: android.os.IBinder,
        val focus: View?,
        val checkFocused: Boolean,
    ) {
        var posted = false
        val observer = scroll.viewTreeObserver
        var preDraw: android.view.ViewTreeObserver.OnPreDrawListener? = null
        var preDrawExpiry: Runnable? = null
        var clickExpiry: Runnable? = null
        val focusListener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
            if (aboutCheckFeedbackLease === this && next !== focus) clearAboutCheckFeedbackLease()
        }
        fun close() {
            preDrawExpiry?.let(scroll::removeCallbacks)
            preDrawExpiry = null
            clickExpiry?.let(scroll::removeCallbacks)
            clickExpiry = null
            if (observer.isAlive) {
                observer.removeOnGlobalFocusChangeListener(focusListener)
                preDraw?.let(observer::removeOnPreDrawListener)
            }
            preDraw = null
        }
    }

    private fun clearAboutCheckFeedbackLease() {
        val old = aboutCheckFeedbackLease
        aboutCheckFeedbackLease = null
        old?.close()
    }

    private fun cancelAboutViewport() { aboutViewportTicket?.close() }
    private fun onAboutViewportScroll(scroll: android.widget.ScrollView) {
        // ScrollView reports position changes synchronously, including A → B → A.
        // A callback from a retired page must not cancel a newer page's ticket.
        if (aboutViewportTicket?.scroll === scroll || aboutCheckFeedbackLease?.scroll === scroll) onAboutViewportInput()
    }
    private fun onAboutViewportInput() {
        aboutViewportInputSerial++
        clearAboutCheckFeedbackLease()
        cancelAboutViewport()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { aboutViewportTouchActive = true; onAboutViewportInput() }
            android.view.MotionEvent.ACTION_MOVE, android.view.MotionEvent.ACTION_POINTER_DOWN -> onAboutViewportInput()
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                onAboutViewportInput(); aboutViewportTouchActive = false
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_SCROLL) onAboutViewportInput()
        return super.dispatchGenericMotionEvent(event)
    }

    private fun aboutViewportCheckLayout(control: A2uiUpdateCheckActionView,
        snapshot: A2uiUpdateCheckActionView.StableSnapshot) {
        val ticket = aboutViewportTicket ?: return
        if (ticket.control !== control) return
        aboutViewportCheckReadyGate {
            if (aboutViewportTicket === ticket) {
                ticket.checkReady = snapshot
                ticket.scroll.invalidate()
            }
        }
    }

    private fun aboutViewportHintLayout(hints: A2uiPageHintsView, revision: Long) {
        val ticket = aboutViewportTicket ?: return
        if (ticket.hints !== hints) return
        aboutViewportHintReadyGate {
            if (aboutViewportTicket === ticket) {
                ticket.hintReady = revision
                ticket.scroll.invalidate()
            }
        }
    }

    private fun isAboutDescendant(parent: View, child: View?): Boolean = child != null &&
        generateSequence(child) { it.parent as? View }.any { it === parent }

    /** Android's global visible rectangle is in root coordinates, not screen coordinates. */
    private fun visibleBoundsInActivityWindow(view: View): android.graphics.RectF? {
        val decor = window.decorView
        val root = view.rootView
        val token = decor.windowToken ?: return null
        if (root !== decor.rootView || view.windowToken != token || root.windowToken != token) return null
        val visible = android.graphics.Rect()
        if (!view.getGlobalVisibleRect(visible)) return null
        val rootInWindow = IntArray(2)
        root.getLocationInWindow(rootInWindow)
        visible.offset(rootInWindow[0], rootInWindow[1])
        return android.graphics.RectF(visible)
    }

    private fun aboutViewportRect(scroll: android.widget.ScrollView): android.graphics.RectF? {
        if (!scroll.isAttachedToWindow || !scroll.isShown) return null
        val bounds = visibleBoundsInActivityWindow(scroll) ?: return null
        val inWindow = IntArray(2)
        scroll.getLocationInWindow(inWindow)
        val padded = android.graphics.RectF((inWindow[0] + scroll.paddingLeft).toFloat(),
            (inWindow[1] + scroll.paddingTop).toFloat(), (inWindow[0] + scroll.width - scroll.paddingRight).toFloat(),
            (inWindow[1] + scroll.height - scroll.paddingBottom).toFloat())
        return bounds.takeIf { it.intersect(padded) && it.width() > 0f && it.height() > 0f }
    }

    private fun containsRect(outer: android.graphics.RectF, inner: android.graphics.RectF): Boolean =
        inner.width() > 0f && inner.height() > 0f && inner.left >= outer.left && inner.top >= outer.top &&
            inner.right <= outer.right && inner.bottom <= outer.bottom

    private fun captureAboutCheckFeedbackViewport(control: A2uiUpdateCheckActionView, value: Any): Any? {
        clearAboutCheckFeedbackLease()
        val old = value as? StableAboutOwner ?: return null
        val next = control.stableOwner() as? StableAboutOwner ?: return null
        if (updateCheckControl !== control || !sameStableSession(old, next) || !hasWindowFocus() ||
            aboutViewportTouchActive || !control.view.isAttachedToWindow || !control.view.isShown) return null
        val scroll = generateSequence(control.view.parent as? View) { it.parent as? View }
            .filterIsInstance<android.widget.ScrollView>().firstOrNull() ?: return null
        val windowToken = control.view.windowToken ?: return null
        if (scroll.windowToken != windowToken || window.decorView.windowToken != windowToken) return null
        val button = control.stableButtonBounds()?.second ?: return null
        val viewport = aboutViewportRect(scroll) ?: return null
        val visibleButton = android.graphics.RectF(button)
        if (!visibleButton.intersect(viewport) || visibleButton.width() <= 0f || visibleButton.height() <= 0f ||
            !aboutViewportUnclipped(control, scroll, button)) return null
        val lease = AboutCheckFeedbackLease(control, scroll, aboutViewportInputSerial, scroll.scrollX,
            scroll.scrollY, windowToken, currentFocus, control.hasFocus())
        if (!lease.observer.isAlive) return null
        lease.observer.addOnGlobalFocusChangeListener(lease.focusListener)
        aboutCheckFeedbackLease = lease
        // A very late SDK result can still render its error, but must not move an
        // otherwise idle page indefinitely after the original click.
        val expiry = Runnable { if (aboutCheckFeedbackLease === lease) clearAboutCheckFeedbackLease() }
        lease.clickExpiry = expiry
        if (!scroll.postDelayed(expiry, 30_000L)) { clearAboutCheckFeedbackLease(); return null }
        return lease
    }

    private fun revealAboutCheckFeedback(control: A2uiUpdateCheckActionView, receipt: Any, value: Any) {
        val lease = value as? AboutCheckFeedbackLease ?: return
        if (aboutCheckFeedbackLease !== lease || lease.control !== control || lease.posted) return
        lease.posted = true
        // Wait until the newly inserted feedback and its ScrollView have both been laid out.
        fun attempt() {
            try {
                if (aboutCheckFeedbackLease !== lease || updateCheckControl !== control ||
                    aboutViewportInputSerial != lease.serial || aboutViewportTouchActive || !hasWindowFocus() ||
                    page != "about" || !aboutVisitActive || !updateChannelHostResumed || aboutChannelDialogOpen ||
                    isFinishing || isDestroyed || currentFocus !== lease.focus || control.hasFocus() != lease.checkFocused ||
                    !lease.scroll.isAttachedToWindow || !lease.scroll.isShown ||
                !isAboutDescendant(lease.scroll, control.view) ||
                    lease.scroll.scrollX != lease.x || lease.scroll.scrollY != lease.y ||
                    !control.view.isAttachedToWindow || !control.view.isShown ||
                    control.view.windowToken != lease.windowToken || lease.scroll.windowToken != lease.windowToken ||
                    window.decorView.windowToken != lease.windowToken) return
                val error = control.stableCheckFailureBounds(receipt) ?: return
                val measured = control.stableButtonBounds() ?: return
                val button = measured.second
                val viewport = aboutViewportRect(lease.scroll) ?: return
                val both = android.graphics.RectF(button).apply { union(error) }
                // Prefer keeping trigger and message together; on very small viewports
                // show the message itself so that it is not left entirely off screen.
                val target = if (both.height() <= viewport.height()) both else android.graphics.RectF(error)
                if (target.height() > viewport.height()) target.bottom = target.top + viewport.height()
                if (target.width() > viewport.width() ||
                    target.left < viewport.left || target.right > viewport.right ||
                    !aboutViewportUnclipped(control, lease.scroll, target)) return
                val delta = when {
                    target.top < viewport.top -> kotlin.math.floor(target.top - viewport.top).toInt()
                    target.bottom > viewport.bottom -> kotlin.math.ceil(target.bottom - viewport.bottom).toInt()
                    else -> 0
                }
                val child = lease.scroll.getChildAt(0) ?: return
                val maxScroll = (child.bottom - lease.scroll.height + lease.scroll.paddingBottom).coerceAtLeast(0)
                if (delta == 0 || lease.scroll.scrollY + delta !in 0..maxScroll) return
                // Retire first: a synchronous scroll callback must never reuse this click.
                clearAboutCheckFeedbackLease()
                lease.scroll.scrollBy(0, delta)
            } finally {
                if (aboutCheckFeedbackLease === lease) clearAboutCheckFeedbackLease()
            }
        }
        if (!lease.observer.isAlive) { clearAboutCheckFeedbackLease(); return }
        val listener = android.view.ViewTreeObserver.OnPreDrawListener { attempt(); true }
        lease.preDraw = listener
        lease.observer.addOnPreDrawListener(listener)
        val expiry = Runnable { if (aboutCheckFeedbackLease === lease) clearAboutCheckFeedbackLease() }
        lease.preDrawExpiry = expiry
        lease.scroll.postDelayed(expiry, 1_000L)
        lease.scroll.invalidate()
    }

    private fun aboutViewportUnclipped(control: A2uiUpdateCheckActionView,
        scroll: android.widget.ScrollView, button: android.graphics.RectF): Boolean {
        var child: View = control.composeView
        while (child !== scroll) {
            val parent = child.parent as? android.view.ViewGroup ?: return false
            if (parent !== scroll && parent.clipChildren) {
                val location = IntArray(2)
                parent.getLocationInWindow(location)
                val left = location[0] + if (parent.clipToPadding) parent.paddingLeft else 0
                val top = location[1] + if (parent.clipToPadding) parent.paddingTop else 0
                val right = location[0] + parent.width - if (parent.clipToPadding) parent.paddingRight else 0
                val bottom = location[1] + parent.height - if (parent.clipToPadding) parent.paddingBottom else 0
                if (!containsRect(android.graphics.RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()), button)) return false
            }
            child = parent
        }
        return true
    }

    private fun captureAboutViewport(): AboutViewportTicket? {
        cancelAboutViewport()
        if (aboutViewportTouchActive || !hasWindowFocus() || !updateChannelHostResumed || aboutChannelDialogOpen) return null
        val control = updateCheckControl ?: return null
        val hints = aboutUpdateHints ?: return null
        if (!control.isStableMode() || !control.hasFocus() || !control.composeView.hasFocus() ||
            !isAboutDescendant(control.composeView, currentFocus)) return null
        val scroll = generateSequence(control.view.parent as? View) { it.parent as? View }
            .filterIsInstance<android.widget.ScrollView>().firstOrNull() ?: return null
        val button = control.stableButtonBounds()?.second ?: return null
        val viewport = aboutViewportRect(scroll) ?: return null
        if (!containsRect(viewport, button) || !aboutViewportUnclipped(control, scroll, button)) return null
        val visible = visibleBoundsInActivityWindow(control.composeView) ?: return null
        if (!containsRect(visible, button)) return null
        return AboutViewportTicket(control, hints, scroll, aboutViewportInputSerial).also {
            aboutViewportTicket = it
            it.install()
        }
    }

    private inner class AboutViewportTicket(
        val control: A2uiUpdateCheckActionView,
        val hints: A2uiPageHintsView,
        val scroll: android.widget.ScrollView,
        val inputSerial: Long,
    ) {
        var expected: A2uiUpdateCheckActionView.StableSnapshot? = null
        var expectedHint = -1L
        var checkReady: A2uiUpdateCheckActionView.StableSnapshot? = null
        var hintReady = -1L
        private val capturedScrollX = scroll.scrollX
        private val capturedScrollY = scroll.scrollY
        private fun scrollPositionUnchanged(): Boolean =
            scroll.scrollX == capturedScrollX && scroll.scrollY == capturedScrollY
        private val observer = scroll.viewTreeObserver
        private val expire = Runnable { close() }
        private val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { close() }
        }
        private val scrollListener = android.view.ViewTreeObserver.OnScrollChangedListener {
            if (aboutViewportTicket === this) onAboutViewportInput()
        }
        private val focusListener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, new ->
            if (aboutViewportTicket === this && !isAboutDescendant(control.composeView, new)) onAboutViewportInput()
        }
        private val preDraw = android.view.ViewTreeObserver.OnPreDrawListener {
            val wanted = expected
            if (wanted != null && checkReady == wanted && hintReady == expectedHint && hints.isLayoutReady(expectedHint)) {
                attempt(wanted)
            }
            true
        }

        fun install() {
            observer.addOnPreDrawListener(preDraw)
            scroll.addOnAttachStateChangeListener(attachListener)
            observer.addOnScrollChangedListener(scrollListener)
            observer.addOnGlobalFocusChangeListener(focusListener)
            scroll.postDelayed(expire, 1_000L)
        }

        fun bind(snapshot: A2uiUpdateCheckActionView.StableSnapshot) {
            expected = snapshot
            expectedHint = hints.currentRevision()
            if (hints.isLayoutReady(expectedHint)) aboutViewportHintLayout(hints, expectedHint)
            scroll.invalidate()
        }

        private fun current(snapshot: A2uiUpdateCheckActionView.StableSnapshot): Boolean =
            aboutViewportTicket === this && aboutViewportInputSerial == inputSerial && !aboutViewportTouchActive &&
                scrollPositionUnchanged() && updateCheckControl === control && aboutUpdateHints === hints && control.view.isAttachedToWindow &&
                control.view.isShown && scroll.isAttachedToWindow && scroll.isShown && control.hasFocus() &&
                control.composeView.hasFocus() && isAboutDescendant(control.composeView, currentFocus) &&
                stableAboutCurrent(snapshot.owner)

        private fun attempt(snapshot: A2uiUpdateCheckActionView.StableSnapshot) {
            if (!current(snapshot)) { close(); return }
            val measured = control.stableButtonBounds() ?: return
            if (measured.first != snapshot) return
            val button = measured.second
            val viewport = aboutViewportRect(scroll) ?: run { close(); return }
            if (!aboutViewportUnclipped(control, scroll, button) || button.width() > viewport.width() ||
                button.height() > viewport.height() || button.left < viewport.left || button.right > viewport.right) { close(); return }
            val delta = when {
                button.top < viewport.top -> kotlin.math.floor(button.top - viewport.top).toInt()
                button.bottom > viewport.bottom -> kotlin.math.ceil(button.bottom - viewport.bottom).toInt()
                else -> 0
            }
            if (delta == 0) { close(); return }
            val child = scroll.getChildAt(0) ?: run { close(); return }
            val maxScroll = (child.bottom - scroll.height + scroll.paddingBottom).coerceAtLeast(0)
            if (scroll.scrollY + delta !in 0..maxScroll) { close(); return }
            // Retire before the synchronous public API; no callback can repeat it.
            close()
            if (aboutViewportInputSerial != inputSerial || aboutViewportTouchActive || !scrollPositionUnchanged() ||
                updateCheckControl !== control ||
                aboutUpdateHints !== hints || !hints.isLayoutReady(expectedHint) || !scroll.isAttachedToWindow || !scroll.isShown ||
                !control.view.isAttachedToWindow || !control.view.isShown || !control.hasFocus() ||
                !control.composeView.hasFocus() || !isAboutDescendant(control.composeView, currentFocus) || !hasWindowFocus() ||
                !stableAboutCurrent(snapshot.owner)) return
            aboutViewportRevealCount++
            scroll.scrollBy(0, delta)
        }

        fun close() {
            if (aboutViewportTicket === this) aboutViewportTicket = null
            scroll.removeCallbacks(expire)
            scroll.removeOnAttachStateChangeListener(attachListener)
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(preDraw)
                observer.removeOnScrollChangedListener(scrollListener)
                observer.removeOnGlobalFocusChangeListener(focusListener)
            }
        }
    }
    private var stableAboutFocusEpoch = 0L
    private data class StableAboutOwner(
        val visit: Long,
        val generation: Int,
        val focusEpoch: Long,
        val stage: UpdateStage,
        val cache: UpdateAvailability.RenderSnapshot,
    )

    private fun stableAboutSnapshot(): A2uiUpdateCheckActionView.StableSnapshot {
        val cache = UpdateAvailability.renderSnapshot(applicationContext, version())
        val previousFailure = aboutDownloadFailure
        val failure = previousFailure?.takeIf {
            page == "about" && aboutVisitActive && AirPlayPersistence.isPhoneBrowserMode(this) &&
                updateStage == UpdateStage.AVAILABLE && it.visit == aboutVisitEpoch &&
                it.generation == updateGeneration && it.request == cache.request &&
                it.release == cache.release && it.release == updateRelease && it.installedVersion == version() &&
                updateDownloadAttempt === it.attempt &&
                (it.attempt == null || com.shilapi.xcertplay.update.UpdateDownloadAttempt.isCurrent(it.attempt))
        }
        if (previousFailure != null && failure == null) {
            aboutDownloadFailure = null
        }
        return A2uiUpdateCheckActionView.StableSnapshot(
            StableAboutOwner(aboutVisitEpoch, updateGeneration, stableAboutFocusEpoch, updateStage, cache),
            updateStage == UpdateStage.AVAILABLE,
            failure?.let { getString(it.reason) },
        )
    }

    private fun stableAboutCurrent(value: Any): Boolean {
        val owner = value as? StableAboutOwner ?: return false
        return page == "about" && aboutVisitActive && updateChannelHostResumed && hasWindowFocus() &&
            !aboutChannelDialogOpen && !isFinishing && !isDestroyed &&
            AirPlayPersistence.isPhoneBrowserMode(this) && updateStage in setOf(UpdateStage.IDLE, UpdateStage.AVAILABLE) &&
            owner.visit == aboutVisitEpoch && owner.generation == updateGeneration &&
            owner.focusEpoch == stableAboutFocusEpoch && owner.stage == updateStage &&
            owner.cache == UpdateAvailability.renderSnapshot(applicationContext, version()) &&
            (if (updateStage == UpdateStage.AVAILABLE) owner.cache.release == updateRelease && updateRelease != null
                else owner.cache.release == null)
    }

    // Identity excludes the changing cached release but includes the complete channel epoch.
    private fun sameStableSession(old: StableAboutOwner, next: StableAboutOwner): Boolean =
        page == "about" && aboutVisitActive && updateChannelHostResumed && hasWindowFocus() &&
            !aboutChannelDialogOpen && !isFinishing && !isDestroyed &&
            AirPlayPersistence.isPhoneBrowserMode(this) &&
            old.visit == aboutVisitEpoch && next.visit == old.visit &&
            old.generation == updateGeneration && next.generation == old.generation &&
            old.focusEpoch == stableAboutFocusEpoch && next.focusEpoch == old.focusEpoch &&
            old.cache.request.channel == next.cache.request.channel

    private fun staleStableRoleFails(name: String, previous: Any, current: Any): Boolean {
        val old = previous as? StableAboutOwner ?: return false
        val next = current as? StableAboutOwner ?: return false
        if (!sameStableSession(old, next) || old.cache == next.cache) return false
        return name == "check_update" || name == "download_update" && next.cache.release == null
    }

    internal var afterStableCheckReconcile: () -> Unit = {}

    private fun staleStableAction(control: A2uiUpdateCheckActionView, name: String,
        value: Any, receipt: Any?, mayRebase: Boolean): A2uiUpdateCheckActionView.StableSnapshot? {
        val old = value as? StableAboutOwner ?: return null
        val binding = control.stableBindingToken()
        if (updateCheckControl !== control || !control.isLiveBinding(binding)) return null
        if (receipt != null && !control.isPending(name, receipt)) return null
        refreshCachedUpdate()
        if (mayRebase && name == "check_update") afterStableCheckReconcile()
        if (updateCheckControl !== control || !control.isLiveBinding(binding)) return null
        // Reconciliation may already have retired this receipt or a nested click may
        // have replaced it. Neither case may be overwritten by this old callback.
        if (receipt != null && !control.isPending(name, receipt)) return null
        val next = stableAboutSnapshot()
        val nextOwner = next.owner as StableAboutOwner
        if (!sameStableSession(old, nextOwner)) return null
        if (mayRebase && name == "check_update" && stableAboutCurrent(nextOwner) &&
            control.stableOwner() == nextOwner) return next
        // A still-visible action gets local feedback, never a global FAILED stage.
        if (name == "check_update" || name == "download_update" && nextOwner.cache.release == null)
            control.showStableFailure(name, binding, receipt)
        return null
    }

    private fun syncStableAboutSnapshot(): Boolean {
        val control = updateCheckControl ?: return false
        if (!control.isStableMode() || page != "about" || updateRowHost == null ||
            updateStage !in setOf(UpdateStage.IDLE, UpdateStage.AVAILABLE) ||
            updateStage == UpdateStage.IDLE && (updateMessage != null || updateCheckFeedback != null)) return false
        val snapshot = stableAboutSnapshot()
        control.updateStableSnapshot(snapshot)
        syncStableManualFeedback()
        updateCheckChannelSnapshot = (snapshot.owner as StableAboutOwner).cache.request.channel
        return true
    }
    internal var updateCheckButtonDisposed: () -> Unit = {}
    private var updateCheckChannelSnapshot: UpdateAvailability.ChannelSnapshot? = null
    private var clearPendingUpdateCheckFocus: (() -> Unit)? = null
    private data class UpdateFocusScroll(val view: ScrollView, val x: Int, val y: Int)
    private var updateFocusScroll: UpdateFocusScroll? = null
    private var updateDownloadAttempt: com.shilapi.xcertplay.update.UpdateDownloadAttempt.Token? = null
    private data class AboutDownloadFailure(
        val visit: Long,
        val generation: Int,
        val request: UpdateAvailability.RequestSnapshot,
        val release: UpdateRelease,
        val installedVersion: String,
        // Null denotes a submission failure whose attempt was already invalidated.
        val attempt: com.shilapi.xcertplay.update.UpdateDownloadAttempt.Token?,
        val reason: Int,
    ) {
        override fun toString() = "Download failure owner (redacted)"
    }
    private var aboutDownloadFailure: AboutDownloadFailure? = null
    private var updateSavedPath: String? = null
    private var updateSavedUri: Uri? = null
    private var updateReadyChannelSnapshot: UpdateAvailability.ChannelSnapshot? = null
    // Keep the visible error only while the request that produced it is current.
    private var updateFailureOwner: UpdateAvailability.RequestSnapshot? = null
    private data class InstallPreparation(
        val generation: Int,
        val channel: UpdateAvailability.ChannelSnapshot,
        val release: UpdateRelease,
        val file: File,
        val publicUri: Uri?,
        val page: String,
        val category: SettingsCategory,
        val ownerToken: Any?,
    )
    private var aboutChannelDialogOpen = false
    private var aboutInstallPanel: AboutInstallPanel? = null
    private var aboutInstallFailure: InstallPreparation? = null
    private var installPreparation: InstallPreparation? = null
    // The installer may not report its result. A second launch needs a new, explicit tap.
    private var lastInstallLaunch: InstallPreparation? = null
    private var installPreparationTimeout: Runnable? = null
    /** Schedules the update check; tests can capture the work without using the network. */
    internal var updateCheckWorker: (Runnable) -> Unit = { Thread(it, "tiplay-update-check").start() }
    internal var afterUpdateCheckOwnershipRead: () -> Unit = {}
    internal var updateStatusProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog) ->
        androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog ->
            androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog))
        }
    internal var updateProgressProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog) ->
        androidx.a2ui.model.processor.A2uiMessageProcessor = { catalog ->
            androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog))
        }
    internal var scheduleOpenUpdateCheck: (Context) -> Unit = BackgroundUpdateScheduler::schedule
    internal var updateCheckProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor =
        { catalog, interceptor -> androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor)) }
    internal var updateCheckRequest: (Context, UpdateAvailability.ChannelSnapshot) -> UpdateCheckOutcome = { context, expectedSnapshot ->
        val network = InternetNetworkSelector.require(context)
        UpdateCheck.checkDetailed(context, force = true, expectedSnapshot = expectedSnapshot,
            openConnection = network::openConnection)
    }
    /** Runs the check of the public update copy; tests run it inline. */
    internal var updateInstallWorker: (Runnable) -> Unit = com.shilapi.xcertplay.update.UpdateInstallIo::execute
    internal var updateInstallStart: (File, Uri?) -> Boolean = ::startInstaller
    internal var updateInstallProcessorFactory: (androidx.a2ui.compose.ui.A2uiCatalog,
        androidx.a2ui.model.processor.A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor =
        { catalog, interceptor -> androidx.a2ui.compose.ui.A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor)) }
    internal var updateDownloadWorker: (Runnable) -> Unit = { Thread(it, "diplay-update-download").start() }
    internal var beforeUpdateDownload: (File) -> Unit = {}
    @Volatile private var updateStage = UpdateStage.IDLE
    @Volatile private var backupServer: SettingsBackupServer? = null
    @Volatile private var backupEndpoint: SettingsBackupEndpoint? = null
    /** The Settings category that opened the phone page, and the one to go back to. */
    private var backupOpenedFrom = SettingsCategory.ABOUT
    @Volatile private var backupSummary: String? = null
    @Volatile private var updateGeneration = 0
    @Volatile private var updateProgress: Int? = null
    private var updateRelease: UpdateRelease? = null
    private var updateFile: File? = null
    private var updateMessage: String? = null
    private var carButtonCard: LinearLayout? = null
    private var bydAdbControls: LinearLayout? = null
    private var adbSwitchChangePending = false
    private var pausedForAdbSwitchChange = false
    private var updatingAdbSwitches = false
    private val adbSwitches = mutableMapOf<Int, Pair<Switch, () -> Boolean>>()
    private var hotspotStartupResult: CarHotspotTethering.Result? = null
    @Volatile private var startupHotspotCancelled = false
    @Volatile private var vehicleProbeGeneration = 0
    @Volatile private var vehicleValidationGeneration = 0
    private val vehicleOperationLock = Any()
    private var automaticVehicleValidationStarted = false
    private var automaticVehicleValidationInProgress = false
    private var automaticVehicleValidationPending = false
    private var pendingVehicleReplacement: BydVehicleCapabilities? = null
    // The saved snapshot [pendingVehicleReplacement] was compared with.
    private var pendingVehicleReplacementExpected: BydVehicleCapabilities? = null
    private var pendingVehicleLostFields: Set<BydVehicleField> = emptySet()
    private var defaultVehicleStatus: BydAdbAccess.Status? = null
    private var vehicleDataReconnectPending = false
    private val automaticVehicleValidation = Runnable {
        automaticVehicleValidationPending = false
        validateSavedVehicleConfigurationAutomatically()
    }
    private data class VehicleProbeAttempt(
        val outcome: BydVehicleProbeOutcome,
        val heldCandidate: BydVehicleCapabilities? = null,
        val lostFields: Set<BydVehicleField> = emptySet(),
        val snapshotChanged: Boolean = false,
        val allowedOnlyOnce: Boolean = false,
    )

    private data class VehicleValidationAttempt(
        val status: BydAdbAccess.Status,
        val outcome: BydVehicleProbeOutcome? = null,
        val heldCandidate: BydVehicleCapabilities? = null,
        val lostFields: Set<BydVehicleField> = emptySet(),
        val snapshotChanged: Boolean = false,
        val savedFieldsReadable: Boolean = false,
    )
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        connect(notificationTransport)
    }
    // Android 17, phone + browser mode: the car browser's connections need the local network permission.
    private val localNetworkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }

    private fun refreshBrowserLocationAccess() {
        browserAdvancedPage?.refresh()
        DiPlaySessionService.refreshForegroundAccess(this)
    }
    private val tick = object : Runnable {
        override fun run() { refreshStatus(); handler.postDelayed(this, 1000) }
    }
    private val appearancePoll = object : Runnable {
        override fun run() {
            checkForAppearanceChange()
            if (appearanceUpdatesResumed) handler.postDelayed(this, APPEARANCE_POLL_MILLIS)
        }
    }
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) choosePhone() else permissionHelp(getString(R.string.nearby_devices), getString(R.string.allow_nearby_devices_so_diplay_can_connect_to_your_paired))
    }
    private val bluetoothAutoConnectPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (DiPlayPreferences.phoneAddress(this) == null) choosePhone()
        } else {
            DiPlayPreferences.saveConnectOnPhoneBluetooth(this, false)
            render()
            permissionHelp(getString(R.string.nearby_devices), getString(R.string.allow_nearby_devices_so_diplay_can_connect_to_your_paired))
        }
    }
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPreciseLocation()) {
            applyLocationReporting(true)
        } else {
            render()
            permissionHelp(getString(R.string.location), getString(R.string.allow_precise_location_for_diplay_in_the_head_unit_s_app_p))
        }
    }
    private val iconPicker = registerForActivityResult(ActivityResultContracts.GetContent(), ::cropIcon)
    private val iconDocumentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::cropIcon)
    private fun cropIcon(uri: Uri?) {
        if (uri != null) iconCrop.launch(Intent(this, ImageCropActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    private val iconCrop = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        refreshCarButton()
        carButtonSaved()
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) exportDiagnostics(uri, debug = false)
    }
    private val exportArchive = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) exportDiagnostics(uri, debug = true)
    }
    // Android 9: storage access puts the report in the visible Downloads/DiPlay folder.
    // A denial still saves the report, only in DiPlay's own storage.
    private val reportStoragePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        exportDiagnostics()
    }

    private var languagePreferenceAtCreate = AppLocale.SYSTEM

    private var interfaceOverride: Configuration? = null
    private var interfaceSystemDensityDpi = 0
    private var interfaceRecreateRequested = false

    private fun enforceInterfaceSize(): Boolean {
        val language = AppLocale.enforce(this)
        if (language) android.util.Log.i("DiPlayUi", "app language re-applied")
        val override = interfaceOverride ?: return language
        val found = resources.displayMetrics.densityDpi
        if (!InterfaceSize.enforce(resources, override)) return language
        android.util.Log.i("DiPlayUi", "interface size re-applied: $found -> ${override.densityDpi} dpi")
        return true
    }

    override fun attachBaseContext(newBase: Context) {
        val base = AppLocale.wrap(newBase)
        super.attachBaseContext(base)
        interfaceSystemDensityDpi = base.resources.configuration.densityDpi
        interfaceOverride = InterfaceSize.attach(this, base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (isLauncherIntent(intent) || !intent.hasExtra("page") ||
            intent.getBooleanExtra(CarPlaySettingsNavigation.MENU, false) ||
            AirPlayPersistence.isPhoneBrowserMode(this)) setTheme(R.style.Theme_TiPlayNative)
        super.onCreate(savedInstanceState)
        DiagnosticLogs.initialize(this)
        // Normal entry and the host's pages use TiPlay's browser profile. Keep the upstream internal page API.
        if (isLauncherIntent(intent) || !intent.hasExtra("page") || intent.getBooleanExtra(CarPlaySettingsNavigation.MENU, false)) {
            BrowserSettingsPolicy.activate(this)
        }
        // TiPlay's main page reuses the host and its session. Retain upstream pages for compatibility.
        if (savedInstanceState == null && isLauncherIntent(intent) &&
            AirPlayPersistence.isPhoneBrowserMode(this)) {
            scheduleBackgroundUpdateChecks()
            startActivity(CarPlaySettingsNavigation.mainIntent(this))
            finish(); return
        }
        // Back on the home page finishes this activity while the session runs on, so the icon lands here.
        if (savedInstanceState == null && isLauncherIntent(intent) && CarPlayBackgroundSession.hasSession()) {
            openProjection(); finish(); return
        }
        if (!AirPlayPersistence.isPhoneBrowserMode(this)) scheduleBackgroundUpdateChecks()
        availableUpdate = UpdateAvailability.available(this, version())
        enforceInterfaceSize()
        refreshAppearance()
        rememberLaunchAppearance()
        languagePreferenceAtCreate = AppLocale.preference(this)
        // A phone starts no BYD output and restores no wheel keys over ADB, but an output interrupted
        // in head-unit mode is still put back.
        val headUnit = !AirPlayPersistence.isPhoneBrowserMode(this)
        com.shilapi.xcertplay.hud.BydNavigationOutputs.onAppOpened(applicationContext, headUnitIntegrations = headUnit)
        if (headUnit) WheelKeyService.restoreIfNeeded(this)
        TeslaBrowserLink.sync(this) // phone + browser mode: the car's browser can open the page before CarPlay connects
        if (AirPlayPersistence.isPhoneBrowserMode(this)) {
            TiPlayNativeUi(this).applyWindow(this)
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            window.statusBarColor = BG; window.navigationBarColor = BG
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                hide(WindowInsetsCompat.Type.statusBars())
            }
            applyWindowAppearance()
        }
        setupError = runCatching { DiPlayBootstrap.ensure(this, AirPlayPersistence.loadMfiTarget(this)) }.exceptionOrNull()?.let {
            android.util.Log.e("DiPlaySetup", "CarPlay authentication could not be loaded", it)
            getString(R.string.setup_error_auth)
        }
        pendingCarHotspotSetup = savedInstanceState?.getBoolean("pending_car_hotspot") ?: false
        bydVehicleAdvancedExpanded = savedInstanceState?.getBoolean("byd_vehicle_advanced") ?: false
        settingsCategory = savedInstanceState?.getString("settings_category")
            ?.let { runCatching { SettingsCategory.valueOf(it) }.getOrNull() }
            ?: SettingsCategory.OVERVIEW
        connectionSettingsReturnCategory = savedInstanceState?.getString("connection_settings_return_category")
            ?.let { runCatching { SettingsCategory.valueOf(it) }.getOrNull() }
        setupStep = savedInstanceState?.getInt("setup_step") ?: SetupGuide.STEP_CAR
        setupFromSettings = savedInstanceState?.getBoolean("setup_from_settings") ?: false
        page = savedInstanceState?.getString("page") ?: intent.getStringExtra("page")
            ?: if (setupError == null && !AirPlayPersistence.isPhoneBrowserMode(this) && SetupGuide.shouldOpenOnLaunch(SetupGuide.seen(this),
                    DiPlayPreferences.phoneAddress(this) != null)) "setup" else "home"
        hostSettingsPage = intent.getBooleanExtra(CarPlaySettingsNavigation.MENU, false)
        CarPlaySettingsNavigation.category(intent)?.let {
            hostSettingsPage = true
            settingsCategory = savedInstanceState?.getString("settings_category")
                ?.let { name -> SettingsCategory.valueOf(name) } ?: it
        }
        render()
        scheduleAutomaticVehicleValidation()
        handleWirelessRecovery()
        if (consumeBluetoothAutoConnectIntent(intent)) {
            if (initialLaunch) {
                initialLaunch = false
                startCarHotspotOnLaunch()
            }
            handler.post { connect(true) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (page != "home") navigateBack()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        connectionSettingsReturnCategory = null
        // CarPlay runs in its own task, so the launcher icon resumes this one. Settings opened from
        // CarPlay carry a "page" extra, which isLauncherIntent rejects.
        if (isLauncherIntent(intent) && AirPlayPersistence.isPhoneBrowserMode(this)) {
            scheduleBackgroundUpdateChecks()
            page = "home"
            startActivity(CarPlaySettingsNavigation.mainIntent(this))
            finish()
            return
        }
        if (isLauncherIntent(intent) && CarPlayBackgroundSession.hasSession()) {
            page = "home"; render(); openProjection(); return
        }
        hostSettingsPage = intent.getBooleanExtra(CarPlaySettingsNavigation.MENU, false) ||
            CarPlaySettingsNavigation.category(intent) != null
        CarPlaySettingsNavigation.category(intent)?.let { settingsCategory = it }
        page = intent.getStringExtra("page") ?: "home"; render()
        automaticVehicleValidationStarted = false
        scheduleAutomaticVehicleValidation()
        handleWirelessRecovery()
        if (consumeBluetoothAutoConnectIntent(intent)) {
            if (initialLaunch) {
                initialLaunch = false
                startCarHotspotOnLaunch()
            }
            handler.post { connect(true) }
        }
    }
    private fun consumeBluetoothAutoConnectIntent(intent: Intent): Boolean {
        val requested = intent.getBooleanExtra(PhoneBluetoothReceiver.EXTRA_AUTO_CONNECT, false)
        intent.removeExtra(PhoneBluetoothReceiver.EXTRA_AUTO_CONNECT)
        return requested && DiPlayPreferences.connectOnPhoneBluetooth(this) &&
            DiPlayPreferences.phoneAddress(this) != null && setupError == null &&
            !CarPlayBackgroundSession.hasSession()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page)
        outState.putString("settings_category", settingsCategory.name)
        connectionSettingsReturnCategory?.let { outState.putString("connection_settings_return_category", it.name) }
        outState.putBoolean("pending_car_hotspot", pendingCarHotspotSetup)
        outState.putBoolean("byd_vehicle_advanced", bydVehicleAdvancedExpanded)
        outState.putInt("setup_step", setupStep)
        outState.putBoolean("setup_from_settings", setupFromSettings)
        super.onSaveInstanceState(outState)
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (updateInterfaceSize(newConfig)) return
        if (AirPlayPersistence.isPhoneBrowserMode(this)) {
            theme.applyStyle(R.style.Theme_TiPlayNative, true)
            TiPlayNativeUi(this).applyWindow(this)
        }
        refreshAppearance()
        render()
    }

    /** True while a density change is recreating this activity. */
    private fun updateInterfaceSize(configuration: Configuration): Boolean {
        if (interfaceRecreateRequested) return true
        // The activity handles real system density changes too. Its callback contains our installed
        // density, while application resources retain the current unscaled system density.
        applicationContext.resources.configuration.densityDpi.takeIf { it > 0 }?.let {
            interfaceSystemDensityDpi = it
        }
        val next = InterfaceSize.configurationChange(configuration, interfaceSystemDensityDpi,
            InterfaceSize.preference(this))
        if (InterfaceSize.needsRecreate(interfaceOverride, next)) {
            interfaceRecreateRequested = true
            recreate()
            return true
        }
        interfaceOverride = next
        return false
    }
    private fun openOverlayPermission() {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(intent) }.isFailure) {
            android.widget.Toast.makeText(this, R.string.center_map_no_permission_screen, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        updateSubscription = UpdateAvailability.listen(applicationContext, ::refreshCachedUpdate)
        refreshCachedUpdate()
        // Results from the image picker and crop screens arrive before onResume.
        enforceInterfaceSize()
        CenterMapOverlay.onDiPlayScreenShown()
    }

    override fun onStop() {
        updateSubscription?.close()
        updateSubscription = null
        cancelUsbPermissionSetup()
        clusterSafeAreaDialog?.dismiss()
        startupHotspotCancelled = true
        super.onStop()
        if (!isFinishing && !isChangingConfigurations) CenterMapOverlay.scheduleShow()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        if (AirPlayPersistence.isPhoneBrowserMode(this)) scheduleBackgroundUpdateChecks()
        updateChannelHostResumed = true
        updateChannelControl?.refresh()
        syncVisibleDownloadProgress()
        DiagnosticLogActions.hostResumed(this)
        // A paused page's action surface is invalidated so queued clicks cannot run after resume.
        if (page == "about" && updateCheckControl == null && updateStage in setOf(
                UpdateStage.IDLE, UpdateStage.FAILED, UpdateStage.AVAILABLE, UpdateStage.READY)) {
            updateRowHost?.let { host ->
                updateCheckFeedbackControl?.dispose()
                updateCheckFeedbackControl = null
                aboutStableManualFeedbackHost = null
                displayedStableManualFeedback = null
                updateStatusControl?.dispose()
                updateStatusControl = null
                disposeAboutInstallPanel()
                host.removeAllViews()
                host.addView(updateRow())
            }
        }
        if (!capturePromptShown && DiagnosticLogDialog.claimRestartPrompt()) {
            capturePromptShown = true
            showLogDialog()
        }
        refreshBrowserLocationAccess()
        HotspotExtraAddressSettings.sync(this) // phone + browser mode: keep the car browser's hotspot address
        TeslaBrowserLink.sync(this)
        AirPlayReceiverSettings.sync(this)
        // Returning from another activity can bring the head unit's own density back.
        if (enforceInterfaceSize()) render()
        if (Build.VERSION.SDK_INT < 33 && AppLocale.preference(this) != languagePreferenceAtCreate) {
            recreate()
            return
        }
        handler.removeCallbacks(tick); handler.post(tick)
        // Back with the hotspot access now allowed: the start-up attempt that lacked it runs again.
        if (hotspotStartupResult == CarHotspotTethering.Result.PERMISSION_REQUIRED && CarHotspotTethering.permitted(this)) {
            hotspotStartupResult = null
            startupHotspotCancelled = false
            startCarHotspotOnLaunch()
        }
        // Back from the car settings: refresh the car hotspot reminder on the home page.
        if (!initialLaunch && !adbSwitchChangePending && !pausedForAdbSwitchChange &&
            (page == "home" || page == "settings" || page == "connection" || page == "setup")) render()
        startAppearanceUpdates()
        pausedForAdbSwitchChange = false
        if (initialLaunch) {
            initialLaunch = false
            startCarHotspotOnLaunch()
            if (setupError == null && !CarPlayBackgroundSession.hasSession() &&
                DiPlayPreferences.autoConnect(this) && intent.getStringExtra("page") == null && page != "setup") {
                handler.post { connect(DiPlayPreferences.autoConnectWireless(this)) }
            }
        }
    }
    override fun onPause() {
        onAboutViewportInput()
        if (aboutInstallFailure != null) updateMessage = null
        aboutInstallFailure = null
        cancelInstallPreparation()
        updateChannelHostResumed = false
        updateChannelControl?.refresh(invalidateOpenDialog = true)
        val host = updateRowHost
        if (host != null && (updateCheckControl?.hasFocus() == true || host.findFocus()?.tag == "update_check_action") && clearPendingUpdateCheckFocus == null) {
            holdUpdateCheckFocus(host)
        } else if (host?.isFocused != true) {
            clearPendingUpdateCheckFocus?.invoke()
        }
        disposeUpdateCheckPreservingFocus(host)
        updateCheckControl = null
        updateCheckChannelSnapshot = null
        DiagnosticLogActions.hostPaused(this)
        appearanceUpdatesResumed = false
        appearanceObserverRemoval?.invoke()
        appearanceObserverRemoval = null
        handler.removeCallbacks(appearancePoll)
        cancelKeyLearning()
        pausedForAdbSwitchChange = adbSwitchChangePending
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        clearAboutCheckFeedbackLease()
        clearAboutChannelFeedbackHost()
        aboutUpdateHints?.dispose()
        aboutUpdateHints = null
        disposeAboutInstallPanel()
        disposeAboutDownloadProgress()
        downloadProgressOwner = null
        updateCheckFeedbackControl?.dispose()
        updateCheckFeedbackControl = null
        aboutStableManualFeedbackHost = null
        displayedStableManualFeedback = null
        updateStatusControl?.dispose()
        updateStatusControl = null
        cancelInstallPreparation()
        lastInstallLaunch = null
        updateDownloadAttempt?.let(com.shilapi.xcertplay.update.UpdateDownloadAttempt::invalidate)
        updateDownloadAttempt = null
        clearPendingUpdateCheckFocus?.invoke()
        updateCheckControl?.dispose()
        updateCheckControl = null
        updateCheckChannelSnapshot = null
        updateChannelControl?.dispose()
        updateChannelControl = null
        updateChannelSnapshot = null
        logDialog?.close()
        settingsSearchPopup?.dismiss()
        appearanceObserverRemoval?.invoke()
        appearanceObserverRemoval = null
        handler.removeCallbacks(appearancePoll)
        hotspotJoinControls?.close()
        cancelUsbPermissionSetup()
        cancelKeyLearning()
        stopBackupServer()
        handler.removeCallbacks(automaticVehicleValidation)
        adbCheckGeneration++
        synchronized(vehicleOperationLock) {
            vehicleProbeGeneration++
            vehicleValidationGeneration++
        }
        adbCheckInProgress = false
        vehicleProbeAuthorizationInProgress = false
        vehicleProbeInProgress = false
        automaticVehicleValidationInProgress = false
        super.onDestroy()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        applyFullscreenMode()
        if (updateInterfaceSize(newConfig)) return
        render()
    }

    private val isCompactLayout: Boolean
        // Window size only: a multi-window task can fill the whole screen, and in multi-window the
        // configuration already reports the window's own size.
        get() = resources.configuration.screenWidthDp < 550 ||
            resources.configuration.screenHeightDp < 450

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        onAboutViewportInput()
        stableAboutFocusEpoch++
        syncStableAboutSnapshot()
        if (hasFocus) applyFullscreenMode()
        // Some head units put their own density back without any other callback.
        if (hasFocus && enforceInterfaceSize()) render()
        if (!hasFocus) revokeAboutInstallAction()
        else aboutInstallPanel?.refresh()
        if (hasFocus) syncVisibleDownloadProgress()
    }

    private fun applyFullscreenMode() {
        if (AirPlayPersistence.isPhoneBrowserMode(this)) {
            TiPlayNativeUi(this).applyWindow(this)
            return
        }
        val multiWindow = Build.VERSION.SDK_INT >= 24 && isInMultiWindowMode
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = palette.systemBarIconsAreDark
            isAppearanceLightNavigationBars = palette.systemBarIconsAreDark
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (AirPlayPersistence.loadHideTopBar(this@DiPlayActivity) && !multiWindow) {
                hide(WindowInsetsCompat.Type.statusBars())
            } else {
                show(WindowInsetsCompat.Type.statusBars())
            }
            if (AirPlayPersistence.loadHideBottomBar(this@DiPlayActivity) && !multiWindow) {
                hide(WindowInsetsCompat.Type.navigationBars())
            } else {
                show(WindowInsetsCompat.Type.navigationBars())
            }
        }
        ViewCompat.requestApplyInsets(window.decorView)
    }

    private val isNaturallyExpandedSettingsLayout: Boolean
        get() = resources.configuration.let {
            SettingsLayoutPolicy.isExpanded(it.screenWidthDp, it.screenHeightDp, it.fontScale)
        }

    private val isExpandedSettingsLayout: Boolean
        get() = !hostSettingsPage && (SettingsLayoutPreferences.isActive(this) || isNaturallyExpandedSettingsLayout)

    private data class FocusSnapshot(
        val tag: Any?,
        val contentDescription: String?,
        val label: String?,
    )

    private fun focusLabel(view: View): String? = when (view) {
        is TextView -> view.text?.toString()
        is ViewGroup -> descendants(view).filterIsInstance<TextView>()
            .firstOrNull { it.text.isNotEmpty() }?.text?.toString()
        else -> null
    }

    private fun render() = render(appearanceOnly = false)

    private fun render(appearanceOnly: Boolean, preferredFocusTag: Any? = null) {
        onAboutViewportInput()
        val isAboutVisit = page == "about" && AirPlayPersistence.isPhoneBrowserMode(this)
        if (aboutVisitActive != isAboutVisit) {
            aboutVisitActive = isAboutVisit
            aboutVisitEpoch++
            aboutDownloadFailure = null
            if (updateCheckFeedback != null) updateMessage = null
            updateCheckFeedback = null
        }
        clearAboutChannelFeedbackHost()
        aboutUpdateHints?.dispose()
        aboutUpdateHints = null
        disposeAboutInstallPanel()
        aboutChannelDialogOpen = false
        disposeAboutDownloadProgress()
        updateCheckFeedbackControl?.dispose()
        updateCheckFeedbackControl = null
        aboutStableManualFeedbackHost = null
        displayedStableManualFeedback = null
        updateStatusControl?.dispose()
        updateStatusControl = null
        installPreparation?.let { if (!isInstallPageCurrent(it)) cancelInstallPreparation() }
        if (updateStage == UpdateStage.READY && updateReadyChannelSnapshot != null) {
            retireReadySelectionIfStale()
        }
        clearPendingUpdateCheckFocus?.invoke()
        updateCheckControl?.dispose()
        updateCheckControl = null
        updateCheckChannelSnapshot = null
        updateChannelControl?.dispose()
        updateChannelControl = null
        updateChannelSnapshot = null
        updateRowHost = null
        // The browser product has one main page; old internal home intents must not revive its predecessor.
        if (page == "home" && AirPlayPersistence.isPhoneBrowserMode(this)) {
            startActivity(CarPlaySettingsNavigation.mainIntent(this))
            finish()
            return
        }
        if (AirPlayPersistence.isPhoneBrowserMode(this) && (page == "about" || page == "settings" && hostSettingsPage)) {
            val ui = TiPlayNativeUi(this)
            val productPage = if (page == "about") BrowserAboutPage.build(this, version(), top = { content ->
                lateinit var hints: A2uiPageHintsView
                hints = A2uiPageHintsView(this, onLayoutReady = { revision -> aboutViewportHintLayout(hints, revision) })
                aboutUpdateHints = hints
                content.addView(hints.view)
                syncAboutUpdateHints()
            }, updates = { content ->
                if (!UpdateAvailability.updatesSupported(this)) {
                    val text = A2uiAboutTextView(this, "about-update-development", listOf(
                        AboutTextLine(getString(R.string.settings_update_development_build), "body")),
                        bodyTopPaddingDp = 0)
                    content.addView(text.view)
                } else {
                    if (updateStage == UpdateStage.IDLE && updateMessage == null) {
                        UpdateAvailability.available(this, version())?.let { release ->
                            updateRelease = release
                            updateStage = UpdateStage.AVAILABLE
                        }
                    }
                    val title = A2uiAboutTextView(this, "about-update-channel-title", listOf(
                        AboutTextLine(getString(R.string.settings_update_channel), "h3")))
                    BrowserNativeSettingsUi(this).section(title.view)
                    content.addView(title.view)
                    updateChannelSnapshot = UpdateAvailability.channelSnapshot(applicationContext)
                    lateinit var channelControl: A2uiUpdateChannelView
                    channelControl = A2uiUpdateChannelView(
                        activity = this,
                        read = { UpdateAvailability.channel(this) },
                        canChoose = {
                            updateChannelHostResumed && canChangeUpdateChannel() && updateChannelSnapshot ==
                                UpdateAvailability.channelSnapshot(applicationContext)
                        },
                        dialogVisibilityChanged = { opened ->
                            if (updateChannelControl === channelControl) {
                                if (aboutChannelDialogOpen != opened) stableAboutFocusEpoch++
                                aboutChannelDialogOpen = opened
                                syncStableAboutSnapshot()
                                if (opened) revokeAboutInstallAction() else aboutInstallPanel?.refresh()
                            }
                        },
                        choose = { channel ->
                            if (canChangeUpdateChannel() && channel != UpdateAvailability.channel(this)) {
                                UpdateAvailability.setChannel(this, channel)
                                updateRelease = null; updateFile = null; updateCheckFeedback = null; updateMessage = null
                                startUpdateCheck(UpdateCheckTrigger.CHANNEL)
                            }
                        },
                    )
                    updateChannelControl = channelControl
                    content.addView(channelControl.view)
                    aboutChannelFeedbackHost = FrameLayout(this).also(content::addView)
                    syncAboutChannelFeedback()
                    val explanation = A2uiAboutTextView(this, "about-update-explanation", listOf(
                        AboutTextLine(getString(R.string.settings_update_explanation), "body")),
                        bodyTopPaddingDp = 0)
                    content.addView(explanation.view)
                    val rowHost = FrameLayout(this).also { it.addView(updateRow()) }
                    updateRowHost = rowHost
                    content.addView(rowHost)
                }
            }, back = ::navigateBack, onAccessibilityInteraction = ::onAboutViewportInput,
                onScrollPositionChanged = ::onAboutViewportScroll) else {
                val advanced = browserAdvancedPage ?: BrowserAdvancedPage(this,
                    changed = ::markReconnectNeeded,
                    returnToMain = {
                        startActivity(CarPlaySettingsNavigation.mainIntent(this))
                        finish()
                    }, showLogs = ::showLogDialog).also { browserAdvancedPage = it }
                advanced.refresh()
                advanced.view
            }
            ui.applyWindow(this)
            setContentView(productPage)
            if (intent.hasExtra(CarPlaySettingsNavigation.SHOW_PENDING_DIAGNOSTIC)) {
                val id = intent.getLongExtra(CarPlaySettingsNavigation.SHOW_PENDING_DIAGNOSTIC, -1L)
                intent.removeExtra(CarPlaySettingsNavigation.SHOW_PENDING_DIAGNOSTIC)
                if (id > 0L) browserAdvancedPage?.revealPendingDiagnostic(id)
            }
            return
        }
        enforceInterfaceSize()
        refreshAppearance()
        applyWindowAppearance()
        // A pending assignment belongs to the widgets being replaced, never to another page.
        if (!appearanceOnly) cancelKeyLearning()
        // The backup server lives only while its page is shown, however the driver left it.
        if (page != "backup" && backupServer != null) stopBackupServer()
        val focusSnapshot = if (appearanceOnly) {
            currentFocus?.let { focused ->
                FocusSnapshot(
                    tag = preferredFocusTag ?: focused.tag,
                    contentDescription = focused.contentDescription?.toString(),
                    label = focusLabel(focused),
                )
            } ?: preferredFocusTag?.let { FocusSnapshot(it, null, null) }
        } else null
        // A restore still waiting for layout keeps its target: the old page was never laid out.
        val sameDestination = renderedPage == page &&
            (page != "settings" || renderedSettingsCategory == settingsCategory)
        val previousScrollY = (pendingScrollY ?: rootScroll?.scrollY)?.takeIf { sameDestination }
        // The rail is one destination even when its selected category changes.
        val keepRailPosition = renderedPage == "settings" && page == "settings"
        val previousRailScrollY = (pendingRailScrollY ?: settingsRailScroll?.scrollY)
            ?.takeIf { keepRailPosition }
        val restoreRailFocus = keepRailPosition &&
            (pendingRailFocus || settingsRailScroll?.hasFocus() == true)
        settingsRailScroll = null
        // The results hang off the old header; the new header reopens them if the search continues.
        settingsSearchPopup?.dismiss()
        settingsSearchPopup = null
        settingsSearchRestoreFocus = settingsSearchRestoreFocus ||
            (settingsSearchExpanded && settingsSearchBox?.hasFocus() == true)
        settingsSearchBox = null
        if (page != "settings") clearSettingsSearchState()
        status = null; connectButton = null; disconnectButton = null; lastRunning = null; carButtonCard = null
        reconnectBar = null
        readinessCard = null
        exportButton = null
        bydAdbControls = null
        adbSwitches.clear()
        adbStatus = null
        val compact = isCompactLayout && when (page) {
            "settings" -> !SettingsLayoutPreferences.isActive(this)
            else -> true
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true; clipToPadding = false }
        rootScroll = scroll
        val content = column()
        scroll.addView(content)
        val header = if (page == "settings") settingsHeader(compact) else standardHeader(compact)
        val root: View = if (page == "settings" && isExpandedSettingsLayout) {
            content.setPadding(0, 0, 0, dp(32))
            settingsCategoryContent(content)
            expandedSettingsShell(header, scroll)
        } else {
            if (AirPlayPersistence.isPhoneBrowserMode(this)) content.setPadding(dp(16), dp(12), dp(16), dp(16))
            else if (compact) content.setPadding(dp(12), dp(10), dp(12), dp(12))
            else content.setPadding(dp(32), dp(24), dp(32), dp(32))
            content.addView(header)
            content.addView(space(when {
                compact && (page == "settings" || page == "home") -> SETTINGS_BLOCK_GAP_DP
                compact -> 8
                else -> 24
            }))
            if (page == "settings") content.addView(reconnectBar(), LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(SETTINGS_BLOCK_GAP_DP)
            })
            when (page) {
                "connection" -> connectionSetup(content)
                "setup" -> setupGuide(content)
                "settings" -> settingsCategoryContent(content)
                "backup" -> backup(content)
                else -> home(content)
            }
            scroll
        }
        if (AirPlayPersistence.isPhoneBrowserMode(this)) TiPlayNativeUi(this).apply {
            styleTree(root); applyWindow(this@DiPlayActivity); protectSystemInsets(root)
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        renderedPage = page
        renderedSettingsCategory = settingsCategory.takeIf { page == "settings" }
        refreshStatus()
        focusSnapshot?.let { snapshot ->
            root.doOnLayout {
                descendants(root).firstOrNull { candidate ->
                    candidate.isFocusable && when {
                        snapshot.tag != null -> candidate.tag == snapshot.tag
                        snapshot.contentDescription != null ->
                            candidate.contentDescription?.toString() == snapshot.contentDescription
                        snapshot.label != null -> focusLabel(candidate) == snapshot.label
                        else -> false
                    }
                }?.requestFocus()
            }
        }
        pendingScrollY = previousScrollY
        // A stopped window still dispatches pre-draw but skips layout, so wait for a real layout;
        // the listener stays on this view and goes away with it.
        previousScrollY?.let { y ->
            scroll.doOnLayout {
                if (rootScroll === scroll) {
                    scroll.scrollTo(0, y)
                    pendingScrollY = null
                }
            }
        }
        val rail = settingsRailScroll
        pendingRailScrollY = previousRailScrollY.takeIf { rail != null }
        pendingRailFocus = restoreRailFocus && rail != null
        rail?.doOnLayout {
            if (settingsRailScroll !== rail) return@doOnLayout
            previousRailScrollY?.let { rail.scrollTo(0, it) }
            val destinations = (rail.getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup
            val selected = (0 until destinations.childCount)
                .map(destinations::getChildAt).firstOrNull { it.isSelected }
            if (selected != null) {
                if (restoreRailFocus) selected.requestFocus()
                selected.requestRectangleOnScreen(android.graphics.Rect(0, 0, selected.width, selected.height), true)
            }
            pendingRailScrollY = null
            pendingRailFocus = false
        }
    }

    private fun standardHeader(compact: Boolean): LinearLayout = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        val logoSize = dp(if (compact) 30 else 36)
        addView(ImageView(this@DiPlayActivity).apply {
            setImageResource(R.drawable.ic_carplay)
            contentDescription = getString(R.string.carplay)
        }, LinearLayout.LayoutParams(logoSize, logoSize))
        addView(label(getString(R.string.diplay), if (compact) 20 else 26, TEXT, true,
            centreGlyphs = resources.configuration.locales[0].language != "zh").apply {
            setPadding(if (compact) dp(8) else dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, if (compact) dp(44) else dp(52), 1f))
        addView(appearanceButton(), LinearLayout.LayoutParams(dp(if (compact) 44 else 52), dp(if (compact) 44 else 52)).apply {
            marginEnd = dp(if (compact) 8 else 12)
        })
        addView(headerButton(if (page == "home") getString(R.string.car_home) else getString(R.string.back),
            if (page == "home") R.drawable.ic_dp_car else R.drawable.ic_dp_back, compact) {
            if (page == "home") startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
            else navigateBack()
        }, LinearLayout.LayoutParams(-2, if (compact) dp(44) else dp(52)))
    }

    private fun navigateBack() {
        if (page == "settings" && settingsSearchExpanded) { closeSettingsSearch(); return }
        if (hostSettingsPage) {
            startActivity(CarPlaySettingsNavigation.menuIntent(this))
            finish()
            return
        }
        val returnCategory = connectionSettingsReturnCategory
        when {
            page == "backup" -> {
                stopBackupServer()
                page = "settings"
                settingsCategory = backupOpenedFrom
            }
            page == "setup" && setupStep > SetupGuide.STEP_CAR -> setupStep--
            page == "setup" -> {
                closeSetupGuide()
                return
            }
            page == "connection" && returnCategory != null -> {
                page = "settings"
                settingsCategory = returnCategory
                connectionSettingsReturnCategory = null
            }
            page == "settings" && !isExpandedSettingsLayout && settingsCategory != SettingsCategory.OVERVIEW -> {
                settingsCategory = SettingsCategory.OVERVIEW
            }
            else -> {
                page = "home"
                connectionSettingsReturnCategory = null
            }
        }
        render()
    }

    private fun openConnectionSetupFromSettings() {
        connectionSettingsReturnCategory = settingsCategory
        page = "connection"
        render()
    }

    private fun appearanceButton(): ImageButton = iconButton(
        icon = if (appNight) R.drawable.ic_dp_night else R.drawable.ic_dp_day,
        description = getString(if (appNight) R.string.settings_switch_to_light_appearance
            else R.string.settings_switch_to_dark_appearance),
    ) {
        AirPlayPersistence.saveAppAppearance(
            this,
            if (appNight) AppAppearance.LIGHT else AppAppearance.DARK,
        )
        rememberLaunchAppearance()
        requestAppearanceRender(focusAppearanceButton = true)
    }.apply {
        tag = APPEARANCE_BUTTON_TAG
    }

    private fun settingsHeader(compact: Boolean): LinearLayout = row().apply {
        val controlHeight = dp(if (compact) 44 else 52)
        val iconOnlySearch = compact || resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        gravity = Gravity.CENTER_VERTICAL
        addView(headerButton(getString(R.string.back), R.drawable.ic_dp_back, compact, ::navigateBack),
            LinearLayout.LayoutParams(-2, if (compact) dp(44) else dp(52)))
        val settingsTitle = label(getString(R.string.settings), if (compact) 20 else 26, TEXT, true,
            centreGlyphs = true).apply {
            setPadding(dp(12), 0, dp(12), 0)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // Reserve the action buttons first; only the title may shrink in a narrow header.
        addView(settingsTitle, LinearLayout.LayoutParams(
            if (settingsSearchExpanded) -2 else 0, controlHeight,
            if (settingsSearchExpanded) 0f else 1f,
        ))
        val searchGap = dp(if (compact) SETTINGS_HEADER_COMPACT_GAP_DP else SETTINGS_HEADER_GAP_DP)
        if (settingsSearchExpanded) {
            val searchField = settingsSearchField(compact)
            addView(searchField, LinearLayout.LayoutParams(0, controlHeight, 1f).apply {
                marginEnd = searchGap
            })
            searchField.doOnLayout {
                // Give a squeezed editor the title's space, using the current locale and font scale.
                val hintWidth = searchField.paint.measureText(searchField.hint.toString())
                val requiredWidth = hintWidth + searchField.compoundPaddingLeft + searchField.compoundPaddingRight
                if (searchField.width < requiredWidth) {
                    settingsTitle.visibility = View.GONE
                    searchField.layoutParams = (searchField.layoutParams as LinearLayout.LayoutParams).apply {
                        marginStart = searchGap
                    }
                }
            }
        } else {
            val openSearch = {
                // Indexing rebuilds the settings widgets. Do it before focusing an editor,
                // so the first keystroke never replaces the IME's input connection.
                settingsSearchIndex = buildSettingsSearchIndex()
                settingsSearchExpanded = true
                settingsSearchRestoreFocus = true
                render()
            }
            val searchButton = if (iconOnlySearch) {
                iconButton(R.drawable.ic_dp_search, getString(R.string.settings_search), openSearch).apply {
                    imageTintList = ColorStateList.valueOf(TEXT)
                }
            } else {
                headerButton(getString(R.string.settings_search_hint), R.drawable.ic_dp_search, compact, openSearch)
            }.apply {
                tag = SETTINGS_SEARCH_BUTTON_TAG
                contentDescription = getString(R.string.settings_search)
            }
            addView(searchButton, LinearLayout.LayoutParams(if (iconOnlySearch) controlHeight else -2, controlHeight).apply {
                marginEnd = searchGap
            })
        }
        addView(appearanceButton(), LinearLayout.LayoutParams(controlHeight, controlHeight))
    }

    private fun home(content: LinearLayout) {
        val compact = isCompactLayout
        fun homeButton(title: String, primary: Boolean, click: () -> Unit) = button(title, primary, click)
        val wide = resources.configuration.screenWidthDp >= 850
        val body = column()
        val left = column()
        if (!compact) {
            left.addView(label(getString(R.string.your_phone_your_drive), 12, ACCENT, true).apply { letterSpacing = .16f })
            left.addView(label(getString(R.string.a_familiar_drive), if (wide) 42 else 36, TEXT, true).apply { setPadding(0, dp(12), 0, dp(10)) })
            left.addView(label(getString(R.string.your_maps_music_and_conversations_carplay_right_here_on_yo), 19, MUTED))
        }
        val card = card()
        homeCardTitle = label(getString(R.string.wireless_carplay), 12, ACCENT, true).apply { letterSpacing = .12f }
        card.addView(homeCardTitle)
        status = label(getString(R.string.ready_when_you_are), 24, TEXT, true).apply { setPadding(0, dp(10), 0, dp(16)) }
        card.addView(status)
        connectButton = homeButton(getString(R.string.connect_phone), true) {
            if (CarPlayBackgroundSession.hasSession()) openProjection()
            else connect(true)
        }
        card.addView(connectButton, matchButton(height = if (compact) 54 else 68))
        val connectionHint = when (AirPlayPersistence.loadWirelessHotspotMode(this)) {
            WirelessHotspotMode.EXISTING_WIFI -> getString(R.string.existing_wifi_hint)
            WirelessHotspotMode.MANUAL -> getString(R.string.hotspot_hint_manual)
            WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> getString(R.string.hotspot_hint_local)
            else -> getString(R.string.hotspot_hint_p2p)
        }
        homeConnectionHint = if (compact) null else label(connectionHint, 15, MUTED).apply { setPadding(0, dp(14), 0, 0) }
        homeConnectionHint?.let(card::addView)
        val startupProblem = hotspotStartupResult?.takeIf {
            it != CarHotspotTethering.Result.READY && it != CarHotspotTethering.Result.CANCELLED &&
                CarHotspotSettings.shouldEnable(this, true, AirPlayPersistence.loadWirelessHotspotMode(this)) &&
                com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(this) != true
        }
        if (startupProblem != null) {
            // Off BYD units the access is allowed on Android's "Modify system settings" screen; ADB plays no part.
            val allowOnSystemScreen = startupProblem == CarHotspotTethering.Result.PERMISSION_REQUIRED &&
                !CarHotspotSetup.isBydHeadUnit(this) && CarHotspotTethering.appStartSupported()
            card.addView(label(if (allowOnSystemScreen) getString(R.string.settings_write_settings_missing)
                else hotspotResultText(startupProblem), 15, WARNING))
            if (!compact) card.addView(
                if (allowOnSystemScreen) homeButton(getString(R.string.settings_write_settings_allow), false) { openWriteSettingsAccess() }
                else homeButton(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() },
                matchButton(CONTROL_GAP_DP, 56))
        } else if (carHotspotOff()) {
            // No name is saved before Connection setup, and the sentence that quotes it would show “”.
            val name = AirPlayPersistence.loadManualHotspotSsid(this)
            val off = if (name.isBlank()) getString(R.string.hotspot_details_off) else getString(R.string.msg_car_hotspot_off, name)
            card.addView(label(off, 15, WARNING).apply { setPadding(0, dp(14), 0, 0) })
            if (!compact) card.addView(homeButton(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() }, matchButton(CONTROL_GAP_DP, 56))
        }
        card.addView(homeButton(getString(R.string.choose_iphone), false) { choosePhone() }, matchButton(if (compact) CONTROL_GAP_DP else 16, if (compact) 46 else 56))
        disconnectButton = homeButton(getString(R.string.disconnect), false) {
            disconnectButton?.isEnabled = false
            CarPlayBackgroundSession.stop { runOnUiThread { refreshStatus() } }
        }.apply { visibility = View.GONE }
        card.addView(disconnectButton, matchButton(if (compact) CONTROL_GAP_DP else 16, if (compact) 46 else 56))
        val right = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_carplay)
            contentDescription = getString(R.string.carplay_icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val branding = column().apply {
            gravity = Gravity.CENTER
            addView(logo, LinearLayout.LayoutParams(dp(96), dp(96)))
        }
        right.addView(homeButton(getString(R.string.connect_with_usb), false) { connect(false) }, matchButton(height = if (compact) 54 else 68))
        if (!compact) right.addView(label(getString(R.string.plug_your_iphone_into_a_usb_data_port_allow_carplay_when_y), 14, MUTED).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(10), dp(8), dp(24)) })
        else right.addView(space(16))
        right.addView(homeButton(getString(R.string.settings), false) { page = "settings"; render() }, matchButton(height = if (compact) 54 else 68))
        if (!compact) right.addView(label(getString(R.string.make_diplay_feel_right_for_your_car), 14, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(24)) })
        else right.addView(space(12))
        right.addView(label(getString(R.string.home_public_preview, version()), 12, MUTED).apply { letterSpacing = .08f })
        availableUpdate?.let { release ->
            val message = getString(R.string.update_available_home)
            val tint = { alpha: Int -> (WARNING and 0x00FFFFFF) or (alpha shl 24) }
            val chip = GradientDrawable().apply {
                setColor(tint(0x26))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), tint(0x80))
            }
            right.addView(label(message, 14, WARNING, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(60)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                contentDescription = message
                background = RippleDrawable(
                    ColorStateList.valueOf(RIPPLE),
                    chip,
                    GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(16).toFloat() },
                )
                foreground = focusRing(radiusDp = 16)
                setOnClickListener { openAvailableUpdate(release) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        if (compact && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            val compactRight = column().apply {
                addView(space(8))
                addView(branding)
                addView(space(24))
                addView(right)
            }
            body.addView(row().apply {
                gravity = Gravity.TOP
                addView(card, LinearLayout.LayoutParams(0, -2, 1.6f))
                addView(space(16), LinearLayout.LayoutParams(dp(16), 1))
                addView(compactRight, LinearLayout.LayoutParams(0, -2, 1f))
            })
        } else if (!compact && wide) {
            // Both rows share column widths. The USB button starts at the wireless
            // card's top edge, independently of hero wrapping or font scaling.
            fun columns(first: View, second: View, stretchSecond: Boolean = false) = row().apply {
                gravity = Gravity.TOP
                addView(first, LinearLayout.LayoutParams(0, -2, 1.6f))
                addView(space(40), LinearLayout.LayoutParams(dp(40), 1))
                addView(second, LinearLayout.LayoutParams(0, if (stretchSecond) -1 else -2, 1f))
            }
            body.addView(columns(left, branding, true))
            body.addView(space(26))
            body.addView(columns(card, right))
        } else {
            if (!compact) {
                body.addView(left)
                body.addView(space(26))
            }
            body.addView(card)
            body.addView(space(26))
            body.addView(branding)
            body.addView(space(24))
            body.addView(right)
        }
        setupError?.let { body.addView(label(it, 16, WARNING).apply { setPadding(0, dp(16), 0, 0) }) }
        content.addView(body)
    }

    // Only the category scrolls, so the rail keeps showing where the driver is.
    private fun expandedSettingsShell(header: View, categoryScroll: ScrollView): LinearLayout = column().apply {
        setBackgroundColor(BG)
        setPadding(dp(32), dp(24), dp(32), 0)
        addView(header)
        addView(space(24))
        addView(reconnectBar(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        val split = row().apply { gravity = Gravity.TOP }
        // The rail scrolls on its own only when the window is too short for every destination.
        split.addView(ScrollView(this@DiPlayActivity).apply {
            addView(column().apply {
                setPadding(0, 0, 0, dp(12))
                addView(settingsRail())
            })
            settingsRailScroll = this
        },
            LinearLayout.LayoutParams(dp(SettingsLayoutPolicy.railWidthDp(resources.configuration.fontScale)), -2))
        split.addView(space(24), LinearLayout.LayoutParams(dp(24), 1))
        split.addView(categoryScroll, LinearLayout.LayoutParams(0, -1, 1f))
        addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun settingsRail(): LinearLayout = column().apply {
        background = rounded(SURFACE, BORDER)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        SettingsCategory.entries.forEach { category ->
            addView(settingsRailDestination(category), matchButton(0, 52).apply {
                bottomMargin = if (category == SettingsCategory.entries.last()) 0 else dp(8)
            })
        }
    }

    private fun settingsRailDestination(category: SettingsCategory): View {
        val selected = settingsCategory == category
        val title = settingsCategoryTitle(category)
        return row().apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isSelected = selected
            foreground = focusRing(12)
            contentDescription = getString(R.string.settings_open_category, title)
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(RIPPLE),
                GradientDrawable().apply {
                    setColor(if (selected) RAIL_SELECTED else Color.TRANSPARENT)
                    cornerRadius = dp(12).toFloat()
                    if (selected) setStroke(dp(1), RAIL_SELECTED_BORDER)
                },
                null,
            )
            setPadding(dp(8), 0, dp(12), 0)
            addView(View(this@DiPlayActivity).apply {
                background = GradientDrawable().apply {
                    setColor(if (selected) ACCENT else Color.TRANSPARENT)
                    cornerRadius = dp(2).toFloat()
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(4), dp(34)).apply { marginEnd = dp(10) })
            addView(ImageView(this@DiPlayActivity).apply {
                setImageResource(settingsCategoryIcon(category))
                imageTintList = ColorStateList.valueOf(if (selected) ACCENT else TEXT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(12) })
            addView(label(title, 16, if (selected) ACCENT else TEXT, true,
                centreGlyphs = usesChineseGlyphAlignment(resources.configuration.locales[0].language, title)),
                LinearLayout.LayoutParams(0, -1, 1f))
            setOnClickListener {
                openSettingsCategory(category)
            }
        }
    }

    private fun settingsCategoryIcon(category: SettingsCategory): Int = when (category) {
        SettingsCategory.OVERVIEW -> R.drawable.ic_dp_overview
        SettingsCategory.CONNECTION -> R.drawable.ic_dp_connection
        SettingsCategory.DISPLAY -> R.drawable.ic_dp_display
        SettingsCategory.AUDIO -> R.drawable.ic_dp_audio
        SettingsCategory.NAVIGATION -> R.drawable.ic_dp_navigation
        SettingsCategory.VEHICLE -> R.drawable.ic_dp_car
        SettingsCategory.DIAGNOSTICS -> R.drawable.ic_dp_diagnostics
        SettingsCategory.ADVANCED -> R.drawable.ic_dp_advanced
        SettingsCategory.LANGUAGE -> R.drawable.ic_dp_language
        SettingsCategory.ABOUT -> R.drawable.ic_dp_about
    }

    private fun settingsCategoryTitle(category: SettingsCategory): String = getString(when (category) {
        SettingsCategory.OVERVIEW -> R.string.settings_overview
        SettingsCategory.CONNECTION -> R.string.connection
        SettingsCategory.DISPLAY -> R.string.settings_display
        SettingsCategory.AUDIO -> R.string.audio
        SettingsCategory.NAVIGATION -> R.string.settings_navigation
        SettingsCategory.VEHICLE -> R.string.settings_vehicle
        SettingsCategory.DIAGNOSTICS -> R.string.diagnostics
        SettingsCategory.ADVANCED -> R.string.settings_advanced
        SettingsCategory.LANGUAGE -> R.string.language_section_title
        SettingsCategory.ABOUT -> R.string.about
    })

    private fun settingsCategoryContent(content: LinearLayout) {
        if (hostSettingsPage) {
            settingsPageTitle(content, getString(R.string.settings_advanced), getString(R.string.settings_browser_advanced_summary))
            content.addView(label(getString(R.string.settings_additional_save_hint), 14, MUTED))
            section(content, getString(R.string.settings_browser_video), R.drawable.ic_dp_advanced) { card ->
                card.addView(label(getString(R.string.settings_browser_next_connection_hint), 14, MUTED))
                BrowserAdvancedSettings.build(this, card,
                    choice = { parent, title, options, current, save ->
                        choice(parent, title, options, current, reconnects = false, save = save)
                    },
                    toggle = { parent, title, description, value, save -> toggle(parent, title, description, value, save = save); Unit },
                    reconnectNeeded = ::markReconnectNeeded,
                )
            }
            renderSections(content, BrowserAdvancedSettings.sections)
            return
        }
        when (settingsCategory) {
            SettingsCategory.OVERVIEW -> settingsOverview(content)
            SettingsCategory.CONNECTION -> connectionSettings(content)
            SettingsCategory.DISPLAY -> displaySettings(content)
            SettingsCategory.AUDIO -> audioSettings(content)
            SettingsCategory.NAVIGATION -> navigationSettings(content)
            SettingsCategory.VEHICLE -> vehicleSettings(content)
            SettingsCategory.DIAGNOSTICS -> diagnosticsSettings(content)
            SettingsCategory.ADVANCED -> advancedSettings(content)
            SettingsCategory.LANGUAGE -> {
                settingsPageTitle(content, getString(R.string.language_section_title), getString(R.string.settings_language_summary))
                renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.LANGUAGE))
            }
            SettingsCategory.ABOUT -> about(content)
        }
    }

    private fun settingsOverview(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.settings_overview), getString(R.string.settings_overview_subtitle))
        val readiness = card().apply {
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        readinessCard = readiness
        renderedReadiness = null
        refreshReadiness()
        content.addView(readiness, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        content.addView(button(getString(R.string.setup_guide), false) { openSetupGuide(fromSettings = true) },
            LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(6) })
        content.addView(label(getString(R.string.setup_guide_description), 14, MUTED).apply {
            setPadding(0, 0, 0, dp(20))
        })

        val destinations = listOf(
            SettingsCategory.CONNECTION to R.string.settings_connection_summary,
            SettingsCategory.DISPLAY to R.string.settings_display_summary,
            SettingsCategory.AUDIO to R.string.settings_audio_summary,
            SettingsCategory.NAVIGATION to R.string.settings_navigation_summary,
            SettingsCategory.VEHICLE to R.string.settings_vehicle_summary,
            SettingsCategory.LANGUAGE to R.string.settings_language_summary,
            SettingsCategory.ABOUT to R.string.about_diplay,
            SettingsCategory.DIAGNOSTICS to R.string.settings_diagnostics_summary,
            SettingsCategory.ADVANCED to R.string.settings_advanced_subtitle,
        )
        val categoryGap = dp(SETTINGS_BLOCK_GAP_DP)
        val twoColumns = isExpandedSettingsLayout && resources.configuration.let {
            SettingsLayoutPolicy.overviewHasTwoColumns(it.screenWidthDp, it.fontScale)
        }
        if (twoColumns) {
            val columns = row().apply { gravity = Gravity.TOP }
            val setup = column()
            setup.addView(settingsSectionHeading(R.string.settings_your_setup))
            destinations.forEach { item ->
                setup.addView(settingsSummaryCard(item.first, getString(item.second)),
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = categoryGap })
            }
            columns.addView(setup, LinearLayout.LayoutParams(0, -2, 1f))
            columns.addView(space(14), LinearLayout.LayoutParams(dp(14), 1))
            val quick = column()
            quick.addView(settingsSectionHeading(R.string.settings_quick_settings))
            quick.addView(quickSettingsCard())
            columns.addView(quick, LinearLayout.LayoutParams(0, -2, 1f))
            content.addView(columns, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        } else {
            content.addView(settingsSectionHeading(R.string.settings_your_setup))
            destinations.forEach { item ->
                content.addView(settingsSummaryCard(item.first, getString(item.second)),
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = categoryGap })
            }
            content.addView(settingsSectionHeading(R.string.settings_quick_settings).apply { setPadding(0, dp(10), 0, dp(8)) })
            content.addView(quickSettingsCard(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        }

        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.OVERVIEW))
    }

    private fun currentReadiness() = SettingsReadiness.of(
        setupError = setupError != null,
        active = CarPlayBackgroundSession.active,
        running = CarPlayBackgroundSession.hasSession(),
        wireless = AirPlayPersistence.loadWirelessEnabled(this),
        phoneChosen = DiPlayPreferences.phoneAddress(this) != null,
        hotspotSetupNeeded = AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            carHotspotDetailsMissing(),
    )

    private fun refreshReadiness() {
        val card = readinessCard ?: return
        val state = currentReadiness()
        if (state == renderedReadiness) return
        renderedReadiness = state
        card.removeAllViews()
        val title = getString(when (state) {
            SettingsReadiness.SETUP_ERROR, SettingsReadiness.HOTSPOT_SETUP -> R.string.setup_needs_attention
            SettingsReadiness.CONNECTED -> R.string.carplay_connected
            SettingsReadiness.CONNECTING -> R.string.connecting_to_your_iphone
            SettingsReadiness.CHOOSE_IPHONE -> R.string.settings_choose_iphone_title
            SettingsReadiness.READY_WIRELESS, SettingsReadiness.READY_USB -> R.string.ready
        })
        val detail = when (state) {
            SettingsReadiness.SETUP_ERROR -> setupError.orEmpty()
            SettingsReadiness.HOTSPOT_SETUP -> getString(R.string.save_the_name_and_password_from_the_car_s_hotspot_settings)
            SettingsReadiness.CONNECTED -> getString(R.string.settings_ready_connected)
            SettingsReadiness.CONNECTING -> getString(R.string.settings_connecting_description)
            SettingsReadiness.CHOOSE_IPHONE -> getString(R.string.settings_choose_iphone_description)
            SettingsReadiness.READY_WIRELESS -> getString(R.string.settings_ready_wireless, DiPlayPreferences.phoneName(this))
            SettingsReadiness.READY_USB -> getString(R.string.settings_ready_usb)
        }
        val tint = when {
            state.needsAction -> WARNING
            state == SettingsReadiness.CONNECTED -> READY
            else -> TEXT
        }
        card.addView(label(title, 22, tint, true))
        card.addView(label(detail, 15, MUTED).apply { setPadding(0, dp(6), 0, 0) })
        when (state) {
            SettingsReadiness.CHOOSE_IPHONE -> card.addView(button(getString(R.string.settings_choose_iphone_action), true) {
                choosePhone()
            }, matchButton(12, 56))
            SettingsReadiness.SETUP_ERROR, SettingsReadiness.HOTSPOT_SETUP -> card.addView(button(getString(R.string.open_connection_setup), true) {
                openConnectionSetupFromSettings()
            }, matchButton(12, 56))
            else -> Unit
        }
    }

    private fun quickSettingsCard(): LinearLayout = card().also(::buildQuickSettings).also(::normalizeSpacing)

    private fun buildQuickSettings(card: LinearLayout): Unit = card.run {
        toggle(this, getString(R.string.connect_when_diplay_opens),
            getString(R.string.default_connection_description),
            DiPlayPreferences.autoConnect(this@DiPlayActivity)) { DiPlayPreferences.saveAutoConnect(this@DiPlayActivity, it) }
        if (!AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) {
        appearanceControl(this)
        toggle(this, getString(R.string.full_screen), getString(R.string.settings_full_screen_description),
            AirPlayPersistence.loadHideTopBar(this@DiPlayActivity) && AirPlayPersistence.loadHideBottomBar(this@DiPlayActivity)) { enabled ->
            AirPlayPersistence.saveHideTopBar(this@DiPlayActivity, enabled)
            AirPlayPersistence.saveHideBottomBar(this@DiPlayActivity, enabled)
            applyFullscreenMode()
        }
        toggle(this, getString(R.string.report_location_to_iphone),
            "${getString(R.string.location_reporting_reconnects)} ${getString(R.string.sends_precise_android_location_as_carplay_gps_data_when_th)}",
            AirPlayPersistence.loadLocationReportingEnabled(this@DiPlayActivity), save = ::onLocationReportingChanged)
        }
        Unit
    }

    private fun openSettingsCategory(category: SettingsCategory) {
        setSearchKeyboard(settingsSearchBox, false)
        clearSettingsSearchState()
        settingsCategory = category
        render()
    }

    private fun settingsSectionHeading(title: Int) = label(getString(title), 22, TEXT, true).apply {
        setPadding(0, 0, 0, dp(10))
    }

    private fun settingsSummaryCard(category: SettingsCategory, summary: String): LinearLayout = card().apply {
        val warning = category == SettingsCategory.ADVANCED
        setPadding(dp(24), dp(10), dp(24), dp(10))
        isClickable = true
        isFocusable = true
        foreground = android.graphics.drawable.LayerDrawable(arrayOf(
            android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null),
            focusRing((layoutCornerRadius() * 1.35f / resources.displayMetrics.density).roundToInt())))
        contentDescription = getString(R.string.settings_open_category, settingsCategoryTitle(category))
        addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@DiPlayActivity).apply {
                setImageResource(settingsCategoryIcon(category))
                imageTintList = ColorStateList.valueOf(if (warning) WARNING else ACCENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(20) })
            addView(column().apply {
                addView(label(settingsCategoryTitle(category), 17, if (warning) WARNING else TEXT, true))
                addView(label(summary, 13, MUTED).apply { setPadding(0, dp(3), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        setOnClickListener { openSettingsCategory(category) }
    }

    private fun settingsPageTitle(content: LinearLayout, title: String, subtitle: String) {
        content.addView(label(title, if (isExpandedSettingsLayout) 34 else 26, TEXT, true))
        content.addView(label(subtitle, 16, MUTED).apply { setPadding(0, dp(6), 0, dp(20)) })
    }

    private fun connectionSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.connection), getString(R.string.settings_connection_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.CONNECTION))
    }

    private fun displaySettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.settings_display), getString(R.string.settings_display_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.DISPLAY))
    }

    private fun nightModeLabels() = CarPlayNightMode.entries.map { mode ->
        getString(when (mode) {
            CarPlayNightMode.SYSTEM -> R.string.carplay_night_system
            CarPlayNightMode.AMBIENT -> R.string.carplay_night_ambient
            CarPlayNightMode.DAY -> R.string.carplay_night_day
            CarPlayNightMode.NIGHT -> R.string.carplay_night_night
            CarPlayNightMode.SCHEDULE -> R.string.carplay_night_schedule
        })
    }

    private fun appearanceControl(parent: LinearLayout) {
        val modes = CarPlayNightMode.entries
        choice(parent, getString(R.string.carplay_night_mode), nightModeLabels(),
            modes.indexOf(AirPlayPersistence.loadCarPlayNightMode(this)), reconnects = false) { index ->
            AirPlayPersistence.saveCarPlayNightMode(this, modes[index])
        }
    }

    private fun audioSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.audio), getString(R.string.settings_audio_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.AUDIO))
    }

    private fun navigationSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.settings_navigation), getString(R.string.settings_navigation_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.NAVIGATION))
        // The BYD card is hidden without its receiver; say so instead of leaving a gap.
        if (!BydOutputSettings.available(this) && !AirPlayPersistence.isPhoneBrowserMode(this)) {
            content.addView(label(getString(R.string.settings_byd_navigation_unavailable), 15, MUTED).apply {
                setPadding(dp(4), 0, dp(4), dp(SETTINGS_BLOCK_GAP_DP))
            })
        }
    }

    private fun vehicleSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.settings_vehicle), getString(R.string.settings_vehicle_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.VEHICLE))
        section(content, getString(R.string.settings_advanced), R.drawable.ic_dp_advanced) { card ->
            card.addView(label(getString(R.string.settings_vehicle_description), 16, MUTED))
            card.addView(button(getString(R.string.settings_open_advanced), false) {
                settingsCategory = SettingsCategory.ADVANCED
                render()
            }, matchButton(14, 56))
        }
    }

    private fun diagnosticsSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.diagnostics), getString(R.string.settings_diagnostics_summary))
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.DIAGNOSTICS))
    }

    internal data class SettingsSearchResult(val title: String, val category: SettingsCategory)

    // Renders every category into a detached view and records what the builders label.
    // render() afterwards replaces every widget reference those detached builds assigned.
    // ponytail: indexes the default state only; controls behind an expander (vehicle data) are not found.
    private fun buildSettingsSearchIndex(): List<SettingsSearchResult> {
        val selected = settingsCategory
        // Category names first, so a card that only links to a category cannot claim its name.
        val categories = if (hostSettingsPage) listOf(SettingsCategory.ADVANCED) else
            SettingsCategory.entries.filter { it != SettingsCategory.OVERVIEW } + listOf(SettingsCategory.OVERVIEW)
        val index = categories.associateByTo(linkedMapOf(), ::settingsCategoryTitle)
        try {
            for (category in categories) {
                settingsCategory = category
                val titles = mutableListOf(settingsCategoryTitle(category))
                searchIndexSink = titles
                settingsCategoryContent(column())
                titles.forEach { index.putIfAbsent(it, category) }
            }
        } finally {
            searchIndexSink = null
            settingsCategory = selected
        }
        render()
        return index.map { SettingsSearchResult(it.key, it.value) }
    }

    private fun searchSettings(index: List<SettingsSearchResult>, query: String): List<SettingsSearchResult> {
        val words = query.trim().lowercase(Locale.getDefault()).split(Regex("\\s+")).filter(String::isNotEmpty)
        if (words.isEmpty()) return emptyList()
        return index.filter { result ->
            val haystack = "${result.title} ${settingsCategoryTitle(result.category)}".lowercase(Locale.getDefault())
            words.all(haystack::contains)
        }
    }

    private fun openSearchResult(result: SettingsSearchResult) {
        setSearchKeyboard(settingsSearchBox, false)
        clearSettingsSearchState()
        openSettingsCategory(result.category)
        val scroll = rootScroll ?: return
        val match = descendants(scroll).filterIsInstance<TextView>().firstOrNull {
            it.text.toString() == result.title || it.text.startsWith(result.title + VALUE_SEPARATOR)
        } ?: return
        val target = generateSequence<View>(match) { it.parent as? View }.firstOrNull { it.isClickable } ?: match
        scroll.doOnLayout {
            var top = 0
            var view: View? = target
            while (view != null && view !== scroll) { top += view.top; view = view.parent as? View }
            scroll.smoothScrollTo(0, (top - dp(24)).coerceAtLeast(0))
            target.requestFocus()
            target.isPressed = true
            handler.postDelayed({ target.isPressed = false }, SEARCH_HIGHLIGHT_MILLIS)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    /**
     * The settings header search box; matches drop down under it as the driver types.
     * The index is built before expanding the field, so typing keeps the same editor
     * and keyboard input connection.
     */
    private fun settingsSearchField(compact: Boolean): EditText = SettingsSearchEditText(this).apply {
        settingsSearchBox = this
        setSingleLine()
        hint = getString(R.string.settings_search_hint)
        contentDescription = getString(R.string.settings_search)
        textSize = if (compact) 16f else 18f
        setTextColor(TEXT)
        setHintTextColor(MUTED)
        // The editor scrolls long text sideways and its drawing canvas scrolls with it, but Android
        // draws the background unscrolled. The icon and focus ring live there, so they stay put
        // without compensating for scroll or for the text's vertical centring.
        val iconSize = headerIconSize(compact)
        val icon = getDrawable(R.drawable.ic_dp_search)?.mutate()?.apply { setTint(MUTED) }
        background = android.graphics.drawable.LayerDrawable(
            listOfNotNull(buttonShape(BUTTON, BORDER), icon, buttonFocusRing()).toTypedArray(),
        ).apply {
            if (icon != null) {
                setLayerGravity(1, Gravity.START or Gravity.CENTER_VERTICAL)
                setLayerSize(1, iconSize, iconSize)
                setLayerInsetRelative(1, dp(16), 0, 0, 0)
            }
        }
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        includeFontPadding = false
        setPaddingRelative(dp(16) + if (icon != null) iconSize + dp(10) else 0, 0, dp(16), 0)
        inputType = android.text.InputType.TYPE_CLASS_TEXT
        // Landscape head units would otherwise cover the results with a full-screen editor.
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        // Touch focus waits for a tap, so opening settings never focuses the box or raises the keyboard.
        isFocusableInTouchMode = settingsSearchRestoreFocus
        setText(settingsSearchQuery)
        setSelection(text.length)
        setOnClickListener {
            if (!isFocusableInTouchMode) {
                isFocusableInTouchMode = true
                requestFocus()
                setSearchKeyboard(this, true)
            }
            showSettingsSearchResults()
        }
        setOnFocusChangeListener { _, focused -> if (focused) showSettingsSearchResults() }
        setOnEditorActionListener { _, actionId, event ->
            val search = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (!search) return@setOnEditorActionListener false
            if (event == null || event.action == KeyEvent.ACTION_DOWN) settingsSearchResults().firstOrNull()?.let(::openSearchResult)
            true
        }
        doAfterTextChanged { onSettingsSearchChanged(this) }
        // The keyboard resizes the window, not this field, so follow window layouts. A listener added
        // here would join the window's observer and outlive every rebuilt field; register it only
        // while this field is attached.
        val followWindow = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            if (settingsSearchBox === this && settingsSearchPopup?.isShowing == true) {
                positionSettingsSearchResults(this, settingsSearchPopup!!)
            }
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = view.viewTreeObserver.addOnGlobalLayoutListener(followWindow)
            override fun onViewDetachedFromWindow(view: View) = view.viewTreeObserver.removeOnGlobalLayoutListener(followWindow)
        })
        if (settingsSearchRestoreFocus) {
            settingsSearchRestoreFocus = false
            post {
                if (settingsSearchBox !== this) return@post
                requestFocus()
                setSearchKeyboard(this, true)
                showSettingsSearchResults()
            }
        }
    }

    private fun onSettingsSearchChanged(box: EditText) {
        if (box !== settingsSearchBox) return
        settingsSearchQuery = box.text.toString()
        if (settingsSearchQuery.isEmpty()) {
            // Keep this search's index when the query is cleared. Closing search invalidates it.
            settingsSearchPopup?.dismiss()
            return
        }
        if (settingsSearchIndex != null) {
            showSettingsSearchResults()
            return
        }
        if (settingsSearchIndexing) return
        settingsSearchIndexing = true
        // Not from inside the text watcher: indexing replaces this box.
        handler.post {
            settingsSearchIndexing = false
            if (page != "settings" || settingsSearchQuery.isEmpty() || settingsSearchIndex != null) return@post
            settingsSearchRestoreFocus = true
            settingsSearchIndex = buildSettingsSearchIndex()
        }
    }

    private fun settingsSearchResults(): List<SettingsSearchResult> =
        settingsSearchIndex?.let { searchSettings(it, settingsSearchQuery) }.orEmpty()

    private fun showSettingsSearchResults() {
        val box = settingsSearchBox ?: return
        if (settingsSearchIndex == null || settingsSearchQuery.isBlank() || !box.isAttachedToWindow) {
            settingsSearchPopup?.dismiss()
            return
        }
        val results = settingsSearchResults()
        val list = column().apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        if (results.isEmpty()) {
            list.addView(label(getString(R.string.settings_search_empty), 15, MUTED).apply {
                setPadding(dp(12), dp(12), dp(12), dp(12))
            })
        }
        results.forEach { list.addView(settingsSearchRow(it)) }
        val existing = settingsSearchPopup?.takeIf { it.isShowing }
        val scroll = (existing?.contentView as? ScrollView) ?: ScrollView(this)
        scroll.removeAllViews()
        scroll.addView(list)
        if (existing != null) {
            positionSettingsSearchResults(box, existing)
            return
        }
        settingsSearchPopup = PopupWindow(scroll, box.width, 0, false).apply {
            setBackgroundDrawable(rounded(SURFACE, BORDER))
            elevation = dp(8).toFloat()
            // Tapping elsewhere closes the list and keeps the query; tapping the box reopens it.
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            // The list is placed in screen coordinates. Android 10 made this call public; before it the
            // same switch is setLayoutInScreenEnabled, and calling the new name stops the app.
            if (Build.VERSION.SDK_INT >= 29) setIsLaidOutInScreen(true)
            else runCatching {
                PopupWindow::class.java.getMethod("setLayoutInScreenEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(this, true)
            }
            positionSettingsSearchResults(box, this)
        }
    }

    private fun positionSettingsSearchResults(box: EditText, popup: PopupWindow) {
        val visible = android.graphics.Rect()
        box.getWindowVisibleDisplayFrame(visible)
        val location = IntArray(2)
        box.getLocationOnScreen(location)
        val top = location[1] + box.height + dp(SETTINGS_SEARCH_RESULTS_GAP_DP)
        val width = minOf(box.width, visible.width())
        val maxHeight = minOf(
            visible.bottom - top,
            dp(if (resources.configuration.screenHeightDp < 600)
                SETTINGS_SEARCH_RESULTS_SHORT_HEIGHT_DP else SETTINGS_SEARCH_RESULTS_HEIGHT_DP),
        )
        // Never let Android flip the list above its anchor and cover the field.
        if (width <= 0 || maxHeight <= 0) {
            popup.dismiss()
            return
        }
        val left = location[0].coerceIn(visible.left, visible.right - width)
        val content = popup.contentView
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        val height = content.measuredHeight.coerceIn(1, maxHeight)
        if (popup.isShowing) {
            popup.update(left, top, width, height)
        } else {
            popup.width = width
            popup.height = height
            popup.showAtLocation(box.rootView, Gravity.TOP or Gravity.LEFT, left, top)
        }
    }

    private fun settingsSearchRow(result: SettingsSearchResult): View = column().apply {
        val category = settingsCategoryTitle(result.category)
        isClickable = true
        isFocusable = true
        contentDescription = "${result.title}, $category"
        foreground = android.graphics.drawable.LayerDrawable(arrayOf(
            android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null), focusRing(12)))
        minimumHeight = dp(56)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(label(result.title, 17, TEXT, true))
        addView(label(category, 13, MUTED))
        setOnClickListener { openSearchResult(result) }
    }

    private fun closeSettingsSearch() {
        val box = settingsSearchBox
        setSearchKeyboard(box, false)
        clearSettingsSearchState()
        box?.clearFocus()
        render()
        descendants(window.decorView).firstOrNull { it.tag == SETTINGS_SEARCH_BUTTON_TAG }?.requestFocus()
    }

    private fun clearSettingsSearchState() {
        settingsSearchQuery = ""
        settingsSearchExpanded = false
        settingsSearchIndex = null
        settingsSearchRestoreFocus = false
        settingsSearchPopup?.dismiss()
    }

    private fun setSearchKeyboard(view: View?, show: Boolean) {
        view ?: return
        val keyboard = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (show) keyboard.showSoftInput(view, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        else keyboard.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun advancedSettings(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.settings_advanced), getString(R.string.settings_advanced_subtitle))
        val caution = card().apply {
            addView(label(getString(R.string.settings_advanced_caution_title), 18, WARNING, true))
            addView(label(getString(R.string.settings_advanced_caution_description), 14, MUTED).apply {
                setPadding(0, dp(6), 0, 0)
            })
        }
        content.addView(caution, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        renderSections(content, SettingsInformationArchitecture.sectionsByCategory.getValue(SettingsCategory.ADVANCED))
        if (!AirPlayPersistence.isPhoneBrowserMode(this)) advancedVehicleDataSettings(content)
    }

    private fun advancedVehicleDataSettings(content: LinearLayout) {
        section(content, getString(R.string.settings_vehicle), R.drawable.ic_dp_dashboard) { card ->
            card.addView(button(getString(if (bydVehicleAdvancedExpanded)
                R.string.hide_advanced_vehicle_data else R.string.advanced_vehicle_data), false) {
                bydVehicleAdvancedExpanded = !bydVehicleAdvancedExpanded
                render()
            }, matchButton(0, 56))
            if (bydVehicleAdvancedExpanded) {
                advancedVehicleData(card)
                if (!BydOutputSettings.available(this)) clusterSongSwitch(card)
            }
        }
    }

    private fun renderSections(
        content: LinearLayout,
        sections: Set<SettingsSection>,
    ) {
        val previous = settingsSectionFilter
        settingsSectionFilter = if (hostSettingsPage) CarPlaySettingsNavigation.additionalSections(sections) else sections
        try {
            allSettingsSections(content)
        } finally {
            settingsSectionFilter = previous
        }
    }

    private fun allSettingsSections(content: LinearLayout) {
        filteredSection(content, SettingsSection.CARPLAY_CONTROLS,
            getString(R.string.carplay_controls), R.drawable.ic_dp_controls) { card ->
            if (!AirPlayPersistence.isPhoneBrowserMode(this)) {
            val gestureFingers = listOf(2, 3, 4)
            choice(card, getString(R.string.settings_gesture_fingers_label),
                gestureFingers.map { if (it == 0) getString(R.string.settings_gesture_disabled) else getString(R.string.settings_gesture_fingers_option, it) },
                gestureFingers.indexOf(AirPlayPersistence.loadSettingsGestureFingers(this)).coerceAtLeast(0),
                reconnects = false) {
                AirPlayPersistence.saveSettingsGestureFingers(this, gestureFingers[it])
            }
            card.addView(label(getString(R.string.settings_gesture_fingers_hint), 14, MUTED).apply {
                setPadding(0, dp(10), 0, 0)
            })
            }
            val drivingSideHint = getString(R.string.place_carplay_s_controls_closer_to_the_driver) +
                if (hostSettingsPage) "\n" + getString(R.string.settings_browser_next_connection_hint) else ""
            toggle(card, getString(R.string.right_hand_drive), drivingSideHint, AirPlayPersistence.loadRightHandDrive(this)) {
                AirPlayPersistence.saveRightHandDrive(this, it)
                markReconnectNeeded()
            }
        }
        filteredSection(content, SettingsSection.WHEEL_KEYS,
            getString(R.string.settings_wheel_keys), R.drawable.ic_dp_controls, ::wheelKeysSettings)
        filteredSection(content, SettingsSection.CONNECTION_SETUP,
            getString(R.string.connection_setup), R.drawable.ic_dp_connection) { card ->
            card.addView(label(getString(R.string.choose_how_to_connect_follow_the_setup_steps_and_save_your), 16, MUTED))
            card.addView(button(getString(R.string.open_connection_setup), false, ::openConnectionSetupFromSettings), matchButton(12, 60))
            card.addView(space(12))
            // Also here, not only in the CarPlay menu: with the CH341 removed CarPlay cannot connect,
            // so that menu could not be reached to switch back (#696).
            val mfiTargets = listOf(MfiTarget.LOCAL, MfiTarget.USB_CH341)
            val storedMfiTarget = AirPlayPersistence.loadMfiTarget(this)
            if (storedMfiTarget in mfiTargets) {
                choice(card, getString(R.string.mfi_certificate_signing_target), listOf(
                    getString(R.string.local_offline),
                    getString(R.string.usb_ch341),
                ), mfiTargets.indexOf(storedMfiTarget)) { index ->
                    val target = mfiTargets[index]
                    AirPlayPersistence.saveMfiTarget(this, target)
                    setupError = runCatching { DiPlayBootstrap.ensure(this, target) }.exceptionOrNull()?.let {
                        android.util.Log.e("DiPlaySetup", "CarPlay authentication could not be loaded", it)
                        getString(R.string.setup_error_auth)
                    }
                }
                card.addView(label(getString(R.string.settings_mfi_target_description), 14, MUTED))
            }
        }
        filteredSection(content, SettingsSection.TESLA_BROWSER,
            getString(R.string.settings_tesla_browser), R.drawable.ic_dp_connection) { card ->
            val phoneBrowser = AirPlayPersistence.isPhoneBrowserMode(this)
            if (phoneBrowser) {
                teslaBrowserLinkSettings(card)
                hotspotAddressSettings(card)
            }
        }
        filteredSection(content, SettingsSection.DIAGNOSTICS,
            getString(R.string.diagnostics), R.drawable.ic_dp_diagnostics) { card ->
            exportButton = button(if (exportInProgress) getString(R.string.saving_report) else getString(R.string.save_diagnostic_report), false) {
                saveReportToDownloads()
            }.apply { isEnabled = !exportInProgress }
            card.addView(exportButton, matchButton(10, 60))
            card.addView(button(getString(R.string.choose_save_location), false) { chooseReportDestination() }, matchButton(10, 60))
            card.addView(button(getString(R.string.settings_report_on_phone), false) { openBackup(SettingsCategory.DIAGNOSTICS) }, matchButton(10, 60))
            val destination = getString(R.string.reports_save_to_downloads_diplay)
            card.addView(label(destination + getString(R.string.nothing_is_sent_automatically_protocol_payloads_and_creden), 14, MUTED).apply { setPadding(0, dp(12), 0, 0) })
            toggle(card, getString(R.string.settings_fps_counter), getString(R.string.settings_fps_counter_description),
                AirPlayPersistence.loadFpsCounter(this)) { AirPlayPersistence.saveFpsCounter(this, it) }
        }
        filteredSection(content, SettingsSection.AUTOMATIC_CONNECTION,
            getString(R.string.automatic_connection), R.drawable.ic_dp_automation) { card ->
            toggle(card, getString(R.string.connect_when_diplay_opens), getString(R.string.default_connection_description), DiPlayPreferences.autoConnect(this)) { DiPlayPreferences.saveAutoConnect(this, it) }
            toggle(card, getString(R.string.connect_when_iphone_bluetooth_connects),
                getString(R.string.connect_when_iphone_bluetooth_connects_description),
                DiPlayPreferences.connectOnPhoneBluetooth(this)) { enabled ->
                DiPlayPreferences.saveConnectOnPhoneBluetooth(this, enabled)
                if (enabled && Build.VERSION.SDK_INT >= 31 &&
                    checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    bluetoothAutoConnectPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                } else if (enabled && DiPlayPreferences.phoneAddress(this) == null) choosePhone()
            }
            val connectionModes = DefaultConnectionMode.entries
            choice(card, getString(R.string.default_connection_mode), listOf(
                getString(R.string.default_connection_last_used),
                getString(R.string.default_connection_wireless),
                getString(R.string.default_connection_usb)
            ), connectionModes.indexOf(DiPlayPreferences.defaultConnectionMode(this)), reconnects = false) {
                DiPlayPreferences.saveDefaultConnectionMode(this, connectionModes[it])
            }
            // Starting with the car, USB prompts and ADB grants belong to a head unit; a phone connects wirelessly.
            if (!AirPlayPersistence.isPhoneBrowserMode(this)) {
                if (!hostSettingsPage) adbToggle(card, R.string.open_after_the_car_starts,
                    R.string.availability_depends_on_your_head_unit_s_startup_settings,
                    read = { AirPlayPersistence.loadAutoStartOnBoot(this) },
                    needsAdb = { CarHotspotSettings.enabled(this) &&
                        AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL },
                    permissions = { listOf(CarHotspotSetup.Permission.BOOT_LAUNCH) }) {
                    AirPlayPersistence.saveAutoStartOnBoot(this, it)
                }
                val autoConfirmActive = UsbPermissionSetup.Permission.ACCESSIBILITY.granted(this)
                toggle(
                    card,
                    getString(R.string.usb_auto_confirm_title),
                    getString(R.string.usb_auto_confirm_subtitle),
                    autoConfirmActive,
                ) { enabled ->
                    if (enabled) promptEnableUsbAutoConfirm()
                    else {
                        if (!UsbAutoConfirmService.openSettings(this)) toast(getString(R.string.wheel_keys_no_settings))
                        render()
                    }
                }
                if (!autoConfirmActive) {
                    card.addView(
                        button(
                            getString(R.string.btn_auto_apply_permissions),
                            true,
                        ) {
                            autoApplyPermissions()
                        },
                        matchButton(8, 54),
                    )
                } else {
                    card.addView(label(getString(R.string.usb_auto_confirm_active_hint), 14, READY).apply {
                        setPadding(0, dp(4), 0, dp(8))
                    })
                }
            }
            card.addView(button(getString(R.string.boot_start_repair), false) { repairBootStart() }, matchButton(6, 56))
            card.addView(label(getString(R.string.boot_start_repair_desc), 14, MUTED).apply { setPadding(0, dp(8), 0, dp(6)) })
            card.addView(button(chooseIphoneTitle(), false) { choosePhone() }, matchButton(12, 60))
        }
        filteredSection(content, SettingsSection.USB_CONNECTION,
            getString(R.string.settings_usb_connection), R.drawable.ic_dp_connection) { card ->
            val currents = UsbChargingCurrent.entries
            choice(card, getString(R.string.settings_usb_charging), listOf(
                getString(R.string.settings_usb_charging_normal),
                getString(R.string.settings_usb_charging_reduced),
                getString(R.string.settings_usb_charging_low),
            ), currents.indexOf(AirPlayPersistence.loadUsbChargingCurrent(this)), reconnects = false) {
                AirPlayPersistence.saveUsbChargingCurrent(this, currents[it])
                if (!AirPlayPersistence.loadWirelessEnabled(this)) markReconnectNeeded()
            }
            card.addView(label(getString(R.string.settings_usb_charging_description), 14, MUTED))
        }
        if (showsSection(SettingsSection.BYD_ADB)) bydAdbSettings(content)
        filteredSection(content, SettingsSection.DISPLAY_AND_PERFORMANCE,
            getString(R.string.display_and_performance), R.drawable.ic_dp_display) { card ->
            val appearances = AppAppearance.entries
            choice(
                card,
                getString(R.string.settings_app_appearance),
                listOf(
                    getString(R.string.settings_app_appearance_dark),
                    getString(R.string.settings_app_appearance_light),
                    getString(R.string.settings_app_appearance_auto),
                ),
                appearances.indexOf(AirPlayPersistence.loadAppAppearance(this)),
                reconnects = false,
            ) { index ->
                AirPlayPersistence.saveAppAppearance(this, appearances[index])
                rememberLaunchAppearance()
                handler.post { checkForAppearanceChange() }
            }
            card.addView(label(getString(R.string.settings_app_appearance_description), 14, MUTED))
            val nightModes = CarPlayNightMode.entries
            val nightMode = AirPlayPersistence.loadCarPlayNightMode(this)
            val ambientControls = column().apply {
                visibility = if (nightMode == CarPlayNightMode.AMBIENT) View.VISIBLE else View.GONE
            }
            val scheduleControls = column().apply {
                visibility = if (nightMode == CarPlayNightMode.SCHEDULE) View.VISIBLE else View.GONE
            }
            choice(
                card,
                getString(R.string.carplay_night_mode),
                nightModeLabels(),
                nightModes.indexOf(nightMode),
                reconnects = false,
            ) { index ->
                AirPlayPersistence.saveCarPlayNightMode(this, nightModes[index])
                ambientControls.visibility = if (nightModes[index] == CarPlayNightMode.AMBIENT) View.VISIBLE else View.GONE
                scheduleControls.visibility = if (nightModes[index] == CarPlayNightMode.SCHEDULE) View.VISIBLE else View.GONE
                handler.post(::checkForAppearanceChange)
            }
            val sentenceSeparator = if (resources.configuration.locales[0].language == "zh") "" else " "
            card.addView(label(getString(R.string.carplay_night_hint) + sentenceSeparator +
                getString(R.string.carplay_night_time_note), 14, MUTED).apply {
                setPadding(0, 0, 0, dp(18))
            })
            ambientControls.addView(label(getString(R.string.carplay_night_ambient_hint), 14, MUTED).apply {
                setPadding(0, 0, 0, dp(18))
            })
            ambientLightThresholdControl(ambientControls)
            nightDelaySettingControl(ambientControls, R.string.ambient_delay_title, R.string.ambient_delay_hint,
                0..60, 2, R.string.ambient_delay_summary, { AirPlayPersistence.loadAmbientDelaySeconds(this) },
                save = { AirPlayPersistence.saveAmbientDelaySeconds(this, it) })
            card.addView(ambientControls)
            scheduleControls.addView(label(getString(R.string.carplay_night_schedule_hint), 14, MUTED).apply {
                setPadding(0, 0, 0, dp(18))
            })
            scheduleTimeControl(scheduleControls, start = true)
            scheduleTimeControl(scheduleControls, start = false)
            card.addView(scheduleControls)
            card.addView(button(getString(R.string.picture_adjustments), false) {
                OwnScreenStart.start(this, Intent(this, CarPlayHostActivity::class.java)
                    .putExtra("picture_controls", true).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }, matchButton(0, 56).apply { bottomMargin = dp(24) })
            if (!hostSettingsPage) {
                carPlaySizeControl(card)
                resolutionSettingControl(
                    card, R.string.resolution, R.string.custom_resolution_hint,
                    CarPlayDisplayScale.MIN_PERCENT..CarPlayDisplayScale.MAX_PERCENT, 100,
                    R.string.custom_resolution_summary,
                    { AirPlayPersistence.loadDisplayScalePercent(this) }, reconnects = true,
                    save = { AirPlayPersistence.saveDisplayScalePercent(this, it) },
                )
                choice(card, getString(R.string.frame_rate), listOf(getString(R.string.s_30_fps_lighter_load), getString(R.string.s_60_fps_smoother_motion)), if (AirPlayPersistence.loadFps(this) == 60) 1 else 0) { AirPlayPersistence.saveFps(this, if (it == 1) 60 else 30) }
                carPlayDockControl(card)
                addSystemBarControls(
                    hideTopBar = AirPlayPersistence.loadHideTopBar(this),
                    hideBottomBar = AirPlayPersistence.loadHideBottomBar(this),
                    onHideTopBarChanged = { AirPlayPersistence.saveHideTopBar(this, it) },
                    onHideBottomBarChanged = { AirPlayPersistence.saveHideBottomBar(this, it) },
                ) { label, checked, onChanged ->
                    toggle(card, getString(label), getString(R.string.hide_the_car_s_system_bars_while_carplay_is_open), checked, save = onChanged)
                }
            }
            toggle(card, getString(R.string.adapt_pip_resolution), getString(R.string.adapt_pip_resolution_description), AirPlayPersistence.loadAdaptPipResolution(this)) {
                AirPlayPersistence.saveAdaptPipResolution(this, it)
            }
            card.addView(button("${getString(R.string.settings_interface_size)} · ${InterfaceSize.displayName(this, InterfaceSize.preference(this))}", false) {
                InterfaceSize.showPicker(this)
            }, matchButton(12, 60))
            card.addView(label(getString(R.string.settings_interface_size_hint), 14, MUTED))
            if (!isNaturallyExpandedSettingsLayout) toggle(card, getString(R.string.settings_force_full_settings),
                getString(R.string.settings_force_full_settings_hint), SettingsLayoutPreferences.forceFull(this)) {
                SettingsLayoutPreferences.saveForceFull(this, it)
                render()
            }
        }
        filteredSection(content, SettingsSection.EXPERIMENTAL_DISPLAY,
            getString(R.string.settings_experimental_display), R.drawable.ic_dp_display) { card ->
            toggle(card, getString(R.string.settings_harman_fullscreen_experimental),
                getString(R.string.settings_harman_fullscreen_experimental_description),
                AirPlayPersistence.loadHarmanFullscreen(this)) { enabled ->
                AirPlayPersistence.saveHarmanFullscreen(this, enabled)
            }
            toggle(card, getString(R.string.split_screen_areas), getString(R.string.split_screen_areas_description),
                SplitScreenSettings.enabled(this)) {
                SplitScreenSettings.setEnabled(this, it)
                markReconnectNeeded()
            }
            toggle(card, getString(R.string.carplay_rotation), getString(R.string.carplay_rotation_description),
                CarPlayRotation.enabled(this)) {
                CarPlayRotation.setEnabled(this, it)
                render()
                markReconnectNeeded()
            }
            toggle(card, getString(R.string.side_panel), getString(R.string.side_panel_description), SidePanelSettings.enabled(this)) {
                SidePanelSettings.setEnabled(this, it)
                markReconnectNeeded()
            }
            if (CarPlayRotation.enabled(this)) {
                val pictures = CarPlayRotation.Picture.entries
                choice(card, getString(R.string.carplay_rotation_picture), listOf(
                    getString(R.string.carplay_rotation_smoother),
                    getString(R.string.carplay_rotation_sharper),
                ), pictures.indexOf(CarPlayRotation.picture(this)), reconnects = false) {
                    CarPlayRotation.setPicture(this, pictures[it])
                    markReconnectNeeded()
                }
            }
        }
        // Opt-in controls that can cost sound or video on some head units.
        filteredSection(content, SettingsSection.ADVANCED_MEDIA,
            getString(R.string.settings_advanced_media), R.drawable.ic_dp_advanced) { card ->
            if (Build.VERSION.SDK_INT == 32) {
                toggle(card, getString(R.string.settings_hide_byd_call_popup),
                    getString(R.string.settings_hide_byd_call_popup_description),
                    AirPlayPersistence.loadHideBydCallPopup(this)) {
                    AirPlayPersistence.saveHideBydCallPopup(this, it)
                }
            }
            toggle(card, getString(R.string.efficient_video), getString(R.string.use_hevc_leave_off_for_the_widest_head_unit_compatibility), AirPlayPersistence.loadHevcEnabled(this)) {
                AirPlayPersistence.saveHevcEnabled(this, it)
                markReconnectNeeded()
                render()
            }
            val hevc = AirPlayPersistence.loadHevcEnabled(this)
            val selectedMime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val mtkDecoder = if (hevc && AirPlayPersistence.loadHevcSoftwareDecoderEnabled(this)) null
                else selectedMtkDecoderName(selectedMime)
            if (mtkDecoder != null) {
                toggle(card, getString(R.string.settings_mtk_decoder_tuning),
                    getString(R.string.settings_mtk_decoder_tuning_description, mtkDecoder),
                    AirPlayPersistence.loadMtkDecoderTuning(this)) {
                    AirPlayPersistence.saveMtkDecoderTuning(this, it)
                    markReconnectNeeded()
                }
            }
            toggle(card, getString(R.string.smooth_video), getString(R.string.smooth_video_description),
                AirPlayPersistence.loadSmoothVideo(this)) {
                AirPlayPersistence.saveSmoothVideo(this, it)
                reconnectIfRunning()
            }
            toggle(card, getString(R.string.settings_direct_video_output),
                getString(R.string.settings_direct_video_output_description),
                AirPlayPersistence.loadDirectVideoOutput(this)) {
                AirPlayPersistence.saveDirectVideoOutput(this, it)
                reconnectIfRunning()
            }
            toggle(card, getString(R.string.settings_low_latency_decoder),
                getString(R.string.settings_low_latency_decoder_description),
                AirPlayPersistence.loadLowLatencyDecoder(this)) {
                AirPlayPersistence.saveLowLatencyDecoder(this, it)
                markReconnectNeeded()
            }
            toggle(card, getString(R.string.call_echo_cancellation), getString(R.string.call_echo_cancellation_description),
                AirPlayPersistence.loadCallEchoCancellation(this)) {
                AirPlayPersistence.saveCallEchoCancellation(this, it)
                markReconnectNeeded()
            }
            toggle(card, getString(R.string.call_voice_filter), getString(R.string.call_voice_filter_description),
                AirPlayPersistence.loadCallVoiceFilter(this)) {
                AirPlayPersistence.saveCallVoiceFilter(this, it)
                markReconnectNeeded()
            }
            toggle(card, getString(R.string.phone_audio_route), getString(R.string.phone_audio_route_description),
                BydOutputSettings.phoneAudioRoute(this)) {
                BydOutputSettings.setPhoneAudioRoute(this, it)
                PhoneAudioRoute.settingsChanged(this)
            }
            toggle(card, getString(R.string.phone_audio_route_apps), getString(R.string.phone_audio_route_apps_description),
                BydOutputSettings.phoneAudioRouteApps(this)) {
                BydOutputSettings.setPhoneAudioRouteApps(this, it)
                PhoneAudioRoute.settingsChanged(this)
                // The watcher for other apps' calls needs DiPlay running outside a CarPlay session too, which
                // the accessibility service provides.
                if (it && !WheelKeyService.connected()) {
                    Thread({ WheelKeyService.enableOverAdb(this) }, "diplay-phone-audio-enable").start()
                }
            }
            audioFocusControls(card)
            if (!hostSettingsPage && resources.getBoolean(R.bool.config_advanced_audio_channel_mapping)) {
                toggle(card, getString(R.string.advanced_audio_channel_mapping),
                    getString(R.string.use_usage_content_type_routing_instead_of_stream_type),
                    AirPlayPersistence.loadAdvancedAudioChannelMapping(this)) {
                    AirPlayPersistence.saveAdvancedAudioChannelMapping(this, it)
                    markReconnectNeeded()
                }
            }
            toggle(card, getString(R.string.main_buffered_audio), getString(R.string.main_buffered_audio_description),
                AirPlayPersistence.loadMainBufferedAudio(this)) {
                AirPlayPersistence.saveMainBufferedAudio(this, it)
                reconnectIfRunning()
            }
            toggle(card, getString(R.string.settings_speech_without_low_rates), getString(R.string.settings_speech_without_low_rates_description),
                AirPlayPersistence.loadSpeechWithout8And16Khz(this)) {
                AirPlayPersistence.saveSpeechWithout8And16Khz(this, it)
                reconnectIfRunning()
            }
            toggle(card, getString(R.string.settings_car_bluetooth_audio), getString(R.string.settings_car_bluetooth_audio_description),
                AirPlayPersistence.loadCarBluetoothAudio(this)) {
                AirPlayPersistence.saveCarBluetoothAudio(this, it)
                reconnectIfRunning()
            }
        }
        filteredSection(content, SettingsSection.CAR_BUTTON,
            getString(R.string.car_button_in_carplay), R.drawable.ic_dp_car) { card -> carButtonCard = card; carButtonControls(card) }
        filteredSection(content, SettingsSection.AUDIO_ROUTING,
            getString(R.string.audio_routing), R.drawable.ic_dp_audio) { card ->
            mediaChannelControl(card)
            navigationChannelControl(card)
            val gainSlider = overlaySliderRow(
                getString(R.string.settings_navigation_attenuation),
                (com.shilapi.xcertplay.media.NavigationAudioGain.MIN_DB..
                    com.shilapi.xcertplay.media.NavigationAudioGain.MAX_DB).toList(),
                AirPlayPersistence.loadNavigationAudioAttenuationDb(this),
            ) { db -> getString(R.string.settings_navigation_attenuation_value, db) }
            val gainTitle = getString(R.string.settings_navigation_attenuation)
            gainSlider.slider.contentDescription = gainTitle + ": " +
                getString(R.string.settings_navigation_attenuation_value,
                    AirPlayPersistence.loadNavigationAudioAttenuationDb(this))
            gainSlider.onSave = { db ->
                AirPlayPersistence.saveNavigationAudioAttenuationDb(this, db)
                CarPlayBackgroundSession.snapshot()?.sink?.setNavigationAttenuationDb(db)
                gainSlider.slider.contentDescription = gainTitle + ": " +
                    getString(R.string.settings_navigation_attenuation_value, db)
            }
            card.addView(gainSlider)
            card.addView(label(getString(R.string.settings_navigation_attenuation_description), 14, MUTED).apply {
                setPadding(0, dp(SETTINGS_BLOCK_GAP_DP), 0, 0)
            })
            musicBufferChoice(card, wireless = true)
            musicBufferChoice(card, wireless = false)
            toggle(card, getString(R.string.settings_call_speakerphone), getString(R.string.settings_call_speakerphone_description),
                AirPlayPersistence.loadCallSpeakerphone(this)) { AirPlayPersistence.saveCallSpeakerphone(this, it) }
        }
        filteredSection(content, SettingsSection.NAVIGATION_WHEEL,
            getString(R.string.settings_navigation_wheel_volume), R.drawable.ic_dp_audio) { card ->
            navigationWheelControls(card)
        }
        filteredSection(content, SettingsSection.AMBIENT_LIGHTING, getString(R.string.settings_ambient_title)) { card ->
            card.addView(button(ambientConfigurationLabel(AmbientMusicSettings.load(this)), false) {
                showAmbientConfiguration()
            }, matchButton(0, 60))
        }
        filteredSection(content, SettingsSection.LOCATION,
            getString(R.string.location), R.drawable.ic_dp_navigation) { card ->
            toggle(card, getString(R.string.report_location_to_iphone),
                getString(R.string.sends_precise_android_location_as_carplay_gps_data_when_th),
                AirPlayPersistence.loadLocationReportingEnabled(this), save = ::onLocationReportingChanged)
            card.addView(label(getString(R.string.location_reporting_reconnects), 14, MUTED))
        }
        // Cluster video does not require a BYD navigation broadcast receiver.
        filteredSection(content, SettingsSection.CLUSTER_MAP,
            getString(R.string.carplay_map_on_instrument_cluster_experimental), R.drawable.ic_dp_dashboard) { card ->
            // DiLink 3 makes its own dashboard display; either DiLink 4 route stops that, so offer them only to
            // turn off, as the setup guide does (#722).
            val diLink3 = DiLinkGeneration.current(this) == DiLinkGeneration.DILINK_3
            if (diLink3) {
                if (AirPlayPersistence.loadDiLink4ClusterRouteEnabled(this)) clusterRouteConflict(card)
            } else {
                reconnectingToggle(card, getString(R.string.adb_cluster_activity_mode),
                    getString(R.string.adb_cluster_activity_description), AirPlayPersistence.loadAdbClusterEnabled(this)) {
                    AirPlayPersistence.saveAdbClusterEnabled(this, it)
                    ClusterActivityOutput.stopForSettings()
                    render()
                }
                reconnectingToggle(card, getString(R.string.platform21_cluster_mode),
                    getString(R.string.platform21_cluster_description), AirPlayPersistence.loadLegacyClusterEnabled(this)) {
                    AirPlayPersistence.saveLegacyClusterEnabled(this, it)
                    ClusterActivityOutput.stopForSettings()
                    render()
                }
            }
            val adbCluster = AdbClusterRouter.enabled(this)
            if (adbCluster) {
                card.addView(button(getString(R.string.adb_cluster_authorize), false) { authorizeClusterRouting() }, matchButton(10, 56))
                card.addView(button(getString(R.string.adb_cluster_open), false) { ClusterActivityOutput.retry(force = true) }, matchButton(10, 56))
            }
            if (adbCluster && !AirPlayPersistence.loadLegacyClusterEnabled(this) && com.shilapi.xcertplay.hud.BydOemClusterNavi.applicable(this)) {
                val holds = com.shilapi.xcertplay.hud.BydOemClusterHold.entries
                card.addView(label(getString(R.string.oem_cluster_map_description), 14, MUTED))
                choice(card, getString(R.string.oem_cluster_map), holds.map { it.localizedLabel(this) },
                    holds.indexOf(BydOutputSettings.oemClusterHold(this))) { index ->
                    BydOutputSettings.setOemClusterHold(this, holds[index])
                    ClusterActivityOutput.stopForSettings()
                    markReconnectNeeded()
                }
            }
            val clusterDisplay = ClusterMapPresentation.findDisplay(this)
            val clusterSize = clusterDisplay?.let { ClusterMapPresentation.sizeOf(it) }
            val diLink4 = adbCluster || (clusterDisplay != null && clusterSize != null &&
                DiLink4ClusterDisplay.matches(clusterDisplay.name, clusterSize.x, clusterSize.y))
            val clusterMapEnabled = AirPlayPersistence.loadClusterMapEnabled(this)
            reconnectingToggle(card, getString(R.string.carplay_map_on_instrument_cluster_experimental),
                if (clusterDisplay != null || adbCluster) getString(R.string.shows_the_iphone_s_cluster_map_on_the_instrument_cluster_c)
                else getString(R.string.shows_the_iphone_s_cluster_map_virtual_stream_description),
                clusterMapEnabled) {
                AirPlayPersistence.saveClusterMapEnabled(this, it)
                render()
            }
            if (clusterMapEnabled) {
                clusterSpeedometerControls(card)
                clusterMusicControls(card)
                toggle(card, getString(R.string.center_map_card),
                    if (clusterDisplay != null || adbCluster) getString(R.string.center_map_card_description)
                    else getString(R.string.center_map_card_virtual_description),
                    AirPlayPersistence.loadCenterMapOverlay(this)) {
                    AirPlayPersistence.saveCenterMapOverlay(this, it)
                    if (it && !CenterMapOverlay.permitted(this)) openOverlayPermission()
                    render()
                }
                if (AirPlayPersistence.loadCenterMapOverlay(this)) {
                    toggle(card, getString(R.string.center_map_follows_dashboard), getString(R.string.center_map_follows_dashboard_description),
                        AirPlayPersistence.loadCenterMapFollowsDashboard(this)) {
                        AirPlayPersistence.saveCenterMapFollowsDashboard(this, it)
                    }
                    toggle(card, getString(R.string.center_map_auto_hide), getString(R.string.center_map_auto_hide_description),
                        AirPlayPersistence.loadCenterMapAutoHide(this)) {
                        AirPlayPersistence.saveCenterMapAutoHide(this, it)
                    }
                }
                toggle(card, getString(R.string.launcher_map_sharing), getString(R.string.launcher_map_sharing_description),
                    AirPlayPersistence.loadLauncherMapSharing(this)) {
                    AirPlayPersistence.saveLauncherMapSharing(this, it)
                }
                if (AirPlayPersistence.loadCenterMapOverlay(this)) {
                    val overlay = CenterMapOverlay.permitted(this)
                    card.addView(label(if (overlay) getString(R.string.center_map_overlay_allowed)
                        else getString(R.string.center_map_overlay_missing, packageName), 14, if (overlay) MUTED else WARNING))
                    val usage = HomeScreenMonitor.hasAccess(this)
                    card.addView(label(if (usage) getString(R.string.center_map_auto_hide_active)
                        else getString(R.string.center_map_auto_hide_needed), 14, if (usage) MUTED else WARNING))
                    if (!usage) {
                        card.addView(button(getString(R.string.btn_auto_apply_permissions), false) { autoApplyPermissions() }, matchButton(8, 54))
                    }
                }
                if (clusterDisplay != null || adbCluster) {
                    if (DiLink51ClusterLayout.supported() && !adbCluster) {
                        val automatic = DiLink51ClusterLayout.automatic(this)
                        toggle(card, getString(R.string.follow_instrument_theme_and_map_card),
                            getString(R.string.show_the_side_map_only_when_its_card_is_open_and_switch_to), automatic) {
                            DiLink51ClusterLayout.saveAutomatic(this, it)
                            render()
                            markReconnectNeeded()
                        }
                        val allowed = DiLink51ClusterMonitor.hasAccess(this)
                        card.addView(label(if (allowed) getString(R.string.usage_access_enabled)
                            else getString(R.string.usage_access_setup_needed_for_automatic_mode), 14, if (allowed) MUTED else WARNING))
                        card.addView(actionButton(getString(R.string.automatic_map_setup_adb), false) { showClusterAccessSetup() }, matchButton(10, 56))
                        if (!automatic) {
                            val themes = DiLink51ClusterLayout.Theme.entries
                            choice(card, getString(R.string.instrument_theme), themes.map { it.localizedLabel(this) }, themes.indexOf(DiLink51ClusterLayout.theme(this))) {
                                DiLink51ClusterLayout.saveTheme(this, themes[it])
                                markReconnectNeeded()
                            }
                            card.addView(label(getString(R.string.manual_mode_match_the_cluster_theme_here_the_map_cannot_fo), 14, MUTED))
                        }
                        val contrasts = DiLink51ClusterLayout.Contrast.entries
                        choice(card, getString(R.string.instrument_contrast), contrasts.map { it.localizedLabel(this) }, contrasts.indexOf(DiLink51ClusterLayout.contrast(this))) {
                            DiLink51ClusterLayout.saveContrast(this, contrasts[it])
                            markReconnectNeeded()
                        }
                    } else {
                        if (diLink4) clusterSafeAreaControls(card)
                        val sizes = CarPlayClusterDisplay.scalePresets
                        val contents = CarPlayClusterDisplay.Content.entries
                        val content = AirPlayPersistence.loadClusterContent(this)
                        val customCard = CarPlayClusterDisplay.usesCustomTurnCard(content)
                        val officialCardOnly = content == CarPlayClusterDisplay.Content.TURN_CARD
                        choice(card, getString(R.string.dashboard_shows), listOf(
                            getString(R.string.dashboard_content_map),
                            getString(R.string.dashboard_content_turn_card),
                            getString(R.string.dashboard_content_map_with_turn_card),
                            getString(R.string.dashboard_content_map_with_custom_turn_card),
                        ), contents.indexOf(content).coerceAtLeast(0), reconnects = false) {
                            val next = contents[it]
                            val request = ++clusterContentRequestVersion
                            AirPlayPersistence.saveClusterContent(this, next)
                            render()
                            if (content.url != next.url) {
                                // The iPhone's own contents switch live. DiPlay's card over the map, and the
                                // DiLink 5.1 layout (always the map), are set up at connection, so they reconnect.
                                val controller = CarPlayBackgroundSession.snapshot()?.controller
                                if (customCard || CarPlayClusterDisplay.usesCustomTurnCard(next) ||
                                    DiLink51ClusterLayout.supported() || controller == null) {
                                    markReconnectNeeded()
                                } else controller.showDashboardContent(next.url) { applied ->
                                    runOnUiThread {
                                        if (!applied && request == clusterContentRequestVersion &&
                                            !isFinishing && !isDestroyed &&
                                            AirPlayPersistence.loadClusterContent(this) == next &&
                                            CarPlayBackgroundSession.snapshot()?.controller === controller) {
                                            markReconnectNeeded()
                                        }
                                    }
                                }
                            }
                        }
                        if (customCard) {
                            card.addView(overlaySliderRow(
                                getString(R.string.turn_card_overlay_size),
                                ClusterTurnCardOverlay.sizePercents,
                                AirPlayPersistence.loadClusterTurnCardOverlaySizePercent(this),
                            ) { it -> getString(R.string.turn_card_overlay_size_option, it) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterTurnCardOverlaySizePercent(this, v) } })
                            card.addView(overlaySliderRow(
                                getString(R.string.turn_card_overlay_opacity),
                                ClusterTurnCardOverlay.opacityPercents,
                                AirPlayPersistence.loadClusterTurnCardOpacityPercent(this),
                            ) { it -> getString(R.string.turn_card_overlay_opacity_option, it) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterTurnCardOpacityPercent(this, v) } })
                            card.addView(overlaySliderRow(
                                getString(R.string.turn_card_overlay_horizontal),
                                ClusterTurnCardOverlay.xPercents,
                                AirPlayPersistence.loadClusterTurnCardOverlayXPercent(this),
                            ) { it -> overlayOffsetLabel(it, getString(R.string.marker_left), getString(R.string.marker_right), 50) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterTurnCardOverlayXPercent(this, v) } })
                            card.addView(overlaySliderRow(
                                getString(R.string.turn_card_overlay_vertical),
                                ClusterTurnCardOverlay.yPercents,
                                AirPlayPersistence.loadClusterTurnCardOverlayYPercent(this),
                            ) { it -> overlayOffsetLabel(it, getString(R.string.marker_up), getString(R.string.marker_down), 40) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterTurnCardOverlayYPercent(this, v) } })
                            card.addView(button(getString(R.string.reset_turn_card_overlay), false) {
                                AirPlayPersistence.saveClusterTurnCardOverlayXPercent(this, ClusterTurnCardOverlay.DEFAULT_X_PERCENT)
                                AirPlayPersistence.saveClusterTurnCardOverlayYPercent(this, ClusterTurnCardOverlay.DEFAULT_Y_PERCENT)
                                render()
                            }, matchButton(10, 56))
                            card.addView(label(getString(R.string.turn_card_overlay_note), 14, MUTED))
                        }
                        val turnCard = officialCardOnly
                        if (!diLink4) {
                            choice(card, getString(if (turnCard) R.string.turn_card_size else R.string.cluster_map_size),
                                listOf(getString(R.string.cluster_size_standard), getString(R.string.cluster_size_larger), getString(R.string.cluster_size_largest), getString(R.string.cluster_size_smallest)),
                                sizes.indexOf(AirPlayPersistence.loadClusterMapScalePercent(this)).coerceAtLeast(0)) {
                                AirPlayPersistence.saveClusterMapScalePercent(this, sizes[it])
                            }
                        }
                        if (!diLink4 || AirPlayPersistence.loadClusterSafeAreaRect(this) == null) {
                            card.addView(overlaySliderRow(
                                getString(if (turnCard) R.string.turn_card_horizontal else R.string.car_marker_horizontal),
                                CarPlayClusterDisplay.markerXPercents,
                                AirPlayPersistence.loadClusterMarkerXPercent(this),
                            ) { it -> overlayOffsetLabel(it, getString(R.string.marker_left), getString(R.string.marker_right), 50) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterMarkerXPercent(this, v) } }
                                .also { it.onCommit = { markReconnectNeeded() } })
                            card.addView(overlaySliderRow(
                                getString(if (turnCard) R.string.turn_card_vertical else R.string.car_marker_vertical),
                                CarPlayClusterDisplay.markerYPercents,
                                AirPlayPersistence.loadClusterMarkerYPercent(this),
                            ) { it -> overlayOffsetLabel(it, getString(R.string.marker_up), getString(R.string.marker_down), 45) }
                                .also { it.onSave = { v -> AirPlayPersistence.saveClusterMarkerYPercent(this, v) } }
                                .also { it.onCommit = { markReconnectNeeded() } })
                            card.addView(button(getString(if (turnCard) R.string.reset_turn_card_to_centre else R.string.reset_car_marker_to_centre), false) {
                                AirPlayPersistence.saveClusterMarkerXPercent(this, 50)
                                AirPlayPersistence.saveClusterMarkerYPercent(this, 45)
                                render()
                                markReconnectNeeded()
                            }, matchButton(10, 56))
                            choice(card, getString(R.string.cluster_small_window_marker), listOf(
                                getString(R.string.cluster_small_window_off),
                                getString(R.string.cluster_small_window_on),
                                getString(R.string.cluster_small_window_auto),
                            ), AirPlayPersistence.loadClusterSmallWindowMode(this)) {
                                AirPlayPersistence.saveClusterSmallWindowMode(this, it)
                                render()
                                markReconnectNeeded()
                            }
                            card.addView(label(getString(R.string.cluster_small_window_marker_description), 14, MUTED).apply {
                                setPadding(0, dp(8), 0, dp(6))
                            })
                            if (AirPlayPersistence.loadClusterSmallWindowMode(this) == 2) {
                                val adbMode = BydNavigationOutputs.clusterNaviMode()
                                if (adbMode != null) {
                                    card.addView(label(getString(R.string.cluster_small_window_adb_ok, adbMode.label), 14, MUTED)
                                        .apply { setPadding(0, dp(4), 0, dp(4)) })
                                } else if (!DiLink51ClusterMonitor.hasAccess(this)) {
                                    card.addView(label(getString(R.string.cluster_small_window_access_missing), 14, WARNING)
                                        .apply { setPadding(0, dp(4), 0, dp(4)) })
                                    card.addView(button(getString(R.string.cluster_small_window_grant_access), false) {
                                        runCatching {
                                            openSystem(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                        }
                                    }, matchButton(6, 56))
                                } else {
                                    card.addView(label(getString(R.string.cluster_small_window_access_ok), 14, MUTED)
                                        .apply { setPadding(0, dp(4), 0, dp(4)) })
                                }
                            }
                            if (AirPlayPersistence.loadClusterSmallWindowMode(this) != 0) {
                                card.addView(overlaySliderRow(
                                    getString(R.string.cluster_small_window_horizontal),
                                    CarPlayClusterDisplay.markerXPercents,
                                    AirPlayPersistence.loadClusterSmallWindowMarkerXPercent(this),
                                ) { it -> overlayOffsetLabel(it, getString(R.string.marker_left), getString(R.string.marker_right), 50) }
                                    .also { it.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowMarkerXPercent(this, v) } }
                                    .also { it.onCommit = { markReconnectNeeded() } })
                                card.addView(overlaySliderRow(
                                    getString(R.string.cluster_small_window_vertical),
                                    CarPlayClusterDisplay.markerYPercents,
                                    AirPlayPersistence.loadClusterSmallWindowMarkerYPercent(this),
                                ) { it -> overlayOffsetLabel(it, getString(R.string.marker_up), getString(R.string.marker_down), 45) }
                                    .also { it.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowMarkerYPercent(this, v) } }
                                    .also { it.onCommit = { markReconnectNeeded() } })
                                if (AirPlayPersistence.loadClusterContent(this) ==
                                    com.shilapi.xcertplay.airplay.CarPlayClusterDisplay.Content.MAP_WITH_CUSTOM_CARD) {
                                    choice(card, getString(R.string.cluster_small_window_card_theme), listOf(
                                        getString(R.string.cluster_small_window_card_theme_follow),
                                        getString(R.string.turn_card_theme_day),
                                        getString(R.string.turn_card_theme_night),
                                    ), AirPlayPersistence.loadClusterSmallWindowCardTheme(this), reconnects = false) {
                                        AirPlayPersistence.saveClusterSmallWindowCardTheme(this, it)
                                    }
                                    val smallWindowPlacementPreview = ClusterCardPlacementPreview(this, ClusterCardPlacementPreview.Mode.SMALL).also {
                                        card.addView(it, LinearLayout.LayoutParams(-1, dp(240)))
                                    }
                                    card.addView(overlaySliderRow(
                                        getString(R.string.cluster_small_window_card_size),
                                        ClusterTurnCardOverlay.sizePercents,
                                        AirPlayPersistence.loadClusterSmallWindowCardSizePercent(this),
                                    ) { it -> getString(R.string.turn_card_overlay_size_option, it) }
                                        .also { it2 -> it2.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowCardSizePercent(this, v); smallWindowPlacementPreview.invalidate() } })
                                    card.addView(overlaySliderRow(
                                        getString(R.string.cluster_small_window_card_horizontal),
                                        ClusterTurnCardOverlay.smallWindowXPercents,
                                        AirPlayPersistence.loadClusterSmallWindowCardXPercent(this),
                                    ) { it -> overlayOffsetLabel(it, getString(R.string.marker_left), getString(R.string.marker_right), 80) }
                                        .also { it2 -> it2.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowCardXPercent(this, v); smallWindowPlacementPreview.invalidate() } })
                                    card.addView(overlaySliderRow(
                                        getString(R.string.cluster_small_window_card_vertical),
                                        ClusterTurnCardOverlay.smallWindowYPercents,
                                        AirPlayPersistence.loadClusterSmallWindowCardYPercent(this),
                                    ) { it -> overlayOffsetLabel(it, getString(R.string.marker_up), getString(R.string.marker_down), 25) }
                                        .also { it2 -> it2.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowCardYPercent(this, v); smallWindowPlacementPreview.invalidate() } })
                                    card.addView(overlaySliderRow(
                                        getString(R.string.cluster_small_window_card_opacity),
                                        ClusterTurnCardOverlay.opacityPercents,
                                        AirPlayPersistence.loadClusterSmallWindowCardOpacityPercent(this),
                                    ) { it -> getString(R.string.turn_card_overlay_opacity_option, it) }
                                        .also { it2 -> it2.onSave = { v -> AirPlayPersistence.saveClusterSmallWindowCardOpacityPercent(this, v) } })
                                }
                                card.addView(label(getString(R.string.cluster_small_window_hint), 14, MUTED).apply { setPadding(0, dp(10), 0, 0) })
                            }
                        }
                        if (!diLink4) {
                            toggle(card, getString(R.string.dashboard_map_only_in_small_and_full_navi),
                                getString(R.string.dashboard_map_only_in_small_and_full_navi_description),
                                BydOutputSettings.clusterStreamPause(this)) {
                                BydOutputSettings.setClusterStreamPause(this, it)
                                if (it) checkAdbState(mayAsk = true)
                            }
                        }
                    }
                }
            }
        }
        // FCE head units show this card for their cluster's navigation view, which has its own opt-in.
        val bydNavigation = BydOutputSettings.available(this)
        if (bydNavigation || BydOutputSettings.fceClusterAvailable()) filteredSection(content, SettingsSection.BYD_NAVIGATION,
            getString(R.string.byd_navigation), R.drawable.ic_dp_navigation) { card ->
            toggle(card, getString(R.string.navigation_on_hud_and_instrument_cluster),
                getString(R.string.show_phone_navigation_arrows_distance_and_street_names_on),
                com.shilapi.xcertplay.hud.BydOutputSettings.enabled(this)) { com.shilapi.xcertplay.hud.BydOutputSettings.setEnabled(this, it) }
            if (BydOutputSettings.fceClusterAvailable()) {
                toggle(card, getString(R.string.settings_fce_cluster_guidance),
                    getString(R.string.settings_fce_cluster_guidance_description),
                    BydOutputSettings.fceCluster(this)) { BydOutputSettings.setFceCluster(this, it) }
            }
            if (BydOutputSettings.standaloneHudAvailable(this)) {
                toggle(card, getString(R.string.song_on_hud), getString(R.string.song_on_hud_description),
                    BydOutputSettings.hudSong(this)) { BydOutputSettings.setHudSong(this, it) }
            }
            if (bydNavigation) clusterSongSwitch(card)
        }
        filteredSection(content, SettingsSection.PERMISSIONS_AND_HELP,
            getString(R.string.permissions_and_connection_help), R.drawable.ic_dp_permissions) { card ->
            card.addView(label(getString(if (AirPlayPersistence.isPhoneBrowserMode(this))
                R.string.settings_browser_permissions else R.string.nearby_devices_connects_your_iphone_microphone_enables_sir), 16, MUTED))
            card.addView(button(getString(R.string.app_permissions), false) { openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }, matchButton(16, 60))
            if (AirPlayPersistence.isPhoneBrowserMode(this)) BrowserBatteryOptimizationSettings.add(this, card)
            card.addView(button(getString(R.string.bluetooth_settings), false) { openBluetoothSettings() }, matchButton(10, 60))

            card.addView(button(getString(R.string.wireless_connection_help), false) { wirelessHelp() }, matchButton(10, 60))
        }
        languageSettings(content)
    }

    private fun teslaBrowserLinkSettings(parent: LinearLayout) {
        // The search index gets the titles only: no server start, no new pairing code, no hotspot probe.
        TeslaBrowserLinkCard(this, indexing = searchIndexSink != null,
            colors = HotspotExtraAddressCard.Colors(muted = MUTED, warning = WARNING, ready = READY),
            note = { text -> label(text, 14, MUTED) },
            settingRow = { card, text, click -> card.addView(button(text, false, click), matchButton(0, 60)) },
            actionRow = { card, text, click -> card.addView(button(text, false, click), matchButton(8, 54)) },
            requestLocalNetwork = { localNetworkPermission.launch(LocalNetworkPermission.PERMISSION) },
            rerender = ::render,
        ).build(parent)
    }

    private fun hotspotAddressSettings(parent: LinearLayout) {
        // The search index gets the titles only: no hotspot probe, no root, Shizuku or VPN call.
        HotspotExtraAddressCard(this, indexing = searchIndexSink != null,
            colors = HotspotExtraAddressCard.Colors(muted = MUTED, warning = WARNING, ready = READY),
            note = { text -> label(text, 14, MUTED) },
            settingRow = { card, text, click -> card.addView(button(text, false, click), matchButton(0, 60)) },
            actionButton = { card, text, click -> actionButton(text, false, click).also { card.addView(it, matchButton(12, 60)) } },
            rerender = ::render,
        ).build(parent)
    }

    private fun about(content: LinearLayout) {
        settingsPageTitle(content, getString(R.string.about_diplay), getString(R.string.carplay_at_home_in_your_car))
        section(content, getString(R.string.about_public_preview_prefix, version())) { card ->
            card.addView(label(getString(R.string.an_independent_carplay_receiver_for_android_head_units_wir), 17, TEXT))
            card.addView(updateRow())
            toggle(card, getString(R.string.settings_background_update_checks),
                getString(R.string.settings_background_update_checks_description),
                UpdateAvailability.backgroundChecksEnabled(this)) { UpdateAvailability.saveBackgroundChecksEnabled(this, it) }
        }
        section(content, getString(R.string.backup_title)) { card ->
            card.addView(button(getString(R.string.backup_open), false) { openBackup() }, matchButton(0, 60))
            card.addView(label(getString(R.string.backup_open_description), 14, MUTED).apply { setPadding(0, dp(10), 0, 0) })
        }
        section(content, getString(R.string.made_possible_by_open_source)) { card ->
            card.addView(label(getString(R.string.receiver_based_on_xcertplay_licensed_under_gpl_3_0_diplay), 16, MUTED))
        }
    }

    private enum class UpdateStage { IDLE, CHECKING, AVAILABLE, DOWNLOADING, VERIFYING, READY, FAILED }

    private fun openBackup(from: SettingsCategory = SettingsCategory.ABOUT) {
        backupOpenedFrom = from
        page = "backup"
        render()
    }

    private fun backup(content: LinearLayout) {
        val preferredPrefix = when (AirPlayPersistence.loadWirelessHotspotMode(this)) {
            WirelessHotspotMode.WIFI_P2P -> "p2p"
            WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> "ap"
            WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI -> "wlan"
        }
        val addresses = SettingsBackupServer.addressCandidates(preferredPrefix)
        // The same page serves both; opened from Diagnostics, it says what the driver came for.
        val forReport = backupOpenedFrom == SettingsCategory.DIAGNOSTICS
        content.addView(label(getString(if (forReport) R.string.settings_report_on_phone else R.string.backup_title), 40, TEXT, true))
        var endpoint = backupEndpoint
        if ((backupServer == null || endpoint == null) && addresses.isEmpty()) {
            content.addView(space(SETTINGS_BLOCK_GAP_DP))
            content.addView(label(getString(R.string.backup_no_network), 16, MUTED))
            return
        }
        if (backupServer == null || endpoint == null) {
            val created = SettingsBackupServer(
                page = backupPageHtml(),
                export = { SettingsBackupCodec.export(this, version()) },
                import = { SettingsBackupCodec.import(this, it) },
                report = { diagnosticReportText(applicationContext).toByteArray(Charsets.UTF_8) },
                codePage = assets.open("settings-code.html").use { it.readBytes() },
            )
            created.onCodeEntryClosed = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && backupServer === created) render()
                }
            }
            created.onIdle = {
                runOnUiThread {
                    if (isFinishing || isDestroyed || backupServer !== created) return@runOnUiThread
                    stopBackupServer()
                    page = "settings"
                    settingsCategory = backupOpenedFrom
                    render()
                }
            }
            created.onImported = { outcome ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    backupSummary = if (outcome.invalid) getString(R.string.backup_import_invalid)
                    else getString(R.string.backup_summary, outcome.applied, outcome.skipped)
                    if (!outcome.invalid && outcome.applied > 0) markReconnectNeeded()
                    render()
                }
            }
            endpoint = created.start()
            if (endpoint == null) {
                created.stop()
                content.addView(space(SETTINGS_BLOCK_GAP_DP))
                content.addView(label(getString(R.string.backup_no_network), 16, MUTED))
                return
            }
            backupServer = created
            backupEndpoint = endpoint
            backupSummary = null
        }
        val active = endpoint
        backupServer?.landing = if (forReport) "#report" else ""
        val qr = ImageView(this).apply {
            val side = dp(240)
            setImageBitmap(SettingsQrCode.encode(active.url(addresses.first()) + if (forReport) "#report" else "", side))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        content.addView(space(SETTINGS_BLOCK_GAP_DP))
        content.addView(card().apply {
            addView(label(getString(if (forReport) R.string.settings_report_on_phone_hint else R.string.backup_page_hint), 16, MUTED))
            addView(qr, LinearLayout.LayoutParams(dp(240) + dp(24), dp(240) + dp(24)).apply {
                topMargin = dp(SETTINGS_BLOCK_GAP_DP); gravity = Gravity.CENTER_HORIZONTAL
            })
            backupSummary?.let {
                addView(label(it, 15, TEXT).apply { setPadding(0, dp(16), 0, 0) })
            }
            // For a computer, or a phone whose camera will not read the code.
            addView(label(
                if (backupServer?.codeEntryOpen == true) {
                    getString(R.string.backup_type_address, active.typedAddress(addresses.first()),
                        active.code.chunked(3).joinToString(" "))
                } else getString(R.string.backup_code_entry_closed),
                16,
                TEXT,
            ).apply { setPadding(0, dp(16), 0, 0) })
            if (addresses.size > 1) {
                addView(label(
                    addresses.drop(1).joinToString("\n") { getString(R.string.backup_other_addresses, it) },
                    14,
                    MUTED,
                ).apply { setPadding(0, dp(16), 0, 0) })
            }
        })
    }

    private fun stopBackupServer() {
        backupServer?.stop()
        backupServer = null
        backupEndpoint = null
        backupSummary = null
    }

    private fun backupPageHtml(): ByteArray = assets.open("settings-backup.html").use { it.readBytes() }

    private fun currentCheckFeedback(trigger: UpdateCheckTrigger): CheckFeedback? =
        updateCheckFeedback?.takeIf {
            page == "about" && AirPlayPersistence.isPhoneBrowserMode(this) && aboutVisitActive &&
                it.trigger == trigger && it.visit == aboutVisitEpoch && it.generation == updateGeneration &&
                it.channel == UpdateAvailability.channelSnapshot(applicationContext) &&
                checkFeedbackOwnerIsCurrent(it) && when (it.kind) {
                    UpdateCheckFeedback.UP_TO_DATE -> updateMessage != null && updateStage == UpdateStage.IDLE
                    UpdateCheckFeedback.FAILED -> updateMessage != null && updateStage == UpdateStage.FAILED
                    UpdateCheckFeedback.AVAILABLE -> updateStage == UpdateStage.AVAILABLE && it.release != null &&
                        it.release == updateRelease && UpdateAvailability.isCurrent(applicationContext, it.channel, version(), it.release)
                }
        }

    private fun checkFeedbackOwnerIsCurrent(feedback: CheckFeedback): Boolean {
        val (latest, latestFailed) = UpdateAvailability.latestCompletionFailed(applicationContext)
        // A later same-channel failure does not erase an actual earlier failure;
        // the latest success or any channel revision still retires it.
        return feedback.owner == latest || feedback.kind == UpdateCheckFeedback.FAILED &&
            feedback.owner.channel == latest.channel && latestFailed
    }

    private fun channelCheckInProgress(): Boolean = page == "about" && aboutVisitActive &&
        updateStage == UpdateStage.CHECKING && aboutCheckTrigger == UpdateCheckTrigger.CHANNEL &&
        aboutCheckGeneration == updateGeneration && aboutCheckVisit == aboutVisitEpoch &&
        aboutCheckSnapshot == UpdateAvailability.channelSnapshot(applicationContext)

    private fun manualCheckInProgress(): Boolean = page == "about" && aboutVisitActive &&
        updateStage == UpdateStage.CHECKING && aboutCheckTrigger == UpdateCheckTrigger.BUTTON &&
        aboutCheckGeneration == updateGeneration && aboutCheckVisit == aboutVisitEpoch &&
        aboutCheckSnapshot == UpdateAvailability.channelSnapshot(applicationContext)

    private fun clearAboutChannelFeedbackHost() {
        updateChannelFeedbackControl?.dispose()
        updateChannelFeedbackControl = null
        updateChannelStatusControl?.dispose()
        updateChannelStatusControl = null
        aboutChannelFeedbackHost = null
        displayedChannelFeedback = null
        displayedChannelChecking = false
    }

    private fun syncAboutChannelFeedback() {
        val host = aboutChannelFeedbackHost ?: return
        val feedback = currentCheckFeedback(UpdateCheckTrigger.CHANNEL)
        val checking = channelCheckInProgress()
        val statusResource = when {
            checking -> R.string.settings_update_channel_checking_short
            feedback?.kind == UpdateCheckFeedback.UP_TO_DATE -> R.string.settings_update_channel_no_update_short
            feedback?.kind == UpdateCheckFeedback.AVAILABLE -> R.string.settings_update_channel_available_short
            feedback?.kind == UpdateCheckFeedback.FAILED -> R.string.settings_update_channel_failed_short
            else -> null
        }
        updateChannelControl?.setStatus(statusResource?.let { getString(it) })
        if (displayedChannelFeedback == feedback && displayedChannelChecking == checking) return
        updateChannelFeedbackControl?.dispose()
        updateChannelFeedbackControl = null
        updateChannelStatusControl?.dispose()
        updateChannelStatusControl = null
        host.minimumHeight = maxOf(host.minimumHeight, host.height)
        host.removeAllViews()
        displayedChannelFeedback = feedback
        displayedChannelChecking = checking
        if (checking) {
            lateinit var control: A2uiUpdateStatusView
            control = A2uiUpdateStatusView(this, UpdateStaticStatus.CHECKING, updateStatusProcessorFactory,
                onReady = { releaseChannelReservation(host, control.view) })
            updateChannelStatusControl = control
            host.addView(control.view)
        } else if (feedback != null) {
            lateinit var control: A2uiUpdateFeedbackView
            control = A2uiUpdateFeedbackView(this, feedback.kind, feedback.release?.tagName,
                updateStatusProcessorFactory, feedbackTag = "update-channel-feedback",
                onReady = { releaseChannelReservation(host, control.view) })
            updateChannelFeedbackControl = control
            host.addView(control.view)
        } else {
            host.post { if (aboutChannelFeedbackHost === host && host.childCount == 0) host.minimumHeight = 0 }
        }
        val child = host.getChildAt(0)
        host.postDelayed({
            if (aboutChannelFeedbackHost === host && host.getChildAt(0) === child) host.minimumHeight = 0
        }, 1_500L)
    }

    private fun releaseChannelReservation(host: FrameLayout, child: View) {
        host.post {
            if (aboutChannelFeedbackHost === host && child.parent === host && child.isAttachedToWindow) host.minimumHeight = 0
        }
    }

    // Presentation is separate from the stable action snapshot: changing a
    // message must not retire a pending action receipt or replace its owner.
    private fun syncStableManualFeedback() {
        val host = aboutStableManualFeedbackHost ?: return
        val feedback = currentCheckFeedback(UpdateCheckTrigger.BUTTON)
            ?.takeIf { it.kind == UpdateCheckFeedback.AVAILABLE }
        if (displayedStableManualFeedback == feedback) return
        updateCheckFeedbackControl?.dispose()
        updateCheckFeedbackControl = null
        host.removeAllViews()
        displayedStableManualFeedback = feedback
        if (feedback != null) {
            val control = A2uiUpdateFeedbackView(this, feedback.kind, feedback.release?.tagName, updateStatusProcessorFactory)
            updateCheckFeedbackControl = control
            host.addView(control.view)
        }
    }

    private fun syncAboutUpdateHints() {
        val hints = aboutUpdateHints ?: return
        val release = if (currentCheckFeedback(UpdateCheckTrigger.CHANNEL) != null ||
            currentCheckFeedback(UpdateCheckTrigger.BUTTON) != null) null
        else UpdateAvailability.available(applicationContext, version())
        hints.update(if (release == null) emptyList() else listOf("update" to
            getString(R.string.settings_update_available_version, release.tagName)))
    }

    private fun updateRow(): View {
        if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this) &&
            UpdateAvailability.updatesSupported(applicationContext) && updateStage == UpdateStage.READY) {
            return AboutInstallPanel().also { aboutInstallPanel = it }.view
        }
        val container = column().apply { setPadding(0, dp(12), 0, 0) }
        if (!UpdateAvailability.updatesSupported(applicationContext)) {
            container.addView(label(getString(R.string.settings_update_development_build), 14, MUTED))
            return container
        }
        val feedback = currentCheckFeedback(UpdateCheckTrigger.BUTTON)
        val channelFeedback = currentCheckFeedback(UpdateCheckTrigger.CHANNEL)
        if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this) &&
            updateStage in setOf(UpdateStage.IDLE, UpdateStage.AVAILABLE) &&
            (updateStage == UpdateStage.AVAILABLE || updateMessage == null &&
                feedback == null && channelFeedback == null && updateCheckFeedback == null)) {
            if (feedback == null && channelFeedback == null && updateCheckFeedback == null)
                updateMessage?.let { container.addView(label(it, 14, MUTED)) }
            lateinit var control: A2uiUpdateCheckActionView
            control = A2uiUpdateCheckActionView(
                activity = this,
                canInvoke = { false },
                onAction = {},
                onButtonReady = ::restoreUpdateCheckFocus,
                onButtonDisposed = { updateCheckButtonDisposed() },
                onButtonMeasured = ::releaseAboutRowReservation,
                processorFactory = updateCheckProcessorFactory,
                stableInitial = stableAboutSnapshot(),
                stableCanInvoke = { value -> updateCheckControl === control && stableAboutCurrent(value) },
                onStableLayout = { snapshot -> aboutViewportCheckLayout(control, snapshot) },
                onStableFocusLost = ::onAboutViewportInput,
                onStableUserAction = ::onAboutViewportInput,
                captureCheckFeedbackViewport = { value -> captureAboutCheckFeedbackViewport(control, value) },
                onCheckFeedbackLayout = { receipt, lease -> revealAboutCheckFeedback(control, receipt, lease) },
                onCheckFeedbackRetired = { lease ->
                    if (aboutCheckFeedbackLease === lease) clearAboutCheckFeedbackLease()
                },
                staleRoleFails = ::staleStableRoleFails,
                sameStableSession = { old, next ->
                    old is StableAboutOwner && next is StableAboutOwner && sameStableSession(old, next)
                },
                onStableStale = { name, value, receipt, mayRebase ->
                    staleStableAction(control, name, value, receipt, mayRebase)
                },
                onStableAction = { name, value, receipt ->
                    val owner = value as StableAboutOwner
                    if (updateCheckControl !== control || !control.isPending(name, receipt)) Unit
                    else if (!stableAboutCurrent(owner)) staleStableAction(control, name, owner, receipt, false)
                    else if (name == "check_update") startStableUpdateCheck(control, owner, receipt)
                    else if (name == "download_update") downloadStableUpdate(control, owner, receipt)
                },
            )
            updateCheckControl = control
            updateCheckChannelSnapshot = UpdateAvailability.channelSnapshot(applicationContext)
            container.addView(control.view, LinearLayout.LayoutParams(-1, -2))
            val manualFeedbackHost = FrameLayout(this)
            aboutStableManualFeedbackHost = manualFeedbackHost
            displayedStableManualFeedback = null
            container.addView(manualFeedbackHost, LinearLayout.LayoutParams(-1, -2))
            syncStableManualFeedback()
            return container
        }
        if (feedback == null && channelFeedback == null && updateCheckFeedback == null)
            updateMessage?.let { container.addView(label(it, 14, MUTED)) }
        when (updateStage) {
            UpdateStage.IDLE, UpdateStage.FAILED -> {
                addUpdateCheckButton(container, if (updateMessage == null || feedback != null) 0 else 10)
                if (feedback != null) {
                    val control = A2uiUpdateFeedbackView(this, feedback.kind, feedback.release?.tagName, updateStatusProcessorFactory)
                    updateCheckFeedbackControl = control
                    container.addView(control.view)
                }
            }
            UpdateStage.CHECKING -> when {
                // Keep the existing action row present while the channel lookup runs.
                // This avoids shrinking a short page just because a check began.
                channelCheckInProgress() -> addUpdateCheckButton(container, 0)
                manualCheckInProgress() -> {
                    addUpdateCheckButton(container, 0)
                    addStaticUpdateStatus(container, UpdateStaticStatus.CHECKING)
                }
                else -> addStaticUpdateStatus(container, UpdateStaticStatus.CHECKING)
            }
            UpdateStage.AVAILABLE -> {
                if (feedback == null && channelFeedback == null && aboutUpdateHints == null)
                    container.addView(label(getString(R.string.settings_update_available_version, updateRelease?.tagName.orEmpty()), 14, MUTED))
                val rowGeneration = updateGeneration
                val rowChannel = UpdateAvailability.channelSnapshot(applicationContext)
                val rowRelease = updateRelease
                lateinit var downloadControl: View
                downloadControl = button(getString(R.string.update_download), true) {
                    if (downloadControl.isAttachedToWindow && !isFinishing && !isDestroyed &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                        updateGeneration == rowGeneration && updateRelease == rowRelease && UpdateAvailability.channelSnapshot(applicationContext) == rowChannel) {
                        downloadUpdate()
                    }
                }.apply { tag = "update_download_action" }
                container.addView(downloadControl, matchButton(10, 60))
                addUpdateCheckButton(container, 10)
                if (feedback != null) {
                    val control = A2uiUpdateFeedbackView(this, feedback.kind, feedback.release?.tagName, updateStatusProcessorFactory)
                    updateCheckFeedbackControl = control
                    container.addView(control.view)
                }
            }
            UpdateStage.DOWNLOADING -> {
                if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this)) {
                    val progress = A2uiDownloadProgressView(this, updateDownloadProgressText(),
                        processorFactory = updateProgressProcessorFactory)
                    aboutDownloadProgress = progress
                    val owner = downloadProgressOwner
                    progress.view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(view: View) {
                            // An update may have arrived while the newly built row was not attached.
                            // Recheck both the captured owner and actual current view on the next turn.
                            postAboutProgressSync(view, Runnable {
                                if (owner != null && downloadProgressOwner === owner && aboutDownloadProgress === progress &&
                                    progress.view.isAttachedToWindow) syncVisibleDownloadProgress()
                            })
                        }
                        override fun onViewDetachedFromWindow(view: View) = Unit
                    })
                    container.addView(progress.view)
                } else {
                    container.addView(label(updateDownloadProgressText(), 14, MUTED))
                }
            }
            UpdateStage.VERIFYING -> addStaticUpdateStatus(container, UpdateStaticStatus.VERIFYING)
            UpdateStage.READY -> {
                if (installPreparation != null) {
                    container.addView(label(getString(R.string.update_verifying), 14, MUTED))
                } else {
                    val rowGeneration = updateGeneration
                    val rowChannel = updateReadyChannelSnapshot
                    val rowLaunch = lastInstallLaunch
                    val text = if (rowLaunch == null) getString(R.string.update_install, updateRelease?.tagName.orEmpty())
                        else getString(R.string.settings_update_install_retry)
                    lateinit var installControl: View
                    installControl = button(text, true) {
                        if (installControl.isAttachedToWindow && updateChannelHostResumed &&
                            !isFinishing && !isDestroyed && updateGeneration == rowGeneration &&
                            updateStage == UpdateStage.READY && updateReadyChannelSnapshot == rowChannel &&
                            lastInstallLaunch === rowLaunch) {
                            if (rowLaunch != null) lastInstallLaunch = null
                            installUpdate()
                        }
                    }.apply { tag = "update_install_action" }
                    container.addView(installControl, matchButton(10, 60))
                }
                updateSavedPath?.let { container.addView(label(getString(R.string.update_saved_to, it), 13, MUTED).apply { setPadding(0, dp(10), 0, 0) }) }
                addUpdateCheckButton(container, 10)
            }
        }
        return container
    }

    /** The same About install action remains attached while preparation completes. */
    private inner class AboutInstallPanel {
        val identity = Any()
        private val generation = updateGeneration
        private val channel = updateReadyChannelSnapshot
        private val release = updateRelease
        private val file = updateFile
        private val publicUri = updateSavedUri
        private var disposed = false
        private val statusHost = column()
        private var statusControl: A2uiUpdateStatusView? = null
        private var savedPathControl: A2uiUpdateStatusView? = null
        private var feedbackLease: A2uiLocalActionButtonView.FeedbackLease? = null
        private var shownFailure: InstallPreparation? = null
        val view = column().apply { setPadding(0, dp(12), 0, 0) }
        val install = A2uiLocalActionButtonView(this@DiPlayActivity, LocalSettingsAction.UPDATE_INSTALL,
            onAction = ::startFromClick, processorFactory = updateInstallProcessorFactory,
            buttonTag = "update_install_action", feedbackTag = "update-install-feedback")

        private fun startFromClick() {
            if (!current() || !updateChannelHostResumed || !hasWindowFocus() || aboutChannelDialogOpen || installPreparation != null) return
            feedbackLease = install.captureFeedbackLease()
            shownFailure = null
            install.clearFeedback()
            if (lastInstallLaunch != null) lastInstallLaunch = null
            aboutInstallFailure = null
            updateMessage = null
            installUpdate()
        }

        init {
            install.setEnabled(false)
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.post { if (aboutInstallPanel === this@AboutInstallPanel && v.isAttachedToWindow) refresh() }
                }
                override fun onViewDetachedFromWindow(v: View) = Unit
            })
            install.view.tag = "update_install_action"
            install.setLabel(if (lastInstallLaunch == null) getString(R.string.update_install, release?.tagName.orEmpty())
                else getString(R.string.settings_update_install_retry))
            view.addView(install.view, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            view.addView(statusHost)
            updateSavedPath?.let { path ->
                val control = A2uiUpdateStatusView.savedPath(this@DiPlayActivity, path)
                savedPathControl = control
                view.addView(control.view, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            }
            addUpdateCheckButton(view, 10)
        }

        private fun current(): Boolean = !disposed && aboutInstallPanel === this && page == "about" &&
            !isFinishing && !isDestroyed && view.isAttachedToWindow && view.isShown && updateStage == UpdateStage.READY &&
            generation == updateGeneration && channel == updateReadyChannelSnapshot && release == updateRelease && file == updateFile &&
            publicUri == updateSavedUri && generateSequence(view as View) { it.parent as? View }.any { it === updateRowHost } &&
            channel != null && release != null && file != null &&
            UpdateAvailability.isCurrent(applicationContext, channel, version(), release)

        fun owns(attempt: InstallPreparation): Boolean = current() &&
            attempt.generation == generation && attempt.channel == channel && attempt.release == release &&
            attempt.file == file && attempt.publicUri == publicUri && isInstallPageCurrent(attempt)

        fun refresh(): Boolean {
            if (!current()) return false
            val preparing = installPreparation != null
            install.setEnabled(updateChannelHostResumed && hasWindowFocus() && !aboutChannelDialogOpen && !preparing)
            if (lastInstallLaunch != null) {
                // Only a successful launch changes the label. A failure retains the
                // original binding so its click-scoped feedback lease remains valid.
                feedbackLease = null
                install.setLabel(getString(R.string.settings_update_install_retry))
            }
            if (preparing && statusControl == null) {
                statusControl = A2uiUpdateStatusView(this@DiPlayActivity, UpdateStaticStatus.VERIFYING, processorFactory = updateStatusProcessorFactory)
                statusHost.addView(requireNotNull(statusControl).view)
            } else if (!preparing && statusControl != null) {
                statusControl?.dispose(); statusControl = null; statusHost.removeAllViews()
            }
            val failure = aboutInstallFailure?.takeIf { attempt ->
                updateChannelHostResumed && isInstallPageCurrent(attempt) && attempt.generation == generation &&
                    attempt.channel == channel && attempt.release == release && attempt.file == file &&
                    attempt.publicUri == updateSavedUri && updateMessage != null
            }
            if (failure != null && shownFailure !== failure) {
                val lease = feedbackLease
                if (lease != null && install.showPersistentFeedback(R.string.update_failed, lease)) shownFailure = failure
            }
            return true
        }

        fun revoke() {
            feedbackLease = null
            shownFailure = null
            if (aboutInstallFailure != null) updateMessage = null
            aboutInstallFailure = null
            install.visibilityLost()
        }

        fun dispose() {
            if (disposed) return
            disposed = true
            feedbackLease = null
            install.dispose()
            statusControl?.dispose(); statusControl = null
            savedPathControl?.dispose(); savedPathControl = null
        }
    }

    private fun revokeAboutInstallAction() {
        val panel = aboutInstallPanel ?: return
        panel.revoke()
        if (installPreparation?.ownerToken === panel.identity) cancelInstallPreparation()
        panel.refresh()
    }

    private fun disposeAboutInstallPanel() {
        val oldPanel = aboutInstallPanel
        if (oldPanel != null && installPreparation?.ownerToken === oldPanel.identity) cancelInstallPreparation()
        if (aboutInstallFailure != null) updateMessage = null
        aboutInstallFailure = null
        aboutInstallPanel?.dispose(); aboutInstallPanel = null
    }

    private fun updateDownloadProgressText(): String =
        updateProgress?.let { getString(R.string.update_downloading, it) }
            ?: getString(R.string.update_downloading_indeterminate)

    private fun disposeAboutDownloadProgress() {
        aboutDownloadProgress?.dispose()
        aboutDownloadProgress = null
    }

    /** Update only the live About progress label for the same still-current download. */
    private fun syncVisibleDownloadProgress() {
        val owner = downloadProgressOwner ?: return
        val progress = aboutDownloadProgress ?: return
        val progressView = progress.view
        val row = updateRowHost ?: return
        if (!updateChannelHostResumed || isFinishing || isDestroyed || page != "about" ||
            !AirPlayPersistence.isPhoneBrowserMode(this) || updateStage != UpdateStage.DOWNLOADING ||
            updateGeneration != owner.generation || updateDownloadAttempt !== owner.attempt || updateRelease != owner.release ||
            !com.shilapi.xcertplay.update.UpdateDownloadAttempt.isCurrent(owner.attempt) ||
            !UpdateAvailability.isCurrent(applicationContext, owner.channel, owner.installedVersion, owner.release) ||
            !com.shilapi.xcertplay.update.UpdateDownloadAttempt.isCurrent(owner.attempt) ||
            !row.isAttachedToWindow || !row.isShown || !progressView.isAttachedToWindow || !progressView.isShown ||
            !generateSequence(progressView as View) { it.parent as? View }.any { it === row }) return
        val latestText = updateDownloadProgressText()
        progress.update(latestText)
    }

    private fun addStaticUpdateStatus(container: LinearLayout, status: UpdateStaticStatus) {
        if (page != "about" || !AirPlayPersistence.isPhoneBrowserMode(this)) {
            val resource = when (status) {
                UpdateStaticStatus.CHECKING -> R.string.update_checking
                UpdateStaticStatus.VERIFYING -> R.string.update_verifying
            }
            container.addView(label(getString(resource), 14, MUTED))
            return
        }
        val control = A2uiUpdateStatusView(this, status, processorFactory = updateStatusProcessorFactory)
        updateStatusControl = control
        container.addView(control.view)
    }

    private fun addUpdateCheckButton(container: LinearLayout, topMarginDp: Int) {
        if (page != "about" || !AirPlayPersistence.isPhoneBrowserMode(this)) {
            val rowGeneration = updateGeneration
            val rowChannel = UpdateAvailability.channelSnapshot(applicationContext)
            lateinit var checkControl: View
            checkControl = button(getString(R.string.update_check), false) {
                if (checkControl.isAttachedToWindow && !isFinishing && !isDestroyed &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    updateGeneration == rowGeneration && UpdateAvailability.channelSnapshot(applicationContext) == rowChannel) checkForUpdates()
            }.apply { tag = "update_check_action" }
            container.addView(checkControl, matchButton(topMarginDp, 60))
            return
        }
        val rowStage = updateStage
        val rowGeneration = updateGeneration
        val channelSnapshot = UpdateAvailability.channelSnapshot(applicationContext)
        lateinit var control: A2uiUpdateCheckActionView
        control = A2uiUpdateCheckActionView(
            activity = this,
            canInvoke = {
                updateCheckControl === control && !isFinishing && !isDestroyed && page == "about" &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    AirPlayPersistence.isPhoneBrowserMode(this) && UpdateAvailability.updatesSupported(applicationContext) &&
                    updateStage == rowStage && rowStage in setOf(UpdateStage.IDLE, UpdateStage.FAILED,
                        UpdateStage.AVAILABLE, UpdateStage.READY) && updateGeneration == rowGeneration &&
                    UpdateAvailability.channelSnapshot(applicationContext) == channelSnapshot
            },
            onAction = ::checkForUpdates,
            onButtonReady = ::restoreUpdateCheckFocus,
            onButtonDisposed = { updateCheckButtonDisposed() },
            enabled = rowStage != UpdateStage.CHECKING,
            onButtonMeasured = ::releaseAboutRowReservation,
            processorFactory = updateCheckProcessorFactory,
        )
        updateCheckControl = control
        updateCheckChannelSnapshot = channelSnapshot
        container.addView(control.view, matchButton(topMarginDp, 60))
    }

    /** Hold the old check-button focus while its replacement surface starts. */
    private fun holdUpdateCheckFocus(host: FrameLayout) {
        clearPendingUpdateCheckFocus?.invoke()
        val scroll = generateSequence(host.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().firstOrNull()
        val anchor = scroll?.let { UpdateFocusScroll(it, it.scrollX, it.scrollY) }
        val oldFocusable = host.isFocusable
        val oldTouchFocusable = host.isFocusableInTouchMode
        val oldDescendants = host.descendantFocusability
        host.isFocusableInTouchMode = true
        host.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val held = host.requestFocus()
        host.descendantFocusability = oldDescendants
        // Focus transfer can synchronously scroll the parent. Preserve the current viewport.
        if (held && anchor?.view?.isAttachedToWindow == true) anchor.view.scrollTo(anchor.x, anchor.y)
        if (!held || !host.isFocused) {
            host.isFocusableInTouchMode = oldTouchFocusable
            host.isFocusable = oldFocusable
            return
        }
        updateFocusScroll = anchor
        val observer = host.viewTreeObserver
        lateinit var listener: android.view.ViewTreeObserver.OnGlobalFocusChangeListener
        val clear = {
            clearPendingUpdateCheckFocus = null
            updateFocusScroll = null
            if (observer.isAlive) observer.removeOnGlobalFocusChangeListener(listener)
            host.isFocusableInTouchMode = oldTouchFocusable
            host.isFocusable = oldFocusable
        }
        listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
            if (next !== host) clearPendingUpdateCheckFocus?.invoke()
        }
        clearPendingUpdateCheckFocus = clear
        observer.addOnGlobalFocusChangeListener(listener)
    }

    /** Keep the host focused while its old Compose descendants are disposed. */
    private fun disposeUpdateCheckPreservingFocus(host: FrameLayout?) {
        val control = updateCheckControl ?: return
        val lease = clearPendingUpdateCheckFocus
        if (host == null || lease == null || !host.isFocused) {
            if (lease != null && (host == null || !host.isFocused)) lease()
            control.dispose()
            return
        }
        // Block only the retiring ComposeView's descendants. Other controls,
        // including siblings inside the update row, can still take focus.
        val oldRoot = control.view
        val rootDescendants = oldRoot.descendantFocusability
        val hostDescendants = host.descendantFocusability
        try {
            oldRoot.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            control.dispose()
        } finally {
            oldRoot.descendantFocusability = rootDescendants
            if (clearPendingUpdateCheckFocus === lease && updateRowHost === host && updateCheckControl === control) {
                if (!host.isAttachedToWindow) {
                    lease()
                } else if (!host.isFocused) {
                    val held = try {
                        host.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        host.requestFocus()
                    } finally {
                        host.descendantFocusability = hostDescendants
                    }
                    if (!held || !host.isFocused) clearPendingUpdateCheckFocus?.invoke()
                }
            }
        }
    }

    private fun restoreUpdateCheckFocus(button: View) {
        val host = updateRowHost ?: return
        if (clearPendingUpdateCheckFocus == null || !host.isFocused || !button.isAttachedToWindow ||
            !generateSequence(button as View) { it.parent as? View }.any { it === host }) return
        val scroll = updateFocusScroll
        // A user may have scrolled while the new surface was loading. Do not pull
        // the viewport or focus back to an obsolete position in that case.
        if (scroll != null && (!scroll.view.isAttachedToWindow || scroll.view.scrollX != scroll.x || scroll.view.scrollY != scroll.y)) {
            clearPendingUpdateCheckFocus?.invoke()
            return
        }
        if (updateCheckControl?.requestFocus() == true) {
            // No later post: do not overwrite a scroll made after this request.
            if (scroll?.view?.isAttachedToWindow == true) scroll.view.scrollTo(scroll.x, scroll.y)
            clearPendingUpdateCheckFocus?.invoke()
        }
    }

    private fun canChangeUpdateChannel(): Boolean =
        !isFinishing && !isDestroyed && UpdateAvailability.updatesSupported(applicationContext) &&
            updateStage !in setOf(UpdateStage.DOWNLOADING, UpdateStage.VERIFYING)

    private fun checkForUpdates() = startUpdateCheck(UpdateCheckTrigger.BUTTON)

    private fun startStableUpdateCheck(control: A2uiUpdateCheckActionView, owner: StableAboutOwner, receipt: Any) {
        if (!control.isPending("check_update", receipt) || !stableAboutCurrent(owner)) {
            staleStableAction(control, "check_update", owner, receipt, false)
            return
        }
        startUpdateCheck(UpdateCheckTrigger.BUTTON, owner.cache.request, owner.cache) {
            staleStableAction(control, "check_update", owner, receipt, false)
        }
    }

    private fun startUpdateCheck(trigger: UpdateCheckTrigger) = startUpdateCheck(trigger, null)

    private fun startUpdateCheck(trigger: UpdateCheckTrigger, expected: UpdateAvailability.RequestSnapshot?) =
        startUpdateCheck(trigger, expected, null) {}

    private fun startUpdateCheck(trigger: UpdateCheckTrigger, expected: UpdateAvailability.RequestSnapshot?,
        expectedRender: UpdateAvailability.RenderSnapshot?, onStale: () -> Unit) {
        if (isFinishing || isDestroyed || !UpdateAvailability.updatesSupported(applicationContext)) return
        if (expectedRender != null && UpdateAvailability.renderSnapshot(applicationContext, version()) != expectedRender ||
            expectedRender == null && expected != null && UpdateAvailability.requestSnapshot(applicationContext) != expected) {
            onStale()
            return
        }
        cancelInstallPreparation()
        lastInstallLaunch = null
        aboutDownloadFailure = null
        updateDownloadAttempt?.let(com.shilapi.xcertplay.update.UpdateDownloadAttempt::invalidate)
        updateDownloadAttempt = null
        downloadProgressOwner = null
        updateReadyChannelSnapshot = null
        val context = applicationContext
        val baseline = expected ?: UpdateAvailability.requestSnapshot(context)
        val checkedSnapshot = baseline.channel
        val originAboutVisit = if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this)) aboutVisitEpoch else null
        updateFailureOwner = null
        updateStage = UpdateStage.CHECKING
        updateCheckFeedback = null
        updateMessage = null
        val generation = ++updateGeneration
        aboutCheckGeneration = generation.takeIf { originAboutVisit != null }
        aboutCheckTrigger = trigger.takeIf { aboutCheckGeneration != null }
        aboutCheckVisit = originAboutVisit.takeIf { aboutCheckGeneration != null }
        aboutCheckSnapshot = checkedSnapshot.takeIf { aboutCheckGeneration != null }
        if (aboutCheckGeneration != null && updateRowHost != null) {
            syncAboutChannelFeedback()
            syncAboutUpdateHints()
            refreshAboutUpdateRow(preserveCheckFocus = trigger == UpdateCheckTrigger.BUTTON)
        } else render()
        fun restoreAbortedCheck() {
            try {
                runOnUiThread {
                    if (generation != updateGeneration || isFinishing || isDestroyed ||
                        updateStage != UpdateStage.CHECKING) return@runOnUiThread
                    restoreCurrentUpdateSelection(context)
                    if (originAboutVisit != null && (page != "about" || originAboutVisit != aboutVisitEpoch)) {
                        // An old visit cannot rebuild or refocus the current About page.
                        if (page == "about" && updateRowHost != null) {
                            syncAboutChannelFeedback()
                            syncAboutUpdateHints()
                            refreshAboutUpdateRow(preserveCheckFocus = false)
                        }
                        return@runOnUiThread
                    }
                    refreshUpdateUi(generation)
                }
            } catch (_: RuntimeException) {
                // An unavailable UI must not hide the original cancellation or fatal error.
                Log.w("DiPlay-Update", "cancelled check UI recovery unavailable")
            }
        }
        val workerClaimed = AtomicBoolean(false)
        val worker = Runnable {
            if (!workerClaimed.compareAndSet(false, true)) return@Runnable
            val outcome = try {
                updateCheckRequest(context, checkedSnapshot)
            } catch (_: CancellationException) {
                restoreAbortedCheck()
                // This is the terminal boundary of a raw Thread, not a coroutine caller.
                // The cancellation has been handled; do not report it as an update failure.
                return@Runnable
            } catch (_: InterruptedException) {
                try {
                    restoreAbortedCheck()
                } finally {
                    Thread.currentThread().interrupt()
                }
                return@Runnable
            } catch (_: Exception) {
                UpdateCheckOutcome(UpdateCheckResult.Failed, null)
            } catch (fatal: Error) {
                restoreAbortedCheck()
                throw fatal
            }
            val owner = UpdateAvailability.RequestSnapshot(checkedSnapshot, outcome.ticket?.serial ?: baseline.serial)
            val result = outcome.result
            runOnUiThread {
                if (generation != updateGeneration || isFinishing || isDestroyed || updateStage != UpdateStage.CHECKING) return@runOnUiThread
                if (originAboutVisit != null && (page != "about" || originAboutVisit != aboutVisitEpoch)) {
                    // Keep the original in-flight gate until its worker finishes, but do
                    // not attribute its result to the new visit or rebuild that page.
                    restoreCurrentUpdateSelection(context)
                    if (page == "about" && updateRowHost != null) {
                        syncAboutChannelFeedback()
                        syncAboutUpdateHints()
                        refreshAboutUpdateRow()
                    }
                    return@runOnUiThread
                }
                val (latest, latestFailed) = UpdateAvailability.latestCompletionFailed(context)
                afterUpdateCheckOwnershipRead()
                if (owner != latest) {
                    // A later failed check does not turn an actual failure into success.
                    if (result == UpdateCheckResult.Failed && owner.channel == latest.channel && latestFailed) {
                        updateFailureOwner = latest
                        updateCheckFeedback = null
                        updateMessage = getString(R.string.settings_update_check_failed)
                        if (originAboutVisit != null) updateCheckFeedback = CheckFeedback(generation, checkedSnapshot, trigger, latest, originAboutVisit, UpdateCheckFeedback.FAILED)
                        updateStage = UpdateStage.FAILED
                    } else {
                        restoreCurrentUpdateSelection(context)
                    }
                    refreshUpdateUi(generation)
                    return@runOnUiThread
                }
                if (result is UpdateCheckResult.Available && !UpdateAvailability.isCurrent(context, checkedSnapshot, version(), result.release) ||
                    result == UpdateCheckResult.UpToDate && UpdateAvailability.available(context, version()) != null) {
                    // A newer check may replace this result before the UI callback.
                    restoreCurrentUpdateSelection(context)
                    refreshUpdateUi(generation)
                    return@runOnUiThread
                }
                when (result) {
                    is UpdateCheckResult.Available -> {
                        if (originAboutVisit != null)
                            updateCheckFeedback = CheckFeedback(generation, checkedSnapshot, trigger, owner, originAboutVisit, UpdateCheckFeedback.AVAILABLE, result.release)
                        availableUpdate = result.release
                        updateRelease = result.release
                        updateStage = UpdateStage.AVAILABLE
                    }
                    UpdateCheckResult.UpToDate -> {
                        availableUpdate = null
                        updateRelease = null
                        updateCheckFeedback = null
                        updateMessage = getString(R.string.settings_update_no_available)
                        if (originAboutVisit != null) updateCheckFeedback = CheckFeedback(generation, checkedSnapshot, trigger, owner, originAboutVisit, UpdateCheckFeedback.UP_TO_DATE)
                        updateStage = UpdateStage.IDLE
                    }
                    UpdateCheckResult.Failed -> {
                        updateFailureOwner = owner
                        updateCheckFeedback = null
                        updateMessage = getString(R.string.settings_update_check_failed)
                        if (originAboutVisit != null) updateCheckFeedback = CheckFeedback(generation, checkedSnapshot, trigger, owner, originAboutVisit, UpdateCheckFeedback.FAILED)
                        updateStage = UpdateStage.FAILED
                    }
                    UpdateCheckResult.Skipped, UpdateCheckResult.Superseded -> restoreCurrentUpdateSelection(context)
                }
                refreshUpdateUi(generation)
            }
        }
        try {
            updateCheckWorker(worker)
        } catch (cancelled: CancellationException) {
            if (workerClaimed.compareAndSet(false, true)) restoreAbortedCheck()
            throw cancelled
        } catch (interrupted: InterruptedException) {
            try {
                if (workerClaimed.compareAndSet(false, true)) restoreAbortedCheck()
            } finally {
                Thread.currentThread().interrupt()
            }
            throw interrupted
        } catch (_: Exception) {
            if (workerClaimed.compareAndSet(false, true)) {
                if (generation == updateGeneration && !isFinishing && !isDestroyed &&
                    updateStage == UpdateStage.CHECKING) {
                    if (UpdateAvailability.requestSnapshot(context) != baseline ||
                        originAboutVisit != null && (page != "about" || originAboutVisit != aboutVisitEpoch)) {
                        restoreAbortedCheck()
                    } else {
                        updateFailureOwner = baseline
                        updateMessage = getString(R.string.settings_update_check_failed)
                        if (originAboutVisit != null) updateCheckFeedback = CheckFeedback(
                            generation, checkedSnapshot, trigger, baseline, originAboutVisit, UpdateCheckFeedback.FAILED)
                        updateStage = UpdateStage.FAILED
                        refreshUpdateUi(generation)
                    }
                }
            } else {
                // A scheduler that already started the task cannot revoke its result.
                Log.w("DiPlay-Update", "check worker scheduling failed after start")
            }
        } catch (fatal: Error) {
            if (workerClaimed.compareAndSet(false, true)) restoreAbortedCheck()
            throw fatal
        }
    }

    private fun restoreCurrentUpdateSelection(context: Context) {
        updateFailureOwner = null
        val current = UpdateAvailability.available(context, version())
        availableUpdate = current
        updateRelease = current
        updateFile = null
        updateSavedPath = null
        updateSavedUri = null
        updateReadyChannelSnapshot = null
        updateCheckFeedback = null
        updateMessage = null
        updateStage = if (current == null) UpdateStage.IDLE else UpdateStage.AVAILABLE
    }

    private fun openAvailableUpdate(release: UpdateRelease) {
        if (!UpdateAvailability.updatesSupported(applicationContext)) return
        updateFailureOwner = null
        updateRelease = release
        updateCheckFeedback = null
        updateMessage = null
        updateStage = UpdateStage.AVAILABLE
        page = "settings"
        settingsCategory = SettingsCategory.ABOUT
        render()
    }

    private fun refreshCachedUpdate() {
        if (isFinishing || isDestroyed) return
        val channelSnapshot = UpdateAvailability.channelSnapshot(applicationContext)
        val retiredChannelCheck = updateStage == UpdateStage.CHECKING && aboutCheckGeneration == updateGeneration &&
            aboutCheckSnapshot != channelSnapshot
        if (retiredChannelCheck) {
            ++updateGeneration
            aboutCheckGeneration = null
            aboutCheckTrigger = null
            aboutCheckVisit = null
            aboutCheckSnapshot = null
            restoreCurrentUpdateSelection(applicationContext)
        }
        val staleCheckFeedback = updateCheckFeedback?.let {
            it.generation != updateGeneration || it.channel != channelSnapshot ||
                !checkFeedbackOwnerIsCurrent(it) || it.visit != aboutVisitEpoch
        } == true
        if (staleCheckFeedback) {
            updateCheckFeedback = null
            updateMessage = null
        }
        if (updateChannelControl != null && updateChannelSnapshot != channelSnapshot) {
            updateChannelSnapshot = channelSnapshot
            // External changes invalidate an open dialog, including an A→B→A round trip.
            updateChannelControl?.refresh(invalidateOpenDialog = true)
        }
        // A result arriving after the callback's ownership check still invalidates
        // its error here, on the main thread, when the newer revision is delivered.
        val previousAvailable = availableUpdate
        val owner = updateFailureOwner
        val (latest, latestFailed) = UpdateAvailability.latestCompletionFailed(applicationContext)
        val currentFailure = updateStage == UpdateStage.FAILED && owner != null &&
            (owner == latest || owner.channel == latest.channel && latestFailed)
        val staleFailure = updateStage == UpdateStage.FAILED && owner != null && !currentFailure
        if (staleFailure) restoreCurrentUpdateSelection(applicationContext)
        if (currentFailure) updateFailureOwner = latest
        if (updateStage != UpdateStage.FAILED) updateFailureOwner = null
        // READY belongs to the epoch and cached release that produced it, even
        // after leaving About or changing the channel away and back.
        val retiredReadySelection = retireReadySelectionIfStale()
        val cached = UpdateAvailability.available(applicationContext, version())
        val homeChanged = previousAvailable != cached
        availableUpdate = cached
        // A background result cannot replace a manual check, download or verified APK.
        val canShowCache = updateStage == UpdateStage.IDLE || updateStage == UpdateStage.FAILED && !currentFailure ||
            updateStage == UpdateStage.AVAILABLE
        // A channel change may leave cache and visible stage unchanged (including READY).
        // Rebind the local action so new clicks use the current channel; a serial also
        // invalidates queued actions if the channel changes away and back before delivery.
        var rowChanged = retiredChannelCheck || staleCheckFeedback || staleFailure || retiredReadySelection || page == "about" && updateRowHost != null && updateCheckControl != null &&
            updateStage in setOf(UpdateStage.IDLE, UpdateStage.FAILED, UpdateStage.AVAILABLE, UpdateStage.READY) &&
            updateCheckChannelSnapshot != channelSnapshot
        if (canShowCache && cached != null && (updateStage != UpdateStage.AVAILABLE || updateRelease != cached)) {
            updateRelease = cached
            updateCheckFeedback = null
            updateMessage = null
            updateStage = UpdateStage.AVAILABLE
            rowChanged = true
        } else if (updateStage == UpdateStage.AVAILABLE && cached == null) {
            updateRelease = null
            updateStage = UpdateStage.IDLE
            rowChanged = true
        }
        val viewportCandidate = if (rowChanged && page == "about" &&
            updateStage in setOf(UpdateStage.IDLE, UpdateStage.AVAILABLE)) captureAboutViewport() else null
        syncAboutChannelFeedback()
        syncAboutUpdateHints()
        val stableRefreshed = syncStableAboutSnapshot()
        if (viewportCandidate != null) {
            if (stableRefreshed && aboutViewportTicket === viewportCandidate) viewportCandidate.bind(stableAboutSnapshot())
            else viewportCandidate.close()
        }
        if (rowChanged && page == "about" && updateRowHost != null && !stableRefreshed) {
            refreshAboutUpdateRow()
        } else if (rowChanged && !stableRefreshed && (page == "about" || page == "settings" && settingsCategory == SettingsCategory.ABOUT) ||
            homeChanged && page == "home") {
            render()
        }
    }

    private fun refreshAboutUpdateRow(preserveCheckFocus: Boolean = true) {
        // A channel selection must never inherit an earlier check-button focus lease.
        val host = updateRowHost ?: return
        val focusedTag = host.findFocus()?.tag
        val restoreCheck = preserveCheckFocus && (updateCheckControl?.hasFocus() == true || focusedTag == "update_check_action" ||
            (host.isFocused && clearPendingUpdateCheckFocus != null))
        if (restoreCheck && clearPendingUpdateCheckFocus == null) holdUpdateCheckFocus(host)
        if (!restoreCheck) clearPendingUpdateCheckFocus?.invoke()
        disposeUpdateCheckPreservingFocus(host)
        updateCheckControl = null
        updateCheckChannelSnapshot = null
        updateCheckFeedbackControl?.dispose()
        updateCheckFeedbackControl = null
        aboutStableManualFeedbackHost = null
        displayedStableManualFeedback = null
        updateStatusControl?.dispose()
        updateStatusControl = null
        disposeAboutDownloadProgress()
        disposeAboutInstallPanel()
        // Avoid clamping a short viewport when checking temporarily removes the row.
        host.minimumHeight = maxOf(host.minimumHeight, host.height)
        host.removeAllViews()
        val row = updateRow()
        host.addView(row)
        host.postDelayed({ if (updateRowHost === host && row.parent === host) host.minimumHeight = 0 }, 1_500L)
        if (preserveCheckFocus && !restoreCheck && focusedTag != null) host.findViewWithTag<View>(focusedTag)?.requestFocus()
    }

    private fun releaseAboutRowReservation(button: View) {
        val host = updateRowHost ?: return
        host.post {
            if (updateRowHost === host && button.isAttachedToWindow &&
                generateSequence(button as View) { it.parent as? View }.any { it === host }) host.minimumHeight = 0
        }
    }

    private fun scheduleBackgroundUpdateChecks() {
        BackgroundUpdateScheduler.scheduleSafely(applicationContext, scheduleOpenUpdateCheck)
    }

    private fun releaseIsCurrent(release: UpdateRelease, channel: UpdateChannel): Boolean =
        UpdateAvailability.isCurrent(applicationContext, channel, version(), release)

    private fun retireReadySelectionIfStale(): Boolean {
        val readySnapshot = updateReadyChannelSnapshot ?: return false
        if (updateStage != UpdateStage.READY) return false
        val selected = updateRelease
        if (selected != null && UpdateAvailability.isCurrent(applicationContext, readySnapshot, version(), selected)) return false
        val cached = UpdateAvailability.available(applicationContext, version())
        cancelInstallPreparation()
        lastInstallLaunch = null
        updateReadyChannelSnapshot = null
        updateRelease = cached
        availableUpdate = cached
        updateFile = null
        updateSavedPath = null
        updateSavedUri = null
        updateCheckFeedback = null
        updateMessage = null
        updateStage = if (cached == null) UpdateStage.IDLE else UpdateStage.AVAILABLE
        return true
    }

    private fun expireUpdateSelection() {
        updateFailureOwner = null
        updateRelease = null
        updateFile = null
        availableUpdate = null
        updateCheckFeedback = null
        updateMessage = getString(R.string.update_failed)
        updateStage = UpdateStage.FAILED
        refreshUpdateUi(updateGeneration)
    }

    internal var afterStableDownloadSnapshotRead: () -> Unit = {}

    private fun downloadStableUpdate(control: A2uiUpdateCheckActionView, owner: StableAboutOwner, receipt: Any) {
        if (!control.isPending("download_update", receipt) || !stableAboutCurrent(owner)) {
            staleStableAction(control, "download_update", owner, receipt, false)
            return
        }
        downloadUpdate(owner.cache, control, owner, receipt)
    }

    private fun downloadUpdate() = downloadUpdate(null)


    private fun downloadUpdate(expected: UpdateAvailability.RenderSnapshot?,
        control: A2uiUpdateCheckActionView? = null, owner: StableAboutOwner? = null, receipt: Any? = null) {
        if (isFinishing || isDestroyed || updateStage != UpdateStage.AVAILABLE ||
            !UpdateAvailability.updatesSupported(applicationContext)) {
            if (control != null && owner != null && receipt != null)
                staleStableAction(control, "download_update", owner, receipt, false)
            return
        }
        val release = updateRelease ?: run {
            if (control != null && owner != null && receipt != null)
                staleStableAction(control, "download_update", owner, receipt, false)
            return
        }
        if (expected != null && (expected.release != release ||
            UpdateAvailability.renderSnapshot(applicationContext, version()) != expected)) {
            if (control != null && owner != null && receipt != null)
                staleStableAction(control, "download_update", owner, receipt, false)
            return
        }
        if (expected != null) {
            afterStableDownloadSnapshotRead()
            if (control == null || owner == null || receipt == null ||
                !control.isPending("download_update", receipt) || !stableAboutCurrent(owner)) {
                if (control != null && owner != null && receipt != null)
                    staleStableAction(control, "download_update", owner, receipt, false)
                return
            }
        }
        updateFailureOwner = null
        val channelSnapshot = expected?.request?.channel ?: UpdateAvailability.channelSnapshot(applicationContext)
        val channel = channelSnapshot.channel
        val current = if (expected == null) releaseIsCurrent(release, channel)
            else UpdateAvailability.renderSnapshot(applicationContext, version()) == expected
        if (!current) {
            if (expected == null) expireUpdateSelection()
            else if (control != null && owner != null && receipt != null)
                staleStableAction(control, "download_update", owner, receipt, false)
            return
        }
        val originAboutVisit = owner?.visit
        val originRequest = expected?.request
        aboutDownloadFailure = null
        val installedVersion = version()
        val attempt = com.shilapi.xcertplay.update.UpdateDownloadAttempt.begin()
        updateDownloadAttempt = attempt
        updateStage = UpdateStage.DOWNLOADING
        updateReadyChannelSnapshot = null
        updateSavedPath = null
        updateSavedUri = null
        updateProgress = null
        updateCheckFeedback = null
        updateMessage = null
        val generation = ++updateGeneration
        downloadProgressOwner = DownloadProgressOwner(generation, channelSnapshot, release, installedVersion, attempt)
        if (originAboutVisit != null && page == "about" && AirPlayPersistence.isPhoneBrowserMode(this) && updateRowHost != null)
            refreshAboutDownloadResultUi(generation)
        else render()
        val context = applicationContext
        fun ownsAttempt(): Boolean =
            com.shilapi.xcertplay.update.UpdateDownloadAttempt.isCurrent(attempt) &&
                UpdateAvailability.isCurrent(context, channelSnapshot, installedVersion, release) &&
                com.shilapi.xcertplay.update.UpdateDownloadAttempt.isCurrent(attempt)
        fun ownsUi(): Boolean = updateDownloadAttempt === attempt && generation == updateGeneration &&
            !isFinishing && !isDestroyed && ownsAttempt()
        fun failIfOwned() {
            if (updateDownloadAttempt === attempt && generation == updateGeneration && !isFinishing && !isDestroyed) {
                updateDownloadAttempt = null
                com.shilapi.xcertplay.update.UpdateDownloadAttempt.invalidate(attempt)
                updateCheckFeedback = null
                updateMessage = getString(R.string.update_failed)
                updateStage = UpdateStage.FAILED
                refreshUpdateUi(generation)
            }
        }
        fun rejectResultIfOwned() {
            if (updateDownloadAttempt !== attempt || generation != updateGeneration || isFinishing || isDestroyed) return
            updateDownloadAttempt = null
            updateCheckFeedback = null
            val superseded = originAboutVisit != null && page == "about" && aboutVisitActive &&
                originAboutVisit == aboutVisitEpoch && AirPlayPersistence.isPhoneBrowserMode(this) &&
                UpdateAvailability.renderSnapshot(context, installedVersion) != expected
            if (superseded) {
                restoreCurrentUpdateSelection(context)
            } else {
                updateMessage = getString(R.string.update_failed)
                updateStage = UpdateStage.FAILED
            }
            refreshAboutDownloadResultUi(generation)
        }
        val worker = Runnable {
            var directoryToClean: File? = null
            var savedToClean: UpdateApkExport.Saved? = null
            val decision = java.util.concurrent.atomic.AtomicInteger(0) // 0 pending, 1 accepted, 2 rejected
            try {
                val directory = File(context.cacheDir, "update/${java.util.UUID.randomUUID()}")
                directoryToClean = directory
                // Network callbacks can be frequent; only enqueue a strictly newer percentage.
                val progressGate = com.shilapi.xcertplay.update.UpdateProgressGate()
                val outcome = try {
                    beforeUpdateDownload(directory)
                    val network = InternetNetworkSelector.require(context)
                    val checksumsFile = File(directory, UpdateCatalog.CHECKSUMS_FILE)
                    UpdateClient.download(release.checksumsUrl, checksumsFile, network::openConnection,
                        maxBytes = UpdateClient.MAXIMUM_CHECKSUM_BYTES) { _, _ -> }
                    val apkFile = File(directory, release.apkName)
                    UpdateClient.download(release.apkUrl, apkFile, network::openConnection) { written, total ->
                        val percent = total?.takeIf { it > 0 }?.let {
                            if (written >= it) 100 else (written * 100 / it).toInt().coerceIn(0, 100)
                        } ?: return@download
                        if (!progressGate.shouldPost(percent)) return@download
                        runOnUiThread {
                            if (ownsUi() && percent > (updateProgress ?: -1)) {
                                updateProgress = percent
                                if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) {
                                    syncVisibleDownloadProgress()
                                } else refreshUpdateUi(generation)
                            }
                        }
                    }
                    if (!ownsAttempt()) throw IOException("Update selection changed")
                    runOnUiThread {
                        if (ownsUi()) {
                            updateStage = UpdateStage.VERIFYING
                            refreshAboutDownloadResultUi(generation)
                        }
                    }
                    val expected = UpdateChecksums.parse(checksumsFile.readText())
                    val actual = UpdateChecksums.sha256Hex(apkFile)
                    if (!UpdateChecksums.matches(expected, release.apkName, actual)) {
                        throw IOException("Checksum mismatch for ${release.apkName}")
                    }
                    com.shilapi.xcertplay.update.UpdateApkCompatibility.requireCompatible(
                        packageManager, packageName, apkFile)
                    if (!ownsAttempt()) throw IOException("Update selection changed")
                    Result.success(apkFile)
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    directory.deleteRecursively()
                    Result.failure<File>(error)
                }
                val saved = outcome.getOrNull()?.let { apk ->
                    try {
                        UpdateApkExport.copy(context, apk, isCurrent = ::ownsAttempt)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        null
                    } catch (_: Exception) {
                        // The verified private APK remains available to the installer.
                        null
                    }
                }
                savedToClean = saved
                // The worker owns cleanup until the main thread accepts this attempt. This
                // handshake never makes the main thread wait for a provider or filesystem.
                val decided = java.util.concurrent.CountDownLatch(1)
                runOnUiThread {
                    val allowed = ownsUi()
                    if (!decision.compareAndSet(0, if (allowed) 1 else 2)) {
                        rejectResultIfOwned()
                        return@runOnUiThread
                    }
                    try {
                        if (!allowed) {
                            rejectResultIfOwned()
                            return@runOnUiThread
                        }
                        outcome.fold(
                            { file ->
                                updateRelease = release
                                updateFile = file
                                updateSavedPath = saved?.path
                                updateSavedUri = saved?.uri
                                updateReadyChannelSnapshot = channelSnapshot
                                updateStage = UpdateStage.READY
                                refreshUpdateUi(generation)
                            },
                            { failure ->
                                Log.w("DiPlay-Update", "update download failed", failure)
                                updateCheckFeedback = null
                                val reason = (failure as? com.shilapi.xcertplay.update.UpdateApkRejected)?.reason
                                    ?: R.string.update_failed
                                val currentRequest = if (originAboutVisit != null)
                                    UpdateAvailability.renderSnapshot(context, installedVersion).request else null
                                if (originAboutVisit != null && originRequest != null && currentRequest == originRequest &&
                                    page == "about" && aboutVisitActive && originAboutVisit == aboutVisitEpoch &&
                                    AirPlayPersistence.isPhoneBrowserMode(this)) {
                                    aboutDownloadFailure = AboutDownloadFailure(originAboutVisit, generation,
                                        originRequest, release, installedVersion, attempt, reason)
                                    updateMessage = null
                                    updateStage = UpdateStage.AVAILABLE
                                } else if (originAboutVisit != null && page == "about" && aboutVisitActive &&
                                    originAboutVisit == aboutVisitEpoch && currentRequest != originRequest) {
                                    // A later accepted check superseded this attempt, even if A→B→A
                                    // completed before the main-thread preference listener ran.
                                    restoreCurrentUpdateSelection(context)
                                } else {
                                    updateMessage = getString(reason)
                                    updateStage = UpdateStage.FAILED
                                }
                                refreshAboutDownloadResultUi(generation)
                            },
                        )
                    } finally { decided.countDown() }
                }
                try {
                    if (!decided.await(30, java.util.concurrent.TimeUnit.SECONDS)) decision.compareAndSet(0, 2)
                } catch (_: InterruptedException) {
                    decision.compareAndSet(0, 2)
                    Thread.currentThread().interrupt()
                }
                if (decision.get() == 2) {
                    runCatching { saved?.discard?.invoke() }
                    directory.deleteRecursively()
                }

            } catch (error: Throwable) {
                decision.compareAndSet(0, 2)
                if (decision.get() != 1) {
                    runOnUiThread { failIfOwned() }
                    runCatching { savedToClean?.discard?.invoke() }
                    runCatching { directoryToClean?.deleteRecursively() }
                }
                if (error is Error) throw error
            }
        }
        try {
            updateDownloadWorker(worker)
        } catch (error: Throwable) {
            if (error is RuntimeException && originAboutVisit != null && originRequest != null && expected != null &&
                ownsUi() && page == "about" && aboutVisitActive && originAboutVisit == aboutVisitEpoch &&
                AirPlayPersistence.isPhoneBrowserMode(this) &&
                UpdateAvailability.renderSnapshot(context, installedVersion) == expected) {
                updateDownloadAttempt = null
                com.shilapi.xcertplay.update.UpdateDownloadAttempt.invalidate(attempt)
                aboutDownloadFailure = AboutDownloadFailure(originAboutVisit, generation, originRequest,
                    release, installedVersion, null, R.string.update_failed)
                updateCheckFeedback = null
                updateMessage = null
                updateStage = UpdateStage.AVAILABLE
                refreshAboutDownloadResultUi(generation)
            } else failIfOwned()
            if (error is Error) throw error
        }
    }

    private fun isInstallPageCurrent(attempt: InstallPreparation): Boolean =
        page == attempt.page && (page != "settings" || settingsCategory == attempt.category)

    private fun cancelInstallPreparation() {
        installPreparationTimeout?.let(handler::removeCallbacks)
        installPreparationTimeout = null
        installPreparation = null
    }

    private fun installUpdate() {
        if (!updateChannelHostResumed || isFinishing || isDestroyed || updateStage != UpdateStage.READY ||
            installPreparation != null || lastInstallLaunch != null ||
            !UpdateAvailability.updatesSupported(applicationContext)) return
        val snapshot = updateReadyChannelSnapshot ?: return
        if (retireReadySelectionIfStale()) { render(); return }
        val release = updateRelease ?: return
        val file = updateFile ?: return
        val attempt = InstallPreparation(updateGeneration, snapshot, release, file, updateSavedUri, page, settingsCategory, aboutInstallPanel?.identity)
        aboutInstallFailure = null
        installPreparation = attempt
        updateCheckFeedback = null
        updateMessage = null
        refreshUpdateUi(attempt.generation)
        if (installPreparation !== attempt) return
        val fallback = Runnable { finishInstallPreparation(attempt, null) }
        installPreparationTimeout = fallback
        handler.postDelayed(fallback, 3_000L)
        val owner = java.lang.ref.WeakReference(this)
        val context = applicationContext
        try {
            updateInstallWorker(Runnable {
                val publicUri = attempt.publicUri?.takeIf {
                    com.shilapi.xcertplay.update.UpdateInstallIo.sameContent(context, it, attempt.file)
                }
                owner.get()?.runOnUiThread { owner.get()?.finishInstallPreparation(attempt, publicUri) }
            })
        } catch (_: RuntimeException) {
            // A stuck provider can occupy the only worker; private storage stays usable.
            finishInstallPreparation(attempt, null)
        }
    }

    /** Main-thread token handoff: timeout, cancellation and worker completion race only here. */
    private fun finishInstallPreparation(attempt: InstallPreparation, publicUri: Uri?) {
        if (installPreparation !== attempt) return
        cancelInstallPreparation()
        if (!updateChannelHostResumed || isFinishing || isDestroyed || updateStage != UpdateStage.READY ||
            attempt.ownerToken != null && (!hasWindowFocus() || aboutChannelDialogOpen) ||
            !isInstallPageCurrent(attempt) || updateGeneration != attempt.generation || updateReadyChannelSnapshot != attempt.channel ||
            updateRelease != attempt.release || updateFile != attempt.file || updateSavedUri != attempt.publicUri ||
            attempt.ownerToken != null && aboutInstallPanel?.identity !== attempt.ownerToken) {
            refreshUpdateUi(updateGeneration)
            return
        }
        if (!UpdateAvailability.isCurrent(applicationContext, attempt.channel, version(), attempt.release)) {
            if (retireReadySelectionIfStale()) render()
            return
        }
        val owningPanel = aboutInstallPanel?.takeIf { it.identity === attempt.ownerToken }
        lastInstallLaunch = attempt
        val started = try { updateInstallStart(attempt.file, publicUri) } catch (_: RuntimeException) { false }
        if (!started && lastInstallLaunch === attempt) {
            lastInstallLaunch = null
            if (updateChannelHostResumed && !isFinishing && !isDestroyed && updateStage == UpdateStage.READY &&
                (attempt.ownerToken == null || hasWindowFocus() && !aboutChannelDialogOpen) && isInstallPageCurrent(attempt) && updateGeneration == attempt.generation &&
                updateReadyChannelSnapshot == attempt.channel && updateRelease == attempt.release &&
                updateFile == attempt.file && updateSavedUri == attempt.publicUri &&
                UpdateAvailability.isCurrent(applicationContext, attempt.channel, version(), attempt.release)) {
                if (attempt.ownerToken == null && (attempt.page != "about" || !AirPlayPersistence.isPhoneBrowserMode(this)) ||
                    owningPanel != null && aboutInstallPanel === owningPanel && owningPanel.owns(attempt)) {
                    updateCheckFeedback = null
                    updateMessage = getString(R.string.update_failed)
                    if (owningPanel != null) aboutInstallFailure = attempt
                }
            }
        }
        refreshUpdateUi(attempt.generation)
    }

    private fun startInstaller(file: File, publicUri: Uri?): Boolean {
        if (!UpdateAvailability.updatesSupported(applicationContext)) return false
        var outcome = "preparation"
        try {
            val uri = publicUri ?: FileProvider.getUriForFile(this, "$packageName.update-apks", file)
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val installers = packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).size
            val launch = if (installers > 1) Intent.createChooser(view, null) else view
            outcome = "${if (installers > 1) "chooser" else "direct"} uri=${if (publicUri != null) "public" else "provider"} installers=$installers"
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (failure: RuntimeException) {
            Log.w("DiPlay-Update", "install failed to start: $outcome", failure)
            try {
                UpdateAvailability.recordInstall(applicationContext, System.currentTimeMillis(),
                    "$outcome failed=${failure.javaClass.simpleName}")
            } catch (_: Exception) { /* The user-visible failure must remain available. */ }
            return false
        }
        try {
            Log.i("DiPlay-Update", "install started: $outcome")
            UpdateAvailability.recordInstall(applicationContext, System.currentTimeMillis(), outcome)
        } catch (_: Exception) { /* Recording is secondary to the successful launch. */ }
        return true
    }

    /** Preserve the actual phone About viewport and other controls during a download result. */
    private fun refreshAboutDownloadResultUi(generation: Int) {
        if (generation != updateGeneration || isFinishing || isDestroyed) return
        if (page == "about" && AirPlayPersistence.isPhoneBrowserMode(this) && updateRowHost != null) {
            updateChannelControl?.refresh(invalidateOpenDialog = updateStage in setOf(UpdateStage.DOWNLOADING, UpdateStage.VERIFYING))
            syncAboutChannelFeedback()
            syncAboutUpdateHints()
            refreshAboutUpdateRow(preserveCheckFocus = false)
        } else refreshUpdateUi(generation)
    }

    private fun refreshUpdateUi(generation: Int) {
        runOnUiThread {
            if (generation != updateGeneration || isFinishing || isDestroyed ||
                !(page == "about" || page == "settings" && settingsCategory == SettingsCategory.ABOUT)) return@runOnUiThread
            if (page == "about" && aboutCheckGeneration == generation && aboutCheckVisit == aboutVisitEpoch &&
                updateRowHost != null) {
                syncAboutChannelFeedback()
                syncAboutUpdateHints()
                refreshAboutUpdateRow(preserveCheckFocus = aboutCheckTrigger != UpdateCheckTrigger.CHANNEL)
                return@runOnUiThread
            }
            if (page == "about" && aboutInstallPanel?.refresh() == true) return@runOnUiThread
            render()
        }
    }

    private fun userAgent() = "DiPlay/${version()}"

    // An opted-in connection prepares the hotspot in the controller instead of stopping at this reminder.
    private fun carHotspotOff(): Boolean =
        AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            CarHotspotSettings.reportedOff(this, com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(this)) &&
            !(CarHotspotSettings.enabled(this) && CarHotspotTethering.permitted(this))

    /**
     * Other head units: starting the hotspot needs only Android's "Modify system settings" access
     * (WRITE_SETTINGS), which the driver allows on the system screen. No ADB is involved.
     */
    private fun systemHotspotSettings(parent: LinearLayout) {
        section(parent, getString(R.string.settings_car_hotspot_control), R.drawable.ic_dp_permissions) { card ->
            toggle(card, getString(R.string.auto_car_hotspot_title),
                getString(R.string.settings_auto_car_hotspot_system_description), CarHotspotSettings.enabled(this)) { enabled ->
                CarHotspotSettings.setEnabled(this, enabled)
                if (!enabled) startupHotspotCancelled = true
                else if (!CarHotspotTethering.permitted(this)) openWriteSettingsAccess()
            }
            val permitted = CarHotspotTethering.permitted(this)
            card.addView(label(getString(if (permitted) R.string.settings_write_settings_granted
                else R.string.settings_write_settings_missing), 14, if (permitted) READY else MUTED).apply {
                setPadding(0, dp(6), 0, dp(4))
            })
            if (!permitted) {
                card.addView(button(getString(R.string.settings_write_settings_allow), false) { openWriteSettingsAccess() },
                    matchButton(8, 54))
            }
        }
    }

    private fun openWriteSettingsAccess() =
        openSystem(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))

    private fun bydAdbSettings(parent: LinearLayout) {
        if (AirPlayPersistence.loadWirelessHotspotMode(this) != WirelessHotspotMode.MANUAL) return
        if (!CarHotspotSetup.isBydHeadUnit(this)) {
            if (CarHotspotTethering.appStartSupported()) {
                Log.i("DiPlay-Hotspot", "BYD head unit not detected: hotspot control through system settings access")
                systemHotspotSettings(parent)
            } else {
                Log.i("DiPlay-Hotspot", "settings hidden: BYD head unit not detected; Android ${Build.VERSION.SDK_INT} does not let an app start tethering")
            }
            return
        }
        if (searchIndexSink != null) {
            // Index discoverable names without starting the asynchronous permission probe.
            searchIndexSink?.addAll(listOf(
                getString(R.string.byd_adb_features),
                getString(R.string.auto_car_hotspot_title),
                getString(R.string.btn_auto_apply_permissions),
            ))
            return
        }
        val controls = column().apply { visibility = View.GONE }
        bydAdbControls = controls
        parent.addView(controls)
        Thread({
            val access = runCatching { CarHotspotSetup.check(applicationContext) }
                .onFailure { Log.w("DiPlay-Hotspot", "settings ADB check failed", it) }
                .getOrDefault(LocalAdb.Access.UNREACHABLE)
            Log.i("DiPlay-Hotspot", "settings eligibility: byd=true adb=$access visible=${CarHotspotSettings.visible(true, access)}")
            runOnUiThread {
                if (bydAdbControls !== controls || isFinishing || isDestroyed) return@runOnUiThread
                if (CarHotspotSettings.visible(true, access)) {
                    controls.visibility = View.VISIBLE
                    renderBydAdbControls(controls, access)
                }
            }
        }, "diplay-hotspot-adb-check").start()
    }

    private fun renderBydAdbControls(controls: LinearLayout, access: LocalAdb.Access) {
        controls.removeAllViews()
        adbSwitches.keys.retainAll(setOf(R.string.open_after_the_car_starts))
        adbStatus = null
        controls.visibility = if (CarHotspotSettings.visible(true, access)) View.VISIBLE else View.GONE
        if (controls.visibility == View.GONE) return
        if (AirPlayPersistence.loadWirelessHotspotMode(this) != WirelessHotspotMode.MANUAL) {
            controls.visibility = View.GONE
            return
        }
        section(controls, getString(R.string.byd_adb_features), R.drawable.ic_dp_permissions) { card ->
            if (AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL) {
                adbToggle(card, R.string.auto_car_hotspot_title, R.string.auto_car_hotspot_description,
                    read = { CarHotspotSettings.enabled(this) },
                    permissions = {
                        buildList {
                            add(CarHotspotSetup.Permission.HOTSPOT)
                            if (AirPlayPersistence.loadAutoStartOnBoot(this@DiPlayActivity)) {
                                add(CarHotspotSetup.Permission.BOOT_LAUNCH)
                            }
                        }
                    }) {
                    CarHotspotSettings.setEnabled(this, it)
                    if (!it) startupHotspotCancelled = true
                }
            }
            adbStatus = label(getString(if (access == LocalAdb.Access.READY)
                R.string.adb_access_ready else R.string.adb_not_approved), 14, MUTED).also(card::addView)
            val allReady = UsbPermissionSetup.snapshot(this).values.all { it }
            if (!allReady) {
                card.addView(button(getString(R.string.btn_auto_apply_permissions), false) { autoApplyPermissions() }, matchButton(8, 54))
            } else {
                card.addView(label(getString(R.string.btn_permissions_ready), 14, READY).apply {
                    setPadding(0, dp(6), 0, dp(4))
                })
            }
        }
    }

    private fun adbToggle(parent: LinearLayout, title: Int, description: Int, read: () -> Boolean,
        needsAdb: () -> Boolean = { true },
        permissions: () -> List<CarHotspotSetup.Permission> = { emptyList() }, save: (Boolean) -> Unit) {
        val control = toggle(parent, getString(title), getString(description), read(),
            enabled = !adbSwitchChangePending && !vehicleAdbWorkInProgress()) { enabled ->
            if (updatingAdbSwitches || adbSwitchChangePending) return@toggle
            if (enabled && needsAdb()) requestAdbSwitchChange(permissions()) { save(true) }
            else save(enabled)
        }
        adbSwitches[title] = control to read
    }

    private fun requestAdbSwitchChange(permissions: List<CarHotspotSetup.Permission>, save: () -> Unit) {
        if (adbSwitchChangePending || vehicleAdbWorkInProgress()) {
            updateAdbSwitches()
            return
        }
        cancelAutomaticVehicleValidationForUserOperation(
            resumeAfter = automaticVehicleValidationInProgress || automaticVehicleValidationPending,
        )
        val app = applicationContext
        adbSwitchChangePending = true
        updateAdbSwitches()
        adbStatus?.setText(R.string.adb_checking_may_ask)
        if (page == "settings" && bydVehicleAdvancedExpanded) render()
        Thread({
            var access = LocalAdb.Access.UNREACHABLE
            val ready = runCatching {
                access = CarHotspotSetup.grant(app, permissions)
                access == LocalAdb.Access.READY && permissions.all { it.granted(app) }
            }.getOrDefault(false)
            runOnUiThread {
                adbSwitchChangePending = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val message = if (ready) {
                    if (permissions.isEmpty()) R.string.adb_access_ready else R.string.hotspot_permission_granted
                } else when (access) {
                    LocalAdb.Access.NOT_APPROVED -> R.string.adb_not_approved
                    LocalAdb.Access.UNREACHABLE -> R.string.adb_off
                    LocalAdb.Access.UNSUPPORTED -> R.string.adb_pairing_only
                    else -> R.string.hotspot_permission_failed
                }
                adbStatus?.setText(if (ready) R.string.adb_access_ready else message)
                if (ready) save()
                updateAdbSwitches()
                toast(getString(message))
                runPendingAutomaticVehicleValidation()
                // Re-enable the vehicle controls disabled while this authorization was outstanding.
                if (page == "settings" && bydVehicleAdvancedExpanded) render()
            }
        }, "diplay-adb-switch").start()
    }

    private fun updateAdbSwitches() {
        updatingAdbSwitches = true
        for ((control, read) in adbSwitches.values) {
            control.isChecked = read()
            control.isEnabled = !adbSwitchChangePending && !vehicleAdbWorkInProgress()
        }
        updatingAdbSwitches = false
    }

    private fun vehicleAdbWorkInProgress(): Boolean =
        adbCheckInProgress || vehicleProbeAuthorizationInProgress || vehicleProbeInProgress

    private fun startCarHotspotOnLaunch() {
        if (!startupHotspotEligible()) return
        val app = applicationContext
        Thread({
            val result = CarHotspotTethering.enable(app,
                isCancelled = { startupHotspotCancelled || !startupHotspotEligible() },
                log = { Log.i("DiPlay-Hotspot", it) },
            )
            runOnUiThread {
                if (isFinishing || isDestroyed || result == CarHotspotTethering.Result.CANCELLED) return@runOnUiThread
                hotspotStartupResult = result
                if (page == "home") render()
            }
        }, "diplay-hotspot-startup").start()
    }

    private fun startupHotspotEligible(): Boolean =
        CarHotspotSetup.shouldStartOnLaunch(applicationContext, CarPlayBackgroundSession.hasSession())

    private fun hotspotResultText(result: CarHotspotTethering.Result): String = getString(when (result) {
        CarHotspotTethering.Result.READY -> R.string.hotspot_control_on
        CarHotspotTethering.Result.PERMISSION_REQUIRED -> R.string.hotspot_control_missing
        CarHotspotTethering.Result.UNSUPPORTED -> R.string.hotspot_control_unsupported
        CarHotspotTethering.Result.TIMED_OUT -> R.string.hotspot_control_timeout
        else -> R.string.hotspot_control_failed
    })

    private fun carHotspotOffDialog() {
        appDialogBuilder().setTitle(getString(R.string.car_hotspot_is_off))
            .setMessage(getString(R.string.msg_car_hotspot_connect, AirPlayPersistence.loadManualHotspotSsid(this)))
            .setPositiveButton(getString(R.string.open_car_settings)) { _, _ -> openCarWifiSettings() }
            .setNeutralButton(getString(R.string.connect)) { _, _ ->
                // The driver sees the hotspot on: trust that over Android's report, or this dialog would
                // come back on every tap (#604).
                CarHotspotSettings.setOffReportIgnored(this, true)
                connect(true)
            }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    // BYD maps the AOSP tether action to its own hotspot screen; other firmware falls back to Wi-Fi settings.
    // BYD shows that screen as a dialog and closes it unless its own settings or the car home screen is on top,
    // so the home screen goes first.
    private fun repairBootStart() {
        val dialog = appDialogBuilder()
            .setTitle(getString(R.string.boot_start_repair))
            .setMessage(getString(R.string.boot_start_repair_running))
            .setNegativeButton(getString(R.string.common_cancel), null)
            .show()
        Thread({
            val result = runCatching {
                com.shilapi.xcertplay.hud.BydBootStartRepair.apply(applicationContext, packageName)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dialog.dismiss()
                val text = result?.lines?.joinToString("\n")?.let { getString(R.string.boot_start_repair_result, it) }
                    ?: getString(R.string.adb_check_failed)
                appDialogBuilder()
                    .setTitle(getString(R.string.boot_start_repair))
                    .setMessage(text)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }, "diplay-boot-repair").start()
    }

    /**
     * True on the head units this BYD settings work is for, and only those.
     *
     * DiLink 1.0 ships Android 7.1, which is also DiPlay's minimum, so this is the whole of the range
     * anyone has checked. Every BYD path below is behind this so that no other head unit changes
     * behaviour — a stock Android build of any version has no such package to find, and a newer BYD
     * build stays exactly as it is today until it can be measured on a car.
     */
    private val targetedByBydSettingsWork get() = Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1

    /**
     * True when [action] is answered by BYD's decoy rather than a real settings screen.
     *
     * The decoy accepts sixty standard android.settings actions and answers each with "the multimedia
     * system does not support this operation". Because startActivity succeeds when it reaches the
     * decoy, the intent has to be resolved first: a throw is not the only way for a screen to fail to
     * appear.
     */
    private fun answeredByBydDecoy(action: String): Boolean {
        if (!targetedByBydSettingsWork) return false
        val resolved = runCatching { packageManager.resolveActivity(Intent(action), 0) }.getOrNull()
        val info = resolved?.activityInfo ?: return false
        // The decoy is the only occupant of the package's "unsupport" package; BYD's real screens live
        // beside it, so the package name alone would not identify one.
        return info.packageName == BYD_SETTINGS_PACKAGE && info.name.contains("unsupport", ignoreCase = true)
    }

    /** Opens a BYD screen by explicit component, which intent-filter matching cannot redirect. */
    private fun openBydScreen(component: ComponentName): Boolean =
        runCatching { startActivity(Intent().setComponent(component)) }.isSuccess

    /**
     * Opens the head unit's Bluetooth screen.
     *
     * Where BYD's decoy answers android.settings.BLUETOOTH_SETTINGS, BYD's own Bluetooth manager is
     * opened instead. Every other head unit keeps the standard action, unchanged.
     */
    private fun openBluetoothSettings() {
        if (!answeredByBydDecoy(Settings.ACTION_BLUETOOTH_SETTINGS)) {
            openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        if (openBydScreen(BYD_BLUETOOTH_MANAGER)) return
        Log.w(BYD_SETTINGS_TAG, "no Bluetooth screen on this head unit")
        toast(getString(R.string.open_this_setting_from_your_car_s_settings_app))
    }

    private fun openCarWifiSettings() {
        val tether = "com.android.settings.WIFI_TETHER_SETTINGS"
        val target = packageManager.resolveActivity(Intent(tether), 0)?.activityInfo?.packageName
        // Nothing opens the AOSP hotspot screen here: either no app answers the action at all, or BYD's
        // decoy does. BYD's own screen answers android.intent.action.HOTSPOT_SETTINGS instead.
        if (target == null || answeredByBydDecoy(tether)) {
            if (targetedByBydSettingsWork && openBydScreen(BYD_HOTSPOT)) return
            // Where the decoy answers the Wi-Fi settings fallback as well, taking it would only repeat
            // the "not supported" dialog that brought the driver here. Say where the screen actually is.
            if (answeredByBydDecoy(Settings.ACTION_WIRELESS_SETTINGS)) {
                Log.w(BYD_SETTINGS_TAG, "no hotspot screen on this head unit")
                toast(getString(R.string.open_this_setting_from_your_car_s_settings_app))
                return
            }
            openSystem(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            return
        }
        if (target == "com.byd.carsettings") {
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        }
        if (runCatching { startActivity(Intent(tether)) }.isSuccess) return
        openSystem(Intent(Settings.ACTION_WIRELESS_SETTINGS))
    }

    private fun openCarClientWifiSettings() {
        val wifi = Intent(Settings.ACTION_WIFI_SETTINGS)
        if (packageManager.resolveActivity(wifi, 0)?.activityInfo?.packageName == "com.byd.carsettings") {
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        }
        openSystem(wifi)
    }

    private fun openSetupGuide(fromSettings: Boolean) {
        setupFromSettings = fromSettings
        setupStep = SetupGuide.STEP_CAR
        page = "setup"
        render()
    }

    private fun closeSetupGuide(connectNow: Boolean = false) {
        SetupGuide.markSeen(this)
        page = if (setupFromSettings) "settings" else "home"
        setupFromSettings = false
        setupStep = SetupGuide.STEP_CAR
        render()
        if (connectNow) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun dilinkLabel(generation: DiLinkGeneration) = getString(when (generation) {
        DiLinkGeneration.DILINK_3 -> R.string.dilink_3
        DiLinkGeneration.DILINK_4 -> R.string.dilink_4
        DiLinkGeneration.DILINK_5 -> R.string.dilink_5
        DiLinkGeneration.UNKNOWN -> R.string.dilink_not_sure
    })

    private fun setupGuide(content: LinearLayout) {
        val step = setupStep.coerceIn(SetupGuide.STEP_CAR, SetupGuide.STEP_DONE)
        content.addView(label(getString(R.string.setup_step_of, step + 1, SetupGuide.STEP_COUNT), 13, ACCENT, true)
            .apply { letterSpacing = .12f })
        val progress = row().apply { setPadding(0, dp(10), 0, dp(20)) }
        repeat(SetupGuide.STEP_COUNT) { index ->
            progress.addView(View(this).apply {
                background = GradientDrawable().apply {
                    setColor(if (index <= step) ACCENT else BUTTON); cornerRadius = dp(3).toFloat()
                }
            }, LinearLayout.LayoutParams(0, dp(6), 1f).apply { if (index > 0) marginStart = dp(8) })
        }
        content.addView(progress)
        when (step) {
            SetupGuide.STEP_CAR -> setupCarStep(content)
            SetupGuide.STEP_CONNECTION -> setupConnectionStep(content)
            SetupGuide.STEP_IPHONE -> setupIphoneStep(content)
            SetupGuide.STEP_FEATURES -> setupFeaturesStep(content)
            else -> setupDoneStep(content)
        }
        if (step == SetupGuide.STEP_DONE) return
        val footer = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0) }
        footer.addView(button(getString(R.string.setup_skip), false) { closeSetupGuide() },
            LinearLayout.LayoutParams(0, dp(60), 1f))
        footer.addView(space(16), LinearLayout.LayoutParams(dp(16), 1))
        footer.addView(button(getString(R.string.setup_next), true) {
            if (step == SetupGuide.STEP_CAR && SetupGuide.applyFirstSetupDefaults(this,
                    DiLinkGeneration.confirmed(this) ?: DiLinkGeneration.detect().generation,
                    phoneChosen = DiPlayPreferences.phoneAddress(this) != null)) markReconnectNeeded()
            setupStep = step + 1; render()
        },
            LinearLayout.LayoutParams(0, dp(60), 1f))
        content.addView(footer)
    }

    private fun setupTitle(content: LinearLayout, title: Int, description: String) {
        content.addView(label(getString(title), 34, TEXT, true))
        content.addView(label(description, 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
    }

    private fun setupCarStep(content: LinearLayout) {
        val detection = DiLinkGeneration.detect()
        val selected = DiLinkGeneration.confirmed(this) ?: detection.generation
        setupTitle(content, R.string.setup_car_title, when (detection.source) {
            DiLinkGeneration.Source.SYSTEM_VERSION -> getString(R.string.setup_car_detected, dilinkLabel(detection.generation))
            DiLinkGeneration.Source.LIKELY -> getString(R.string.setup_car_likely, dilinkLabel(detection.generation))
            DiLinkGeneration.Source.NONE -> getString(R.string.setup_car_unknown)
        })
        val card = card()
        card.addView(label(getString(R.string.setup_car_choose), 22, TEXT, true))
        val wide = resources.configuration.screenWidthDp >= 850
        val choices = if (wide) row() else column()
        DiLinkGeneration.entries.forEachIndexed { index, generation ->
            val chosen = generation == selected
            choices.addView(button("${if (chosen) "✓  " else ""}${dilinkLabel(generation)}", chosen) {
                DiLinkGeneration.save(this, generation)
                render()
            }, if (wide) LinearLayout.LayoutParams(0, dp(60), 1f).apply {
                topMargin = dp(12); if (index > 0) marginStart = dp(12)
            } else matchButton(12, 60))
        }
        card.addView(choices)
        detection.evidence?.let {
            card.addView(label(getString(R.string.setup_car_evidence, it), 13, MUTED).apply { setPadding(0, dp(16), 0, 0) })
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }

    private fun setupConnectionStep(content: LinearLayout) {
        setupTitle(content, R.string.setup_connection_title, getString(R.string.setup_connection_description))
        val card = card()
        wirelessLinkControls(card)
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }

    /** "Choose iPhone · <name>" once an iPhone is chosen. Before that there is no name to show, only "Choose iPhone". */
    private fun chooseIphoneTitle(): String =
        if (DiPlayPreferences.phoneAddress(this) == null) getString(R.string.choose_iphone)
        else "${getString(R.string.choose_iphone_prefix)}${DiPlayPreferences.phoneName(this)}"

    private fun setupIphoneStep(content: LinearLayout) {
        setupTitle(content, R.string.setup_iphone_title, getString(R.string.keep_bluetooth_and_wi_fi_on_your_iphone_pair_with_the_car))
        val card = card()
        val chosen = DiPlayPreferences.phoneAddress(this) != null
        card.addView(label(if (chosen) DiPlayPreferences.phoneName(this) else getString(R.string.setup_iphone_none), 22,
            if (chosen) READY else TEXT, true))
        card.addView(button(chooseIphoneTitle(), !chosen) {
            choosePhone()
        }, matchButton(16, 60))
        card.addView(button(getString(R.string.review_app_permissions), false) {
            openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }, matchButton(12, 60))
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }

    /** The warning and the button that turn both DiLink 4 cluster routes off (saving the ADB route clears both). */
    private fun clusterRouteConflict(parent: LinearLayout) {
        parent.addView(label(getString(R.string.setup_cluster_route_conflict), 16, WARNING))
        parent.addView(button(getString(R.string.setup_cluster_route_turn_off), true) {
            AirPlayPersistence.saveAdbClusterEnabled(this, false)
            ClusterActivityOutput.stopForSettings()
            markReconnectNeeded()
            render()
        }, matchButton(12, 56))
    }

    private fun setupFeaturesStep(content: LinearLayout) {
        val generation = DiLinkGeneration.current(this)
        setupTitle(content, R.string.setup_features_title, getString(R.string.setup_features_description,
            dilinkLabel(generation)))
        if (SetupGuide.hasConflictingClusterRoute(generation, AirPlayPersistence.loadDiLink4ClusterRouteEnabled(this))) {
            val warning = card()
            clusterRouteConflict(warning)
            content.addView(warning, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
        }
        val card = card()
        SetupGuide.features(generation).forEach { entry ->
            val before = card.childCount
            when (entry.feature) {
                SetupGuide.Feature.AUTO_CONNECT -> toggle(card, getString(R.string.connect_when_diplay_opens),
                    getString(R.string.default_connection_description), DiPlayPreferences.autoConnect(this)) {
                    DiPlayPreferences.saveAutoConnect(this, it)
                }
                SetupGuide.Feature.LOCATION -> toggle(card, getString(R.string.report_location_to_iphone),
                    getString(R.string.sends_precise_android_location_as_carplay_gps_data_when_th),
                    AirPlayPersistence.loadLocationReportingEnabled(this), save = ::onLocationReportingChanged)
                SetupGuide.Feature.CLUSTER_MAP -> reconnectingToggle(card,
                    getString(R.string.carplay_map_on_instrument_cluster_experimental),
                    getString(R.string.shows_the_iphone_s_cluster_map_on_the_instrument_cluster_c),
                    AirPlayPersistence.loadClusterMapEnabled(this)) {
                    AirPlayPersistence.saveClusterMapEnabled(this, it)
                    render()
                }
                SetupGuide.Feature.DILINK4_ADB_CLUSTER -> reconnectingToggle(card,
                    getString(R.string.adb_cluster_activity_mode), getString(R.string.adb_cluster_activity_description),
                    AirPlayPersistence.loadAdbClusterEnabled(this)) {
                    AirPlayPersistence.saveAdbClusterEnabled(this, it)
                    ClusterActivityOutput.stopForSettings()
                    render()
                }
                SetupGuide.Feature.BYD_NAVIGATION -> if (BydOutputSettings.available(this)) {
                    toggle(card, getString(R.string.navigation_on_hud_and_instrument_cluster),
                        getString(R.string.show_phone_navigation_arrows_distance_and_street_names_on),
                        BydOutputSettings.enabled(this)) { BydOutputSettings.setEnabled(this, it) }
                }
                SetupGuide.Feature.CALLS_ON_DASHBOARD -> toggle(card, getString(R.string.carplay_calls_on_dashboard),
                    getString(R.string.carplay_calls_on_dashboard_description),
                    BydOutputSettings.carPlayCalls(this), enabled = !adbSwitchChangePending) { applyCarPlayCalls(it) }
                SetupGuide.Feature.CALL_KEYS -> toggle(card, getString(R.string.carplay_call_controls_experimental),
                    getString(R.string.carplay_call_controls_experimental_description),
                    BydOutputSettings.carPlayCallControls(this)) { applyCallKeys(it) }
            }
            if (card.childCount > before) card.addView(setupBadges(entry))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }

    private fun setupBadges(entry: SetupGuide.Entry): LinearLayout = row().apply {
        setPadding(0, dp(2), 0, dp(14))
        fun badge(text: String, color: Int) = label(text, 12, color, true).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(10).toFloat(); setStroke(dp(1), color)
            }
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        val tested = entry.status == SetupGuide.Status.TESTED
        addView(badge(getString(if (tested) R.string.setup_badge_tested else R.string.setup_badge_experimental),
            if (tested) READY else WARNING), LinearLayout.LayoutParams(-2, -2))
        if (entry.needsAdb) addView(badge(getString(R.string.setup_badge_adb), ACCENT),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }

    private fun setupDoneStep(content: LinearLayout) {
        setupTitle(content, R.string.setup_done_title, getString(R.string.setup_done_description))
        val card = card()
        card.addView(button(getString(R.string.connect_phone), true) { closeSetupGuide(connectNow = true) }, matchButton(0, 60))
        card.addView(button(getString(R.string.settings), false) {
            SetupGuide.markSeen(this)
            setupFromSettings = false
            setupStep = SetupGuide.STEP_CAR
            page = "settings"
            render()
        }, matchButton(12, 60))
        card.addView(button(getString(R.string.done), false) { closeSetupGuide() }, matchButton(12, 60))
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }

    private fun connectionSetup(content: LinearLayout) {
        content.addView(label(getString(R.string.connection_setup), 34, TEXT, true))
        content.addView(label(getString(R.string.set_up_once_your_details_stay_saved_for_the_next_drive_cha), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
        section(content, getString(R.string.s_1_choose_your_connection)) { card -> wirelessLinkControls(card) }
        section(content, getString(R.string.s_2_pair_your_iphone)) { card ->
            card.addView(label(getString(R.string.keep_bluetooth_and_wi_fi_on_your_iphone_pair_with_the_car), 16, MUTED))
            card.addView(button(chooseIphoneTitle(), false) { choosePhone() }, matchButton(12, 60))
            card.addView(button(getString(R.string.review_app_permissions), false) {
                openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }, matchButton(12, 60))
        }
        section(content, getString(R.string.s_3_connect)) { card ->
            card.addView(label(getString(R.string.return_from_car_settings_to_diplay_then_connect_accept_the), 16, MUTED))
            card.addView(button(getString(R.string.connect_phone), true) { connect(true) }, matchButton(12, 60))
        }
        section(content, getString(R.string.prefer_a_cable)) { card ->
            card.addView(label(getString(R.string.use_a_usb_data_cable_and_the_car_s_usb_data_port_unlock_yo), 16, MUTED))
            card.addView(button(getString(R.string.connect_with_usb), false) { connect(false) }, matchButton(12, 60))
        }
    }

    private fun wirelessLinkControls(parent: LinearLayout) {
        val mode = if (pendingCarHotspotSetup) WirelessHotspotMode.MANUAL else AirPlayPersistence.loadWirelessHotspotMode(this).let { if (it == WirelessHotspotMode.WIFI_P2P) WirelessHotspotMode.MANUAL else it }
        val modes = listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI)
        val titles = listOf(getString(R.string.built_in_car_hotspot), getString(R.string.existing_wifi_title))
        val descriptions = listOf(
            getString(R.string.hotspot_mode_manual_desc),
            getString(R.string.existing_wifi_description)
        )
        val wide = resources.configuration.screenWidthDp >= 850
        val choices = if (wide) row().apply { gravity = Gravity.TOP } else column()
        parent.addView(choices)
        modes.forEachIndexed { index, candidate ->
            val option = column()
            choices.addView(option, if (wide) LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = dp(16)
            } else LinearLayout.LayoutParams(-1, -2))
            option.addView(button("${if (mode == candidate) "✓  " else ""}${titles[index]}", mode == candidate) {
                if (candidate == WirelessHotspotMode.MANUAL) {
                    pendingCarHotspotSetup = true
                    render()
                } else if (candidate == WirelessHotspotMode.EXISTING_WIFI) {
                    askHotspotCredentials(existingWifi = true) { ssid, password, _ ->
                        AirPlayPersistence.saveExistingWifiCredentials(this, ssid, password)
                        pendingCarHotspotSetup = false
                        applyWirelessLink(candidate)
                    }
                } else {
                    pendingCarHotspotSetup = false
                    applyWirelessLink(candidate)
                }
            }, matchButton(12, 60))
            option.addView(label(descriptions[index], 15, MUTED).apply { setPadding(0, dp(6), 0, dp(12)) })
        }
        if (mode == WirelessHotspotMode.MANUAL) {
            parent.addView(label(getString(R.string.hotspot_setup), 22, TEXT, true))
            parent.addView(label(getString(R.string.s_1_open_car_hotspot_settings_turn_the_hotspot_on_and_sele), 16, MUTED).apply { setPadding(0, dp(8), 0, dp(12)) })
            parent.addView(button(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() }, matchButton(0, 60))
            // Before anything is saved there is no hotspot to edit and no name to show after the dot.
            val detailsMissing = carHotspotDetailsMissing()
            parent.addView(button(if (detailsMissing) getString(R.string.save_hotspot_details_and_use_this_mode) else "${getString(R.string.edit_saved_hotspot_prefix)}${storedSsid()}", false) {
                askHotspotCredentials { ssid, password, security ->
                    saveHotspotCredentials(ssid, password, security)
                    pendingCarHotspotSetup = false
                    applyWirelessLink(WirelessHotspotMode.MANUAL)
                }
            }, matchButton(12, 60))
            parent.addView(label(if (detailsMissing) getString(R.string.finish_setup_save_your_hotspot_details_to_use_this_mode) else if (carHotspotOff()) getString(R.string.hotspot_details_off) else getString(R.string.hotspot_details_saved), 15, if (carHotspotOff()) WARNING else MUTED).apply { setPadding(0, dp(12), 0, 0) })
            val join = hotspotJoinControls ?: HotspotJoinControls(this,
                { CarPlayBackgroundSession.hasSession() }, beforeAction = { startupHotspotCancelled = true },
                labelFactory = { label(it, 15, MUTED) }, buttonFactory = { title, click -> button(title, false, click) })
                .also { hotspotJoinControls = it }
            parent.addView(join.build())
        } else if (mode == WirelessHotspotMode.EXISTING_WIFI) {
            parent.addView(label(getString(R.string.existing_wifi_instructions), 16, MUTED))
            parent.addView(button(getString(R.string.open_car_wi_fi_settings), false) { openCarClientWifiSettings() }, matchButton(12, 60))
            parent.addView(button(getString(R.string.existing_wifi_details), false) {
                askHotspotCredentials(existingWifi = true) { ssid, password, _ ->
                    AirPlayPersistence.saveExistingWifiCredentials(this, ssid, password)
                    toast(getString(R.string.saved_for_your_next_connection))
                }
            }, matchButton(12, 60))
        } else {
            parent.addView(label(getString(R.string.turn_the_car_s_wi_fi_switch_on_allow_location_nearby_devic), 16, MUTED))
            wifiDirectChannelControl(parent)
            // #755: the pause also stops the car joining a known network, such as the phone's hotspot, by itself.
            toggle(parent, getString(R.string.settings_wifi_direct_scan_pause),
                getString(R.string.settings_wifi_direct_scan_pause_description),
                AirPlayPersistence.loadWifiDirectScanPause(this)) {
                AirPlayPersistence.saveWifiDirectScanPause(this, it)
                markReconnectNeeded()
            }
            parent.addView(button(getString(R.string.open_car_wi_fi_settings), false) { openCarClientWifiSettings() }, matchButton(12, 60))
        }
    }

    private fun wifiDirectChannelLabel(channel: Int): String = if (channel == WifiP2pChannels.AUTO) {
        getString(R.string.auto)
    } else if (channel == WifiP2pChannels.AUTO_5_GHZ || channel == WifiP2pChannels.AUTO_2_4_GHZ) {
        getString(R.string.settings_wifi_direct_auto_band,
            getString(if (channel == WifiP2pChannels.AUTO_5_GHZ) R.string.s_5_ghz else R.string.s_2_4_ghz))
    } else {
        getString(R.string.wifi_direct_channel_choice, channel,
            getString(if (channel < 36) R.string.s_2_4_ghz else R.string.s_5_ghz))
    }

    private fun wifiDirectChannelControl(parent: LinearLayout) {
        val summary: (Int) -> String = {
            getString(R.string.wifi_direct_channel_summary, wifiDirectChannelLabel(it))
        }
        val control = button(summary(AirPlayPersistence.loadWifiP2pPreferredChannel(this)), false) {}
        control.setOnClickListener {
            val choices = listOf(WifiP2pChannels.AUTO) + WifiP2pChannels.bandChoices + WifiP2pChannels.channels
            val current = AirPlayPersistence.loadWifiP2pPreferredChannel(this)
            var selection = current
            appDialogBuilder().setTitle(R.string.wifi_direct_channel_title)
                .setSingleChoiceItems(choices.map(::wifiDirectChannelLabel).toTypedArray(),
                    choices.indexOf(current)) { _, which -> selection = choices[which] }
                .setPositiveButton(R.string.save) { _, _ ->
                    if (selection != current) {
                        AirPlayPersistence.saveWifiP2pPreferredChannel(this, selection)
                        control.text = summary(selection)
                        toast(getString(R.string.saved_for_your_next_connection))
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        parent.addView(control, matchButton(12, 60))
        parent.addView(label(getString(R.string.wifi_direct_channel_description), 15, MUTED).apply {
            setPadding(0, dp(6), 0, dp(6))
        })
        parent.addView(label(getString(R.string.settings_wifi_direct_band_note), 15, MUTED).apply {
            setPadding(0, 0, 0, dp(12))
        })
    }

    private fun mediaChannelControl(parent: LinearLayout) {
        val summary: (Int) -> String = {
            getString(R.string.contrib_audio_home_choice_summary, getString(R.string.contrib_audio_home_media_channel_label), channelLabel(it))
        }
        val control = button(summary(AirPlayPersistence.loadMediaAudioChannel(this)), false) {}
        control.setOnClickListener {
            val current = AirPlayPersistence.loadMediaAudioChannel(this)
            showChannelDialog(
                title = getString(R.string.contrib_audio_home_media_channel_label),
                current = current,
                navigation = false,
                onApply = { value -> applyMediaChannel(value, current, control, summary) },
            )
        }
        parent.addView(control, matchButton(12, 60))
    }

    private fun navigationChannelControl(parent: LinearLayout) {
        val summary: (Int) -> String = {
            getString(R.string.contrib_audio_home_choice_summary, getString(R.string.contrib_audio_home_nav_channel_label), channelLabel(it))
        }
        val control = button(summary(AirPlayPersistence.loadNavigationAudioChannel(this)), false) {}
        control.setOnClickListener {
            val current = AirPlayPersistence.loadNavigationAudioChannel(this)
            showChannelDialog(
                title = getString(R.string.contrib_audio_home_nav_channel_label),
                current = current,
                navigation = true,
                onApply = { value -> applyNavigationChannel(value, current, control, summary) },
            )
        }
        parent.addView(control, matchButton(10, 60))
        parent.addView(label(getString(R.string.contrib_audio_home_nav_channel_note), 14, MUTED).apply {
            setPadding(0, dp(8), 0, dp(18))
        })
    }

    private fun showChannelDialog(title: String, current: Int, navigation: Boolean, onApply: (Int) -> Unit) {
        val preview = AudioChannelPreview { channel ->
            toast(getString(R.string.contrib_audio_home_channel_preview_unavailable, channel))
        }
        val channels = AirPlayPersistence.AUDIO_CHANNELS
        val labels = channels.map(Int::toString).toTypedArray()
        var selection = current.coerceIn(channels.first, channels.last)
        appDialogBuilder().setTitle(title)
            .setSingleChoiceItems(labels, selection) { _, which ->
                selection = which
                preview.play(which, navigation)
            }
            .setPositiveButton(if (CarPlayBackgroundSession.hasSession()) getString(R.string.apply_and_reconnect) else getString(R.string.save)) { _, _ ->
                onApply(selection)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .setOnDismissListener { preview.close() }
            .show()
    }

    private fun applyMediaChannel(value: Int, previous: Int, control: Button, summary: (Int) -> String) {
        if (value == previous) return
        AirPlayPersistence.saveMediaAudioChannel(this, value)
        control.text = summary(value)
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun applyNavigationChannel(value: Int, previous: Int, control: Button, summary: (Int) -> String) {
        if (value == previous) return
        AirPlayPersistence.saveNavigationAudioChannel(this, value)
        control.text = summary(value)
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun channelLabel(value: Int): String = value.toString()

    private fun storedSsid() = AirPlayPersistence.loadManualHotspotSsid(this)
    private fun storedPassword() = AirPlayPersistence.loadManualHotspotPassphrase(this)
    private fun hotspotError(ssid: String, password: String) =
        com.shilapi.xcertplay.orchestration.ManualHotspotValidation.error(ssid, password)?.let { getString(it.messageResource()) }

    /** True until a usable car hotspot name and password are saved, as on a first run. */
    private fun carHotspotDetailsMissing() = pendingCarHotspotSetup || hotspotError(storedSsid(), storedPassword()) != null

    private fun saveHotspotCredentials(ssid: String, password: String, security: ManualHotspotSecurity) {
        AirPlayPersistence.saveManualHotspotSsid(this, ssid)
        AirPlayPersistence.saveManualHotspotPassphrase(this, password)
        AirPlayPersistence.saveManualHotspotSecurity(this, security)
        AirPlayPersistence.saveManualHotspotBand(this, com.shilapi.xcertplay.orchestration.ManualHotspotBand.AUTO)
        AirPlayPersistence.saveManualHotspotChannel(this, 0)
        markReconnectNeeded()
    }

    private fun askHotspotCredentials(existingWifi: Boolean = false, done: (String, String, ManualHotspotSecurity) -> Unit) {
        val dialogContext = appDialogContext()
        val fields = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        fields.addView(label(getString(if (existingWifi) R.string.existing_wifi_instructions else R.string.copy_these_from_the_car_s_hotspot_settings_use_5_ghz_if_av), 16, MUTED))
        val ssid = EditText(dialogContext).apply {
            hint = getString(if (existingWifi) R.string.existing_wifi_ssid else R.string.hotspot_name)
            setText(if (existingWifi) AirPlayPersistence.loadExistingWifiSsid(this@DiPlayActivity) else storedSsid())
            setSingleLine()
        }
        val password = EditText(dialogContext).apply {
            hint = getString(if (existingWifi) R.string.existing_wifi_password else R.string.hotspot_password)
            setText(if (existingWifi) AirPlayPersistence.loadExistingWifiPassphrase(this@DiPlayActivity) else storedPassword())
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        ssid.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        password.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        fun hideKeyboard() {
            val token = password.windowToken ?: ssid.windowToken
            (this.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(token, 0)
            ssid.clearFocus(); password.clearFocus()
        }
        ssid.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT) { password.requestFocus(); true } else false
        }
        password.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { hideKeyboard(); true } else false
        }
        val nameWarning = label(getString(R.string.settings_hotspot_name_non_english), 14, WARNING)
        fun updateNameWarning() {
            nameWarning.visibility = if (!existingWifi &&
                com.shilapi.xcertplay.orchestration.ManualHotspotValidation.nameMayNotReachIphone(ssid.text.toString())
            ) View.VISIBLE else View.GONE
        }
        updateNameWarning()
        ssid.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = updateNameWarning()
        })
        fields.addView(ssid); fields.addView(nameWarning); fields.addView(password)
        fields.addView(CheckBox(dialogContext).apply {
            text = getString(R.string.show_password)
            setOnCheckedChangeListener { _, checked ->
                password.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
            }
        })
        val securityModes = listOf(ManualHotspotSecurity.WPA2, ManualHotspotSecurity.WPA3_TRANSITION, ManualHotspotSecurity.WPA3)
        val securityTitles = listOf(getString(R.string.wpa2), getString(R.string.wpa3_transition), getString(R.string.wpa3))
        var protectedSecurity = AirPlayPersistence.loadManualHotspotSecurity(this)
            .takeIf { it in securityModes } ?: ManualHotspotSecurity.WPA2
        if (!existingWifi) {
            lateinit var securityControl: Button
            fun updateSecurityControl() {
                val hasPassword = password.text.isNotEmpty()
                val title = if (hasPassword) securityTitles[securityModes.indexOf(protectedSecurity)] else getString(R.string.open)
                securityControl.text = "${getString(R.string.security)} · $title"
                securityControl.isEnabled = hasPassword
            }
            securityControl = button("", false) {
                var pendingSecurity = protectedSecurity
                appDialogBuilder().setTitle(getString(R.string.security))
                    .setSingleChoiceItems(securityTitles.toTypedArray(), securityModes.indexOf(protectedSecurity)) { _, index ->
                        pendingSecurity = securityModes[index]
                    }
                    .setPositiveButton(getString(R.string.save)) { _, _ ->
                        protectedSecurity = pendingSecurity
                        updateSecurityControl()
                    }.setNegativeButton(getString(R.string.cancel), null).show()
            }
            updateSecurityControl()
            password.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = updateSecurityControl()
            })
            fields.addView(securityControl, matchButton(12, 60))
            fields.addView(label(getString(R.string.saved_for_your_next_connection), 15, MUTED))
        }
        val error = label("", 14, WARNING)
        error.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fields.addView(error)
        val dialog = appDialogBuilder().setTitle(getString(if (existingWifi) R.string.existing_wifi_details else R.string.car_hotspot_details))
            .setView(ScrollView(dialogContext).apply { addView(fields) })
            .setPositiveButton(getString(R.string.save_details), null).setNegativeButton(getString(R.string.cancel)) { _, _ -> hideKeyboard() }
            .setNeutralButton(getString(R.string.hide_keyboard), null).create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener { hideKeyboard() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = if (existingWifi) ssid.text.toString() else ssid.text.toString().trim()
                val secret = password.text.toString()
                val problem = hotspotError(name, secret)
                if (problem != null) error.text = problem
                else {
                    val security = if (secret.isEmpty()) ManualHotspotSecurity.OPEN else protectedSecurity
                    hideKeyboard(); dialog.dismiss(); done(name, secret, security)
                }
            }
        }
        dialog.show()
    }

    // "Left 20 %", "Centre · default", "Down 10 %": a signed step reads as a direction and a distance.
    private fun markerStepLabel(step: Int, negative: String, positive: String): String = when {
        step == 0 -> getString(R.string.marker_centre_default)
        step < 0 -> "$negative ${-step * CarPlayClusterDisplay.MARKER_STEP_PERCENT} %"
        else -> "$positive ${step * CarPlayClusterDisplay.MARKER_STEP_PERCENT} %"
    }

    private fun clusterMusicControls(card: LinearLayout) {
        toggle(card, getString(R.string.settings_cluster_music), getString(R.string.settings_cluster_music_description),
            ClusterMusicSettings.enabled(this)) {
            ClusterMusicSettings.saveEnabled(this, it)
            render()
        }
        if (!ClusterMusicSettings.enabled(this)) return
        choice(card, getString(R.string.settings_cluster_music_mode), listOf(
            getString(R.string.settings_cluster_music_temporary), getString(R.string.settings_cluster_music_permanent)),
            if (ClusterMusicSettings.permanent(this)) 1 else 0, reconnects = false) {
            ClusterMusicSettings.savePermanent(this, it == 1)
        }
        listOf(
            Triple("x", R.string.settings_cluster_music_horizontal, ClusterMusicSettings.x(this)),
            Triple("y", R.string.settings_cluster_music_vertical, ClusterMusicSettings.y(this)),
            Triple("size", R.string.settings_cluster_music_size, ClusterMusicSettings.size(this)),
        ).forEach { (key, title, value) ->
            card.addView(overlaySliderRow(getString(title),
                (if (key == "size") 50..150 step 5 else 5..95 step 5).toList(), value) { "$it%" }.also {
                it.onSave = { percent -> ClusterMusicSettings.save(this, key, percent) }
                val head = it.getChildAt(0) as LinearLayout
                val value = head.getChildAt(head.childCount - 1)
                value.layoutParams = (value.layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = dp(SETTINGS_BLOCK_GAP_DP)
                }
            })
        }
    }

    private fun clusterSpeedometerControls(card: LinearLayout) {
        toggle(card, getString(R.string.settings_cluster_speedometer),
            getString(R.string.settings_cluster_speedometer_description), AirPlayPersistence.loadClusterSpeedometerEnabled(this)) {
            AirPlayPersistence.saveClusterSpeedometerEnabled(this, it)
            render()
        }
        if (AirPlayPersistence.loadClusterSpeedometerEnabled(this)) {
            card.addView(overlaySliderRow(
                getString(R.string.settings_cluster_speedometer_horizontal), ClusterSpeedometerOverlay.xPercents,
                AirPlayPersistence.loadClusterSpeedometerX(this),
            ) { value -> "$value %" }.also { row ->
                row.getChildAt(0).layoutDirection = android.text.TextUtils.getLayoutDirectionFromLocale(resources.configuration.locales[0])
                row.onSave = { value -> AirPlayPersistence.saveClusterSpeedometerX(this, value) }
            })
            card.addView(overlaySliderRow(
                getString(R.string.settings_cluster_speedometer_vertical), ClusterSpeedometerOverlay.yPercents,
                AirPlayPersistence.loadClusterSpeedometerY(this),
            ) { value -> "$value %" }.also { row ->
                row.getChildAt(0).layoutDirection = android.text.TextUtils.getLayoutDirectionFromLocale(resources.configuration.locales[0])
                row.onSave = { value -> AirPlayPersistence.saveClusterSpeedometerY(this, value) }
            })
            card.addView(overlaySliderRow(
                getString(R.string.settings_cluster_speedometer_size), ClusterSpeedometerOverlay.sizePercents,
                AirPlayPersistence.loadClusterSpeedometerSize(this),
            ) { value -> "$value %" }.also { row ->
                row.getChildAt(0).layoutDirection = android.text.TextUtils.getLayoutDirectionFromLocale(resources.configuration.locales[0])
                row.onSave = { value -> AirPlayPersistence.saveClusterSpeedometerSize(this, value) }
            })
            card.addView(overlaySliderRow(
                getString(R.string.settings_cluster_speedometer_opacity), ClusterSpeedometerOverlay.opacityPercents,
                AirPlayPersistence.loadClusterSpeedometerOpacity(this),
            ) { value -> "$value %" }.also { row ->
                row.getChildAt(0).layoutDirection = android.text.TextUtils.getLayoutDirectionFromLocale(resources.configuration.locales[0])
                row.onSave = { value -> AirPlayPersistence.saveClusterSpeedometerOpacity(this, value) }
            })
        }
    }

    /** A 1%-step slider row for overlay placement; every step saves, so the card moves live. */
    private fun overlaySliderRow(title: String, values: List<Int>, current: Int, describe: (Int) -> String): OverlaySliderRow =
        OverlaySliderRow(this, title, values, current, describe)

    private inner class OverlaySliderRow(
        context: android.content.Context,
        title: String,
        private val steps: List<Int>,
        current: Int,
        private val describe: (Int) -> String,
    ) : LinearLayout(context) {
        var onSave: (Int) -> Unit = {}
        /** Fired once when the finger leaves the slider, for saves that need a reconnect. */
        var onCommit: () -> Unit = {}
        val slider: SeekBar

        init {
            orientation = VERTICAL
            val valueView = label(describe(current), 16, ACCENT, true)
            val head = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, 0) }
            head.addView(label(title, 16, TEXT, true), LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(valueView)
            addView(head)
            slider = SeekBar(context).apply {
                max = steps.lastIndex
                progress = steps.indexOf(current).coerceIn(steps.indices)
                // ProgressBar.setMinHeight needs API 29; the view minimum keeps the touch target before that.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) minHeight = dp(44) else minimumHeight = dp(44)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val value = steps[progress.coerceIn(steps.indices)]
                        valueView.text = describe(value)
                        if (fromUser) onSave(value)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) { onCommit() }
                })
            }
            addView(slider, LinearLayout.LayoutParams(-1, dp(44)))
        }
    }

    private fun overlayOffsetLabel(percent: Int, negative: String, positive: String, centre: Int): String {
        val delta = percent - centre
        return when {
            delta == 0 -> getString(R.string.marker_centre_default)
            delta < 0 -> "$negative ${-delta} %"
            else -> "$positive $delta %"
        }
    }

    private fun showClusterAccessSetup() {
        val command = "adb shell appops set $packageName GET_USAGE_STATS allow"
        val body = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        body.addView(label(getString(R.string.one_time_setup_on_this_car), 20, TEXT, true))
        body.addView(label(getString(R.string.usage_access_lets_diplay_follow_the_instrument_theme_and_m), 15, MUTED))
        body.addView(label(getString(R.string.s_1_connect_a_computer_with_adb_installed_to_the_car_using), 16, TEXT))
        body.addView(label(command, 16, TEXT).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(16), 0, dp(16))
        })
        body.addView(button(getString(R.string.copy_command), false) {
            getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                android.content.ClipData.newPlainText(getString(R.string.clipboard_usage_access), command))
            toast(getString(R.string.copied_to_the_car_clipboard_run_the_command_on_your_comput))
        }, matchButton(0, 56))
        body.addView(label(getString(R.string.cluster_adb_multi_device, packageName), 14, MUTED))
        body.addView(label(getString(R.string.s_3_tap_check_and_enable_below_this_enables_the_cluster_ma), 16, TEXT))
        val status = label(if (DiLink51ClusterMonitor.hasAccess(this)) getString(R.string.permission_enabled_ready) else getString(R.string.permission_not_enabled), 16, TEXT)
        body.addView(status)
        val dialog = appDialogBuilder().setTitle(getString(R.string.automatic_cluster_map_setup))
            .setView(ScrollView(appDialogContext()).apply { addView(body) })
            .setNegativeButton(getString(R.string.close), null)
            .setPositiveButton(getString(R.string.check_and_enable), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (DiLink51ClusterMonitor.hasAccess(this)) {
                    AirPlayPersistence.saveClusterMapEnabled(this, true)
                    DiLink51ClusterLayout.saveAutomatic(this, true)
                    dialog.dismiss()
                    render()
                    toast(getString(R.string.automatic_map_enabled_open_the_cluster_map_card_or_select))
                    reconnectIfRunning()
                } else {
                    status.text = getString(R.string.still_waiting_for_usage_access_check_that_the_command_ran)
                }
            }
        }
        dialog.show()
    }

    private fun promptEnableUsbAutoConfirm() {
        if (UsbPermissionSetup.Permission.ACCESSIBILITY.granted(this)) {
            toast(getString(R.string.usb_auto_confirm_status_on))
            return
        }
        appDialogBuilder()
            .setTitle(getString(R.string.usb_auto_confirm_title))
            .setMessage(getString(R.string.usb_auto_confirm_dialog_msg))
            .setPositiveButton(getString(R.string.btn_auto_apply_permissions)) { _, _ ->
                autoApplyPermissions()
            }
            .setNeutralButton(getString(R.string.btn_open_accessibility_setting)) { _, _ ->
                if (!UsbAutoConfirmService.openSettings(this)) {
                    toast(getString(R.string.wheel_keys_no_settings))
                }
            }
            .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                render()
            }
            .setOnCancelListener {
                render()
            }
            .show()
    }

    private fun cancelUsbPermissionSetup() {
        val operation = usbPermissionOperation
        usbPermissionOperation = null
        operation?.cancel()
        val dialog = usbPermissionDialog
        usbPermissionDialog = null
        dialog?.dismiss()
    }

    private fun autoApplyPermissions() {
        if (usbPermissionOperation != null || isFinishing || isDestroyed) return
        val operation = usbPermissionOperationFactory(applicationContext)
        usbPermissionOperation = operation
        val progress = appDialogBuilder()
            .setTitle(R.string.auto_grant_title)
            .setMessage(R.string.auto_grant_msg)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelUsbPermissionSetup() }
            .create()
        usbPermissionDialog = progress
        progress.setOnCancelListener { cancelUsbPermissionSetup() }
        progress.setOnDismissListener {
            if (usbPermissionDialog === progress) cancelUsbPermissionSetup()
        }
        progress.show()
        Thread({
            val result = operation.run()
            handler.post {
                if (usbPermissionOperation !== operation || operation.isCancelled || isFinishing || isDestroyed) {
                    return@post
                }
                usbPermissionOperation = null
                usbPermissionDialog = null
                progress.dismiss()
                render()
                if (result.complete) {
                    appDialogBuilder()
                        .setTitle(R.string.auto_grant_success_title)
                        .setMessage(R.string.auto_grant_success_msg)
                        .setPositiveButton(R.string.close, null)
                        .show()
                } else {
                    val reason = when (result.access) {
                        LocalAdb.Access.NOT_APPROVED -> getString(R.string.auto_grant_confirm_msg)
                        LocalAdb.Access.UNSUPPORTED -> getString(R.string.adb_pairing_only)
                        else -> getString(R.string.auto_grant_incomplete)
                    }
                    showManualPermissionDialog(reason)
                }
            }
        }, "diplay-auto-permission").start()
    }

    private fun showManualPermissionDialog(reason: String) {
        val phoneBrowser = AirPlayPersistence.isPhoneBrowserMode(this)
        val body = column().apply { setPadding(dp(20), dp(10), dp(20), dp(10)) }
        body.addView(label(reason, 15, MUTED).apply { setPadding(0, 0, 0, dp(12)) })

        val autoConfirmOn = UsbPermissionSetup.Permission.ACCESSIBILITY.granted(this)
        body.addView(button(if (autoConfirmOn) getString(R.string.usb_auto_confirm_status_on) else getString(R.string.btn_open_accessibility_setting), false) {
            if (!UsbAutoConfirmService.openSettings(this)) toast(getString(R.string.wheel_keys_no_settings))
        }, matchButton(0, 56).apply { if (phoneBrowser) height = ViewGroup.LayoutParams.WRAP_CONTENT })

        val overlayOn = CenterMapOverlay.permitted(this)
        body.addView(button(if (overlayOn) getString(R.string.center_map_overlay_allowed) else getString(R.string.btn_open_overlay_setting), false) {
            openOverlayPermission()
        }, matchButton(10, 56).apply { if (phoneBrowser) height = ViewGroup.LayoutParams.WRAP_CONTENT })

        UsbPermissionSetup.snapshot(this).forEach { (permission, granted) ->
            val title = getString(when (permission) {
                UsbPermissionSetup.Permission.ACCESSIBILITY -> R.string.usb_auto_confirm_title
                UsbPermissionSetup.Permission.USAGE -> R.string.center_map_auto_hide
                UsbPermissionSetup.Permission.OVERLAY -> R.string.btn_open_overlay_setting
            })
            body.addView(label("$title: ${getString(if (granted) R.string.permission_enabled_ready else R.string.permission_not_enabled)}", 14, if (granted) MUTED else WARNING))
        }
        val adbCmd = UsbPermissionSetup.manualCommand(packageName)
        body.addView(label(getString(R.string.manual_grant_cmd_hint), 14, MUTED).apply { setPadding(0, dp(12), 0, dp(6)) })
        body.addView(label(adbCmd, 13, TEXT).apply {
            if (!phoneBrowser) typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            if (!phoneBrowser) setBackgroundColor(0x22FFFFFF)
        })
        body.addView(button(getString(R.string.copy_command), false) {
            getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                android.content.ClipData.newPlainText("TiPlay ADB Command", adbCmd)
            )
            toast(getString(R.string.copied_to_the_car_clipboard_run_the_command_on_your_comput))
        }, matchButton(8, 50).apply { if (phoneBrowser) height = ViewGroup.LayoutParams.WRAP_CONTENT })

        appDialogBuilder()
            .setTitle(getString(R.string.permissions_and_connection_help))
            .setView(ScrollView(appDialogContext()).apply { addView(body) })
            .setPositiveButton(getString(R.string.close)) { _, _ -> render() }
            .show()
    }

    /** Optional guidance-volume routing through the existing wheel service. */
    private fun navigationWheelControls(card: LinearLayout) {
        toggle(card, getString(R.string.settings_navigation_wheel_volume), getString(R.string.settings_navigation_wheel_volume_description),
            NavigationWheelSettings.enabled(this)) {
            NavigationWheelSettings.setEnabled(this, it)
            render()
        }
        if (!NavigationWheelSettings.enabled(this) || WheelKeyService.connected()) return
        card.addView(label(getString(R.string.settings_navigation_wheel_service_required), 14, WARNING))
        card.addView(button(getString(R.string.wheel_keys_open_settings), false) {
            if (!UsbAutoConfirmService.openSettings(this)) toast(getString(R.string.wheel_keys_no_settings))
        }, matchButton(10, 56))
        card.addView(button(getString(R.string.wheel_keys_enable_adb), false) {
            Thread({
                val access = WheelKeyService.enableOverAdb(this)
                runOnUiThread {
                    if (access != com.shilapi.xcertplay.adb.LocalAdb.Access.READY) {
                        toast(getString(R.string.wheel_keys_adb_failed, access.name))
                    }
                    render()
                }
            }, "diplay-navigation-wheel-enable").start()
        }, matchButton(10, 56))
    }

    /** Steering-wheel keys for the dashboard map zoom and the CarPlay joystick: the switches, the key service and the keys. */
    // One place for the key service setup, above every feature that needs it.
    private fun wheelKeysSettings(card: LinearLayout) {
        // The joystick and map zoom use BYD's media and custom keys.
        val byd = CarHotspotSetup.isBydHeadUnit(this)
        val zoomAvailable = wheelMapZoomAvailable()
        val vehicleKeysOn = WheelZoomSettings.joystick(this) ||
            (zoomAvailable && WheelZoomSettings.enabled(this))
        if (WheelZoomSettings.siriKey(this) || WheelZoomSettings.mediaPlayPause(this) || vehicleKeysOn) {
            wheelKeyServiceControls(card)
        }
        siriKeyControls(card)
        toggle(card, getString(R.string.wheel_media_play_pause),
            getString(R.string.wheel_media_play_pause_description),
            WheelZoomSettings.mediaPlayPause(this)) {
            WheelZoomSettings.setMediaPlayPause(this, it)
            render()
        }
        if (WheelZoomSettings.mediaPlayPause(this)) {
            wheelKeyAssignButton(card, WheelZoomSettings.Role.MEDIA_PLAY_PAUSE,
                getString(R.string.wheel_key_role_media_play_pause))
        }
        // It acts on BYD's short voice keys (327, 304) only, which other head units never send. Once on it
        // stays reachable, like the controls below, in case the package check misses the car.
        if (byd || WheelZoomSettings.siriLongPressOnly(this)) {
            toggle(card, getString(R.string.wheel_siri_long_press_only), getString(R.string.wheel_siri_long_press_only_description),
                WheelZoomSettings.siriLongPressOnly(this)) { WheelZoomSettings.setSiriLongPressOnly(this, it) }
        }
        // Any head unit: a paired keyboard, remote or rotary controller works alongside touch.
        toggle(card, getString(R.string.settings_external_controller), getString(R.string.settings_external_controller_description),
            AirPlayPersistence.loadExternalController(this)) { AirPlayPersistence.saveExternalController(this, it) }
        // Keep previously configured controls reachable even if package detection misses the car.
        if (byd || zoomAvailable || WheelZoomSettings.joystick(this)) wheelKeyControls(card)
    }

    // Map zoom only works where the dashboard map card used to show these controls.
    private fun wheelMapZoomAvailable(): Boolean {
        if (!AirPlayPersistence.loadClusterMapEnabled(this)) return false
        val adbCluster = AdbClusterRouter.enabled(this)
        if (DiLink51ClusterLayout.supported() && !adbCluster) return false
        return adbCluster || ClusterMapPresentation.findDisplay(this) != null
    }

    private fun wheelKeyControls(card: LinearLayout) {
        val zoomAvailable = wheelMapZoomAvailable()
        if (zoomAvailable) {
            toggle(card, getString(R.string.wheel_map_zoom), getString(R.string.wheel_map_zoom_description),
                WheelZoomSettings.enabled(this)) {
                WheelZoomSettings.setEnabled(this, it)
                render()
            }
        }
        toggle(card, getString(R.string.wheel_joystick), getString(R.string.wheel_joystick_description),
            WheelZoomSettings.joystick(this)) {
            WheelZoomSettings.setJoystick(this, it)
            render()
        }
        val zoom = zoomAvailable && WheelZoomSettings.enabled(this)
        val joystick = WheelZoomSettings.joystick(this)
        if (!zoom && !joystick) return
        if (zoom) {
            val behaviours = WheelZoomSettings.Behaviour.entries
            choice(card, getString(R.string.wheel_zoom_behaviour),
                listOf(getString(R.string.wheel_zoom_behaviour_toggle), getString(R.string.wheel_zoom_behaviour_timed)),
                behaviours.indexOf(WheelZoomSettings.behaviour(this)), reconnects = false) {
                WheelZoomSettings.setBehaviour(this, behaviours[it])
            }
        }
        if (joystick) {
            toggle(card, getString(R.string.wheel_joystick_auto_off), getString(R.string.wheel_joystick_auto_off_description),
                WheelZoomSettings.joystickAutoOff(this)) { WheelZoomSettings.setJoystickAutoOff(this, it) }
        }
        for (role in WheelZoomSettings.Role.entries) {
            // A key can serve both: the mode key goes back in the joystick, the zoom keys move it.
            val zoomName = when (role) {
                WheelZoomSettings.Role.MODE -> R.string.wheel_key_role_mode
                WheelZoomSettings.Role.ZOOM_IN -> R.string.wheel_key_role_zoom_in
                WheelZoomSettings.Role.ZOOM_OUT -> R.string.wheel_key_role_zoom_out
                else -> null
            }.takeIf { zoom }
            val joystickName = when (role) {
                WheelZoomSettings.Role.MODE -> R.string.wheel_key_role_back
                WheelZoomSettings.Role.ZOOM_IN, WheelZoomSettings.Role.PREVIOUS -> R.string.wheel_key_role_previous
                WheelZoomSettings.Role.ZOOM_OUT, WheelZoomSettings.Role.NEXT -> R.string.wheel_key_role_next
                WheelZoomSettings.Role.JOYSTICK -> R.string.wheel_key_role_joystick
                WheelZoomSettings.Role.SELECT -> R.string.wheel_key_role_select
                WheelZoomSettings.Role.SIRI -> null
                WheelZoomSettings.Role.MEDIA_PLAY_PAUSE -> null
            }.takeIf { joystick }
            val names = listOfNotNull(zoomName, joystickName)
            if (names.isEmpty()) continue
            wheelKeyAssignButton(card, role, names.joinToString(" · ") { getString(it) })
        }
    }

    /** A wheel key that opens Siri on any car whose key reaches the key service. */
    private fun siriKeyControls(card: LinearLayout) {
        toggle(card, getString(R.string.wheel_siri_key), getString(R.string.wheel_siri_key_description),
            WheelZoomSettings.siriKey(this)) {
            WheelZoomSettings.setSiriKey(this, it)
            render()
        }
        if (!WheelZoomSettings.siriKey(this)) return
        toggle(card, getString(R.string.wheel_siri_double_press),
            getString(R.string.wheel_siri_double_press_description),
            WheelZoomSettings.siriDoublePress(this)) {
            WheelZoomSettings.setSiriDoublePress(this, it)
            render()
        }
        if (WheelZoomSettings.siriDoublePress(this)) {
            val intervals = WheelZoomSettings.SIRI_DOUBLE_PRESS_INTERVALS
            choice(card, getString(R.string.wheel_siri_double_press_interval),
                intervals.map { getString(R.string.fps_counter_millis, it) },
                intervals.indexOf(WheelZoomSettings.siriDoublePressIntervalMillis(this)), reconnects = false) {
                WheelZoomSettings.setSiriDoublePressIntervalMillis(this, intervals[it])
            }
            val delays = WheelZoomSettings.SIRI_TRIGGER_DELAYS
            choice(card, getString(R.string.wheel_siri_trigger_delay),
                delays.map { getString(R.string.fps_counter_millis, it) },
                delays.indexOf(WheelZoomSettings.siriTriggerDelayMillis(this)), reconnects = false) {
                WheelZoomSettings.setSiriTriggerDelayMillis(this, delays[it])
            }
        }
        wheelKeyAssignButton(card, WheelZoomSettings.Role.SIRI, getString(R.string.wheel_key_role_siri))
    }

    private fun wheelKeyServiceControls(card: LinearLayout) {
        val connected = WheelKeyService.connected()
        card.addView(label(getString(when {
            connected -> R.string.wheel_keys_service_on
            WheelKeyService.enabledInSettings(this) -> R.string.wheel_keys_service_starting
            else -> R.string.wheel_keys_service_off
        }), 14, if (connected) MUTED else WARNING))
        if (!connected) {
            card.addView(actionButton(getString(R.string.wheel_keys_enable_adb), false) {
                Thread({
                    val access = WheelKeyService.enableOverAdb(this)
                    runOnUiThread {
                        if (access != com.shilapi.xcertplay.adb.LocalAdb.Access.READY) {
                            toast(getString(R.string.wheel_keys_adb_failed, access.name))
                        }
                        render()
                    }
                }, "diplay-wheel-keys-enable").start()
            }, matchButton(10, 56))
            card.addView(button(getString(R.string.wheel_keys_open_settings), false) {
                if (!UsbAutoConfirmService.openSettings(this)) toast(getString(R.string.wheel_keys_no_settings))
            }, matchButton(10, 56))
        }
    }

    private fun wheelKeyAssignButton(card: LinearLayout, role: WheelZoomSettings.Role, name: String) {
        fun current(key: WheelKey? = WheelZoomSettings.key(this, role)) =
            getString(R.string.wheel_key_assign, name, key?.toString() ?: getString(R.string.wheel_key_none))
        lateinit var assign: android.widget.Button
        assign = button(current(), false) {
            val cancelled = { runOnUiThread {
                assign.text = current()
                applyPendingAppearanceRender()
            } }
            val refused = { taken: WheelZoomSettings.Role ->
                runOnUiThread {
                    assign.text = current()
                    toast(getString(R.string.wheel_key_in_use, getString(wheelKeyRoleName(taken))))
                    applyPendingAppearanceRender()
                }
            }
            val started = WheelKeyService.learn(role, cancelled, refused) { _, key -> runOnUiThread {
                assign.text = current(key)
                applyPendingAppearanceRender()
            } } ||
                // Without the service, keys that reach this window can still be learnt.
                ((role == WheelZoomSettings.Role.SIRI ||
                    role == WheelZoomSettings.Role.MEDIA_PLAY_PAUSE) && learnInWindow(role, cancelled, refused) {
                    assign.text = current(it)
                    applyPendingAppearanceRender()
                })
            if (started) assign.text = getString(R.string.wheel_key_press, name)
            else toast(getString(R.string.wheel_keys_service_off))
        }
        card.addView(assign, matchButton(10, 56))
    }

    private fun wheelKeyRoleName(role: WheelZoomSettings.Role): Int = when (role) {
        WheelZoomSettings.Role.MODE -> R.string.wheel_key_role_mode
        WheelZoomSettings.Role.ZOOM_IN -> R.string.wheel_key_role_zoom_in
        WheelZoomSettings.Role.ZOOM_OUT -> R.string.wheel_key_role_zoom_out
        WheelZoomSettings.Role.JOYSTICK -> R.string.wheel_key_role_joystick
        WheelZoomSettings.Role.PREVIOUS -> R.string.wheel_key_role_previous
        WheelZoomSettings.Role.NEXT -> R.string.wheel_key_role_next
        WheelZoomSettings.Role.SELECT -> R.string.wheel_key_role_select
        WheelZoomSettings.Role.SIRI -> R.string.wheel_key_role_siri
        WheelZoomSettings.Role.MEDIA_PLAY_PAUSE -> R.string.wheel_key_role_media_play_pause
    }

    private class WindowKeyLearning(
        val role: WheelZoomSettings.Role,
        val cancelled: () -> Unit,
        val refused: (WheelZoomSettings.Role) -> Unit,
        val done: (WheelKey) -> Unit,
    )

    private fun learnInWindow(role: WheelZoomSettings.Role, cancelled: () -> Unit,
        refused: (WheelZoomSettings.Role) -> Unit, done: (WheelKey) -> Unit): Boolean {
        cancelKeyLearning()
        windowLearning = WindowKeyLearning(role, cancelled, refused, done)
        handler.postDelayed(endWindowLearning, WheelKeyService.LEARNING_TIMEOUT_MILLIS)
        return true
    }

    private fun cancelKeyLearning() {
        WheelKeyService.cancelLearning()
        handler.removeCallbacks(endWindowLearning)
        val cancelled = windowLearning?.cancelled
        windowLearning = null
        cancelled?.invoke()
        applyPendingAppearanceRender()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) onAboutViewportInput()
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return super.dispatchKeyEvent(event)
        val action = windowLearningPresses.filter(
            Triple(event.deviceId, event.keyCode, event.scanCode),
            event.action == KeyEvent.ACTION_DOWN, event.repeatCount == 0,
        ) {
            val learning = windowLearning
            if (learning == null || event.keyCode == KeyEvent.KEYCODE_BACK) return@filter WheelZoomKeys.Action.PASS
            if (learning.role == WheelZoomSettings.Role.MEDIA_PLAY_PAUSE &&
                CarPlayRemoteKeys.isProtectedNavigationKey(event.keyCode)) {
                toast(getString(R.string.wheel_media_navigation_reserved))
                return@filter WheelZoomKeys.Action.CONSUME
            }
            val enabled = when (learning.role) {
                WheelZoomSettings.Role.SIRI -> WheelZoomSettings.siriKey(this)
                WheelZoomSettings.Role.MEDIA_PLAY_PAUSE -> WheelZoomSettings.mediaPlayPause(this)
                else -> false
            }
            if (inCall(this) || !enabled) {
                cancelKeyLearning()
                return@filter WheelZoomKeys.Action.PASS
            }
            handler.removeCallbacks(endWindowLearning)
            windowLearning = null
            val key = WheelKey.of(event)
            val taken = WheelZoomSettings.conflict(this, learning.role, key)
            if (taken != null) {
                Log.i(WheelKeyService.TAG, "${learning.role} key $key refused: it is the $taken key (learnt without the service)")
                learning.refused(taken)
            } else {
                WheelZoomSettings.assign(this, learning.role, key)
                Log.i(WheelKeyService.TAG, "${learning.role} key is now $key (learnt without the service)")
                learning.done(key)
            }
            WheelZoomKeys.Action.CONSUME
        }
        return action != WheelZoomKeys.Action.PASS || super.dispatchKeyEvent(event)
    }

    /** The 0.2.9 Dashboard song setting, shown once: in the BYD navigation card, or under Advanced vehicle data. */
    private fun clusterSongSwitch(card: LinearLayout) {
        toggle(card, getString(R.string.cluster_song),
            getString(R.string.cluster_song_description),
            BydOutputSettings.clusterSong(this), enabled = !adbSwitchChangePending) {
            BydOutputSettings.setClusterSong(this, it)
            if (it) checkAdbState(mayAsk = true)
            BydNavigationOutputs.clusterSongChanged(it)
        }
        toggle(card, getString(R.string.cluster_song_on_change), getString(R.string.cluster_song_on_change_description),
            BydOutputSettings.clusterSongOnChange(this), enabled = !adbSwitchChangePending) {
            BydOutputSettings.setClusterSongOnChange(this, it)
            BydNavigationOutputs.clusterSongOnChangeChanged()
        }
        toggle(card, getString(R.string.carplay_call_controls_experimental),
            getString(R.string.carplay_call_controls_experimental_description),
            BydOutputSettings.carPlayCallControls(this)) { applyCallKeys(it) }
        toggle(card, getString(R.string.carplay_calls_on_dashboard),
            getString(R.string.carplay_calls_on_dashboard_description),
            BydOutputSettings.carPlayCalls(this), enabled = !adbSwitchChangePending) { applyCarPlayCalls(it) }
    }

    private fun applyCallKeys(enabled: Boolean) {
        BydOutputSettings.setCarPlayCallControls(this, enabled)
        if (enabled && !WheelKeyService.connected()) {
            Thread({
                val access = WheelKeyService.enableOverAdb(this)
                if (access != com.shilapi.xcertplay.adb.LocalAdb.Access.READY) {
                    runOnUiThread { toast(getString(R.string.wheel_keys_adb_failed, access.name)) }
                }
            }, "diplay-call-keys-enable").start()
        }
    }

    private fun applyCarPlayCalls(enabled: Boolean) {
        BydOutputSettings.setCarPlayCalls(this, enabled)
        if (enabled) checkAdbState(mayAsk = true)
        BydNavigationOutputs.carPlayCallsChanged(enabled)
    }

    private fun advancedVehicleData(card: LinearLayout) {
        val legacyMode = BydOutputSettings.legacyVehicleProbe(this)
        card.addView(label(getString(R.string.advanced_vehicle_data_description), 14, MUTED)
            .apply { setPadding(0, dp(12), 0, 0) })
        choice(
            card,
            getString(R.string.vehicle_data_mode),
            listOf(
                getString(R.string.vehicle_data_mode_default),
                getString(R.string.vehicle_data_mode_legacy),
            ),
            if (legacyMode) 1 else 0,
            reconnects = false,
            announcesReconnect = vehicleDataSwitchesOn(),
            // A switch during ADB work would be dropped by the running step.
            enabled = !adbSwitchChangePending && !vehicleAdbWorkInProgress(),
        ) { selectVehicleDataMode(it == 1) }
        if (!legacyMode) {
            defaultVehicleData(card)
            return
        }
        val capabilities = displayedVehicleCapabilities()
        val adbText = when {
            vehicleProbeAuthorizationInProgress -> getString(R.string.adb_checking_may_ask)
            adbCheckInProgress -> getString(if (adbCheckMayAsk)
                R.string.adb_checking_may_ask else R.string.adb_checking)
            vehicleProbeInProgress || automaticVehicleValidationInProgress ->
                getString(R.string.probing_vehicle_data)
            adbCheckFailed -> getString(R.string.adb_check_failed)
            adbAccessState == null && capabilities != null -> getString(R.string.vehicle_probe_saved_automatic)
            adbAccessState == null -> getString(R.string.adb_not_checked)
            else -> adbLinkStatusText(requireNotNull(adbAccessState))
        }
        val healthy = capabilities != null && !adbCheckFailed && vehicleProbeOutcome?.error == null &&
            pendingVehicleLostFields.isEmpty() &&
            (adbAccessState == null || adbAccessState == BydAdbAccess.State.READY)
        card.addView(label(adbText, 14, if (healthy) MUTED else WARNING)
            .apply { setPadding(0, dp(12), 0, 0) })
        if (capabilities != null) {
            showVehicleProbeResults(card, capabilities)
            showVehicleDataSettings(card, capabilities)
        }
        if (vehicleProbeAuthorizationInProgress || adbCheckInProgress ||
            vehicleProbeInProgress || automaticVehicleValidationInProgress) return
        vehicleProbeOutcome?.error?.let {
            card.addView(label(getString(R.string.vehicle_probe_failed, it), 14, WARNING)
                .apply { setPadding(0, dp(10), 0, 0) })
        }
        if (pendingVehicleLostFields.isNotEmpty()) {
            card.addView(label(
                getString(
                    R.string.vehicle_probe_lost_saved_fields,
                    localizedVehicleFields(pendingVehicleLostFields),
                ),
                14,
                WARNING,
            ).apply { setPadding(0, dp(10), 0, 0) })
            card.addView(button(getString(R.string.replace_saved_vehicle_data_anyway), false) {
                replaceSavedVehicleDataAnyway()
            }, matchButton(10, 56))
        }
        val needsUserAction = capabilities == null || adbCheckFailed || vehicleProbeOutcome?.error != null ||
            pendingVehicleLostFields.isNotEmpty() ||
            adbAccessState in setOf(BydAdbAccess.State.NOT_APPROVED, BydAdbAccess.State.ADB_OFF, BydAdbAccess.State.PAIRING_ONLY)
        if (needsUserAction) {
            val title = if (adbAccessState == BydAdbAccess.State.NOT_APPROVED) {
                R.string.request_adb_authorization
            } else if (capabilities == null) {
                R.string.probe_adb_and_vehicle_data
            } else {
                R.string.probe_vehicle_data_again
            }
            card.addView(button(getString(title), false) {
                probeVehicleData(mayAsk = true)
            }.apply { isEnabled = !adbSwitchChangePending && !adbCheckInProgress }, matchButton(10, 56))
        }
    }

    private fun defaultVehicleData(card: LinearLayout) {
        val adbText = when {
            vehicleProbeAuthorizationInProgress -> getString(R.string.adb_checking_may_ask)
            adbCheckInProgress -> getString(if (adbCheckMayAsk)
                R.string.adb_checking_may_ask else R.string.adb_checking)
            vehicleProbeInProgress -> getString(R.string.probing_vehicle_data)
            adbCheckFailed -> getString(R.string.adb_check_failed)
            adbAccessState == null -> getString(R.string.adb_not_checked)
            else -> adbLinkStatusText(requireNotNull(adbAccessState))
        }
        val healthy = !adbCheckFailed && vehicleProbeOutcome?.error == null &&
            (adbAccessState == null || adbAccessState == BydAdbAccess.State.READY)
        card.addView(label(adbText, 14, if (healthy) MUTED else WARNING)
            .apply { setPadding(0, dp(12), 0, 0) })
        val busy = vehicleProbeAuthorizationInProgress || adbCheckInProgress || vehicleProbeInProgress
        if (!busy && adbAccessState == BydAdbAccess.State.READY) {
            defaultVehicleStatus?.let { showDefaultVehicleReadings(card, it) }
        }
        vehicleProbeOutcome?.error?.let {
            card.addView(label(getString(R.string.vehicle_probe_failed, it), 14, WARNING)
                .apply { setPadding(0, dp(10), 0, 0) })
        }
        showVehicleDataSettings(card, capabilities = null)
        if (!busy) {
            card.addView(button(getString(R.string.check_adb_access), false) {
                checkAdbState(mayAsk = true)
            }.apply { isEnabled = !adbSwitchChangePending }, matchButton(10, 56))
        }
    }

    /** The last default-mode reads; a value an enabled switch needs is a warning when missing. */
    private fun showDefaultVehicleReadings(card: LinearLayout, status: BydAdbAccess.Status) {
        fun reading(value: String?, unreadable: Int, needed: Boolean) {
            val text = value ?: getString(unreadable).takeIf { needed } ?: return
            card.addView(label(text, 14, if (value != null) MUTED else WARNING))
        }
        val battery = status.batteryPercent?.let { percent ->
            status.rangeKm?.let { getString(R.string.adb_battery_reading, percent.roundToInt(), it) }
        }
        reading(battery, R.string.adb_battery_unreadable, BydOutputSettings.batteryToIphone(this))
        reading(status.speedKmh?.let { getString(R.string.adb_vehicle_speed_reading, it.roundToInt()) },
            R.string.adb_vehicle_speed_unreadable, BydOutputSettings.wheelSpeedToIphone(this))
        reading(status.gear?.let { getString(R.string.adb_vehicle_gear_reading, it.letter.toString()) },
            R.string.adb_vehicle_gear_unreadable,
            BydOutputSettings.wheelSpeedToIphone(this) || BydOutputSettings.videoWhileParked(this))
    }

    private fun selectVehicleDataMode(legacyMode: Boolean) {
        if (adbSwitchChangePending) return
        // A stale mode dialog must also invalidate a probe when the Boolean stays the same.
        synchronized(vehicleOperationLock) { vehicleProbeGeneration++ }
        vehicleProbeAuthorizationInProgress = false
        vehicleProbeInProgress = false
        if (!legacyMode) {
            cancelAutomaticVehicleValidationForUserOperation(resumeAfter = false)
            synchronized(vehicleOperationLock) {
                BydOutputSettings.setLegacyVehicleProbe(this, false)
            }
            vehicleProbeOutcome = null
            pendingVehicleReplacement = null
            pendingVehicleLostFields = emptySet()
            defaultVehicleStatus = null
            render()
            // The session was built from the legacy probe; apply once the default reads succeed.
            vehicleDataReconnectPending = vehicleDataSwitchesOn()
            if (vehicleDataReconnectPending) checkAdbState(mayAsk = true)
            return
        }
        if (BydVehicleFieldStore.load(this) == null) {
            probeVehicleData(mayAsk = true, activateLegacyModeOnSuccess = true)
            return
        }
        synchronized(vehicleOperationLock) {
            BydOutputSettings.setLegacyVehicleProbe(this, true)
        }
        vehicleProbeOutcome = null
        pendingVehicleReplacement = null
        pendingVehicleLostFields = emptySet()
        scheduleAutomaticVehicleValidation()
        render()
        // With every vehicle-data switch off, the mode changes nothing CarPlay was told.
        if (vehicleDataSwitchesOn()) reconnectForVehicleSetting()
    }

    // Probe results are saved before they are shown, so the saved snapshot is the newest without
    // trusting the clock.
    private fun displayedVehicleCapabilities(): BydVehicleCapabilities? =
        BydVehicleFieldStore.load(this) ?: vehicleProbeOutcome?.capabilities

    private fun localizedVehicleFields(fields: Set<BydVehicleField>): String = fields.map { field ->
        getString(when (field) {
            BydVehicleField.SPEED -> R.string.vehicle_field_speed
            BydVehicleField.GEAR -> R.string.vehicle_field_gear
            BydVehicleField.SOC, BydVehicleField.RANGE, BydVehicleField.REMAINING_KWH ->
                R.string.vehicle_field_battery
            BydVehicleField.BMS_STATE -> R.string.vehicle_field_charging
        })
    }.distinct().joinToString()

    private fun replaceSavedVehicleDataAnyway() {
        val candidate = pendingVehicleReplacement ?: return
        // Never over a snapshot saved since the comparison; a failed write is shown, not thrown.
        val error = runCatching {
            BydVehicleFieldStore.replaceAnyway(applicationContext, pendingVehicleReplacementExpected, candidate)
        }.fold(
            onSuccess = { replaced -> if (replaced) null else getString(R.string.vehicle_probe_snapshot_changed) },
            onFailure = { it.message ?: it.javaClass.simpleName },
        )
        Log.i(BYD_VEHICLE_TAG, "user replaced saved vehicle data error=${error ?: "none"}")
        pendingVehicleReplacement = null
        pendingVehicleLostFields = emptySet()
        vehicleProbeOutcome = error?.let { BydVehicleProbeOutcome(BydAdbAccess.State.READY, error = it) }
        render()
    }

    private fun showVehicleProbeResults(card: LinearLayout, capabilities: BydVehicleCapabilities) {
        val catalogFields = capabilities.fields.values.count { it.address?.source == BydFieldSource.FIRMWARE }
        card.addView(label(getString(if (capabilities.catalogAvailable)
            R.string.vehicle_probe_catalog_ready else R.string.vehicle_probe_catalog_fallback, catalogFields),
            14, if (capabilities.catalogAvailable) MUTED else WARNING).apply { setPadding(0, dp(14), 0, 0) })

        val speed = capabilities.result(BydVehicleField.SPEED)
        val speedValue = speed.value
        val speedText = when {
            speedValue != null -> getString(R.string.adb_vehicle_speed_reading, speedValue.roundToInt())
            speed.supported -> getString(R.string.vehicle_probe_cached_supported, getString(R.string.vehicle_field_speed))
            else -> getString(R.string.adb_vehicle_speed_unreadable)
        }
        card.addView(label(speedText, 14, if (speed.supported) MUTED else WARNING))
        val gear = capabilities.result(BydVehicleField.GEAR)
        val gearValue = gear.value
        val gearText = when {
            gearValue != null -> getString(R.string.adb_vehicle_gear_reading, gearLetter(gearValue.toInt()))
            gear.supported -> getString(R.string.vehicle_probe_cached_supported, getString(R.string.vehicle_field_gear))
            else -> getString(R.string.adb_vehicle_gear_unreadable)
        }
        card.addView(label(gearText, 14, if (gear.supported) MUTED else WARNING))

        if (capabilities.batterySupported) {
            val percentValue = capabilities.result(BydVehicleField.SOC).value
            val rangeValue = capabilities.result(BydVehicleField.RANGE).value
            val energy = capabilities.result(BydVehicleField.REMAINING_KWH).value
            card.addView(label(if (percentValue == null || rangeValue == null) {
                getString(R.string.vehicle_probe_cached_supported, getString(R.string.vehicle_field_battery))
            } else if (energy != null) {
                getString(R.string.vehicle_probe_battery_reading,
                    percentValue.roundToInt(), rangeValue.roundToInt(), energy)
            } else {
                getString(R.string.vehicle_probe_battery_without_energy,
                    percentValue.roundToInt(), rangeValue.roundToInt())
            }, 14, if (energy != null || percentValue == null) MUTED else WARNING))
        } else {
            card.addView(label(getString(R.string.adb_battery_unreadable), 14, WARNING))
        }
        val charging = capabilities.result(BydVehicleField.BMS_STATE)
        val chargingValue = charging.value
        val chargingText = when {
            chargingValue != null -> getString(R.string.vehicle_probe_charging_state, chargingValue.toInt())
            charging.supported -> getString(R.string.vehicle_probe_cached_supported, getString(R.string.vehicle_field_charging))
            else -> getString(R.string.vehicle_probe_charging_unreadable)
        }
        card.addView(label(chargingText, 14, if (charging.supported) MUTED else WARNING))
    }

    private fun showVehicleDataSettings(card: LinearLayout, capabilities: BydVehicleCapabilities?) {
        toggle(card, getString(R.string.bt_suspend_during_carplay), getString(R.string.bt_suspend_during_carplay_description),
            AirPlayPersistence.loadBtSuspendDuringCarplay(this), enabled = !adbSwitchChangePending) {
            AirPlayPersistence.saveBtSuspendDuringCarplay(this, it)
            markReconnectNeeded()
            if (it) checkAdbState(mayAsk = true)
        }
        if (AirPlayPersistence.loadBtSuspendDuringCarplay(this)) {
            val delays = listOf(5, 10, 15, 30)
            choice(card, getString(R.string.bt_suspend_delay), delays.map { getString(R.string.bt_suspend_delay_option, it) },
                delays.indexOf(AirPlayPersistence.loadBtSuspendDelaySeconds(this)).coerceAtLeast(0), reconnects = false) {
                AirPlayPersistence.saveBtSuspendDelaySeconds(this, delays[it])
                markReconnectNeeded()
            }
        }
        if (capabilities == null || capabilities.batterySupported) {
            toggle(card, getString(R.string.car_battery_for_the_iphone),
                getString(R.string.car_battery_for_the_iphone_description),
                BydOutputSettings.batteryToIphone(this), enabled = !adbSwitchChangePending) {
                BydOutputSettings.setBatteryToIphone(this, it)
                onVehicleDataSettingChanged(it)
            }
            val connectors = EvChargingConnectors.entries
            choice(card, getString(R.string.charging_connectors), connectors.map { it.localizedLabel(this) },
                connectors.indexOf(BydOutputSettings.chargingConnectors(this))) {
                BydOutputSettings.setChargingConnectors(this, connectors[it])
            }
            val lowCharge = BydOutputSettings.lowChargePresets
            choice(card, getString(R.string.low_charge_warning), lowCharge.map {
                    getString(if (it == BydOutputSettings.DEFAULT_LOW_CHARGE_PERCENT)
                        R.string.percent_default else R.string.percent_value, it)
                }, lowCharge.indexOf(BydOutputSettings.lowChargePercent(this)).coerceAtLeast(0), reconnects = false) {
                BydOutputSettings.setLowChargePercent(this, lowCharge[it])
            }
        }
        if (capabilities == null || capabilities.motionSupported) {
            toggle(card, getString(R.string.wheel_speed_for_tunnels),
                getString(R.string.wheel_speed_for_tunnels_description),
                BydOutputSettings.wheelSpeedToIphone(this), enabled = !adbSwitchChangePending) {
                BydOutputSettings.setWheelSpeedToIphone(this, it)
                onVehicleDataSettingChanged(it)
            }
        }
        if (capabilities == null || capabilities.gearSupported) {
            toggle(card, getString(R.string.video_while_parked),
                getString(R.string.video_while_parked_description),
                BydOutputSettings.videoWhileParked(this), enabled = !adbSwitchChangePending) {
                BydOutputSettings.setVideoWhileParked(this, it)
                onVehicleDataSettingChanged(it)
            }
        }
    }

    private fun onVehicleDataSettingChanged(enabled: Boolean) {
        if (!enabled) {
            reconnectForVehicleSetting()
        } else if (BydOutputSettings.legacyVehicleProbe(this)) {
            scheduleAutomaticVehicleValidation()
            reconnectForVehicleSetting()
        } else {
            // Default mode applies the switch once a check reads what the enabled switches need.
            vehicleDataReconnectPending = true
            checkAdbState(mayAsk = true)
        }
    }

    // The approval dialog can open only after an explicit user action.
    private fun checkAdbState(mayAsk: Boolean) {
        if (adbSwitchChangePending || vehicleAdbWorkInProgress()) return
        val legacy = BydOutputSettings.legacyVehicleProbe(this)
        // Only a validation this check interrupts runs again; a Dashboard switch needs no vehicle check.
        cancelAutomaticVehicleValidationForUserOperation(
            resumeAfter = automaticVehicleValidationInProgress || automaticVehicleValidationPending,
        )
        val generation = ++adbCheckGeneration
        adbCheckInProgress = true
        adbCheckMayAsk = mayAsk
        adbCheckFailed = false
        render()
        val backend = BydVehicleSettingsBackendProvider.current
        backend.execute("diplay-adb-state") {
            val result = runCatching {
                if (legacy) {
                    BydAdbAccess.Status(backend.checkState(applicationContext, mayAsk))
                } else {
                    // The default battery path must publish its first sample before CarPlay reconnects.
                    backend.check(applicationContext, mayAsk)
                }
            }
            runOnUiThread {
                val current = generation == adbCheckGeneration
                if (current) {
                    adbCheckInProgress = false
                    adbCheckMayAsk = false
                }
                if (!current || isFinishing || isDestroyed) return@runOnUiThread
                adbCheckFailed = result.isFailure
                val status = result.getOrNull()
                adbAccessState = status?.state
                if (!legacy) defaultVehicleStatus = status
                if (!legacy && adbAccessState == BydAdbAccess.State.READY) {
                    vehicleProbeOutcome = null
                }
                render()
                // A check the driver asked for also says its result where they look: the status line
                // above the button changed so quietly that the button seemed to do nothing (#724).
                if (mayAsk) toast(status?.state?.let(::adbLinkStatusText) ?: getString(R.string.adb_check_failed))
                // Unreadable data keeps the current connection; the page shows what is missing.
                if (!legacy && vehicleDataReconnectPending && status?.state == BydAdbAccess.State.READY &&
                    enabledVehicleDataReadable(null, status)) {
                    vehicleDataReconnectPending = false
                    reconnectForVehicleSetting()
                }
                runPendingAutomaticVehicleValidation()
            }
        }
    }

    /** First probe or user retry: one click handles ADB authorization, probing and persistence. */
    private fun probeVehicleData(mayAsk: Boolean) =
        probeVehicleData(mayAsk, activateLegacyModeOnSuccess = false)

    private fun probeVehicleData(mayAsk: Boolean, activateLegacyModeOnSuccess: Boolean) {
        if (adbSwitchChangePending || vehicleAdbWorkInProgress()) return
        val expectedLegacyMode = BydOutputSettings.legacyVehicleProbe(this)
        val expectedSnapshot = cancelAutomaticVehicleValidationForUserOperation(resumeAfter = false)
        val generation = ++vehicleProbeGeneration
        vehicleProbeAuthorizationInProgress = mayAsk
        vehicleProbeInProgress = !mayAsk
        adbCheckFailed = false
        pendingVehicleReplacement = null
        pendingVehicleLostFields = emptySet()
        Log.i(BYD_VEHICLE_TAG, "user vehicle probe starting mayAsk=$mayAsk")
        render()
        val backend = BydVehicleSettingsBackendProvider.current
        backend.execute("diplay-byd13-probe") {
            val app = applicationContext
            val attempt = runCatching {
                val access = backend.checkState(app, mayAsk)
                if (access != BydAdbAccess.State.READY) {
                    VehicleProbeAttempt(BydVehicleProbeOutcome(access))
                } else {
                    runOnUiThread {
                        if (generation == vehicleProbeGeneration && !isFinishing && !isDestroyed) {
                            vehicleProbeAuthorizationInProgress = false
                            vehicleProbeInProgress = true
                            render()
                        }
                    }
                    var candidate = backend.probe(app, persist = false)
                    if (candidate.access == BydAdbAccess.State.NOT_APPROVED) {
                        // adbd confirms "Always allow" before it saves the key, so this new connection can be early.
                        Log.i(BYD_VEHICLE_TAG, "probe connection not approved yet; retrying once")
                        Thread.sleep(ADB_KEY_SAVE_WAIT_MILLIS)
                        candidate = backend.probe(app, persist = false)
                    }
                    val candidateCapabilities = candidate.capabilities
                    when {
                        candidate.access == BydAdbAccess.State.NOT_APPROVED -> VehicleProbeAttempt(
                            outcome = candidate,
                            allowedOnlyOnce = true,
                        )
                        candidateCapabilities == null -> VehicleProbeAttempt(candidate)
                        else -> {
                            // Invalidation must guard persistence/publication, not only the UI callback.
                            val replacement = synchronized(vehicleOperationLock) {
                                if (generation != vehicleProbeGeneration ||
                                    BydOutputSettings.legacyVehicleProbe(app) != expectedLegacyMode) null
                                else BydVehicleFieldStore.replaceAutomatically(
                                    app,
                                    expectedSnapshot,
                                    candidateCapabilities,
                                )
                            } ?: return@runCatching VehicleProbeAttempt(
                                outcome = BydVehicleProbeOutcome(candidate.access),
                                snapshotChanged = true,
                            )
                            when {
                                replacement.saved -> VehicleProbeAttempt(candidate)
                                replacement.snapshotChanged -> VehicleProbeAttempt(
                                    outcome = candidate,
                                    snapshotChanged = true,
                                )
                                else -> VehicleProbeAttempt(
                                    outcome = BydVehicleProbeOutcome(candidate.access),
                                    heldCandidate = candidateCapabilities,
                                    lostFields = replacement.lostFields,
                                )
                            }
                        }
                    }
                }
            }.getOrElse { error ->
                VehicleProbeAttempt(
                    BydVehicleProbeOutcome(
                        BydAdbAccess.State.READY,
                        error = error.message ?: error.javaClass.simpleName,
                    ),
                )
            }
            runOnUiThread {
                val current = generation == vehicleProbeGeneration
                if (current) {
                    vehicleProbeAuthorizationInProgress = false
                    vehicleProbeInProgress = false
                }
                if (!current || isFinishing || isDestroyed) return@runOnUiThread
                pendingVehicleReplacement = attempt.heldCandidate
                pendingVehicleReplacementExpected = expectedSnapshot
                pendingVehicleLostFields = attempt.lostFields
                vehicleProbeOutcome = when {
                    attempt.allowedOnlyOnce -> attempt.outcome.copy(
                        error = getString(R.string.vehicle_probe_allowed_once),
                    )
                    attempt.snapshotChanged -> attempt.outcome.copy(
                        capabilities = null,
                        error = getString(R.string.vehicle_probe_snapshot_changed),
                    )
                    else -> attempt.outcome
                }
                adbAccessState = attempt.outcome.access
                val activatedLegacyMode = activateLegacyModeOnSuccess &&
                    vehicleProbeOutcome?.capabilities != null
                if (activatedLegacyMode) {
                    BydOutputSettings.setLegacyVehicleProbe(this, true)
                }
                if (vehicleProbeOutcome?.capabilities != null) automaticVehicleValidationStarted = true
                Log.i(
                    BYD_VEHICLE_TAG,
                    "user vehicle probe access=${attempt.outcome.access} " +
                        "saved=${vehicleProbeOutcome?.capabilities != null} " +
                        "lost=${attempt.lostFields.joinToString()} " +
                        "error=${vehicleProbeOutcome?.error ?: "none"}",
                )
                render()
                if (activatedLegacyMode && vehicleDataSwitchesOn()) reconnectForVehicleSetting()
                runPendingAutomaticVehicleValidation()
            }
        }
    }

    /**
     * After the first saved probe, validation is automatic and never asks for authorization. ADB
     * transport failure keeps the saved snapshot; only two complete READY-but-unreadable checks
     * trigger one automatic field re-probe.
     */
    private fun validateSavedVehicleConfigurationAutomatically() {
        if (!BydOutputSettings.legacyVehicleProbe(this)) return
        val saved = BydVehicleFieldStore.load(applicationContext) ?: return
        if (adbSwitchChangePending || vehicleAdbWorkInProgress()) {
            automaticVehicleValidationPending = true
            return
        }
        if (automaticVehicleValidationInProgress) {
            // A request during a run, such as a switch just turned on, runs once this one ends.
            automaticVehicleValidationPending = true
            return
        }
        if (automaticVehicleValidationStarted) return
        automaticVehicleValidationStarted = true
        automaticVehicleValidationInProgress = true
        val generation = ++vehicleValidationGeneration
        Log.i(BYD_VEHICLE_TAG, "automatic vehicle validation starting savedFirmware=${saved.firmwareKey}")
        if (page == "settings" && bydVehicleAdvancedExpanded) render()
        val backend = BydVehicleSettingsBackendProvider.current
        backend.execute("diplay-byd13-auto-validate") {
            val app = applicationContext
            val validation = runCatching {
                var status = backend.check(app, mayAsk = false)
                var outcome: BydVehicleProbeOutcome? = null
                var heldCandidate: BydVehicleCapabilities? = null
                var lostFields: Set<BydVehicleField> = emptySet()
                var snapshotChanged = false
                var readable = status.state == BydAdbAccess.State.READY && enabledVehicleDataReadable(saved, status)
                if (status.state == BydAdbAccess.State.READY && !enabledVehicleDataReadable(saved, status)) {
                    Log.w(BYD_VEHICLE_TAG, "saved vehicle fields unreadable; validating once more")
                    try {
                        Thread.sleep(VEHICLE_VALIDATION_RETRY_MILLIS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    // A cancelled validation reads nothing more alongside the operation that replaced it.
                    if (generation != vehicleValidationGeneration) {
                        return@runCatching VehicleValidationAttempt(
                            status = status,
                            snapshotChanged = true,
                        )
                    }
                    status = backend.check(app, mayAsk = false)
                    readable = status.state == BydAdbAccess.State.READY && enabledVehicleDataReadable(saved, status)
                    if (status.state == BydAdbAccess.State.READY && !readable) {
                        if (generation != vehicleValidationGeneration) {
                            return@runCatching VehicleValidationAttempt(
                                status = status,
                                snapshotChanged = true,
                            )
                        }
                        Log.w(BYD_VEHICLE_TAG, "saved vehicle fields still unreadable; automatic re-probe starting")
                        val candidate = backend.probe(app, persist = false)
                        if (generation != vehicleValidationGeneration) {
                            return@runCatching VehicleValidationAttempt(
                                status = status,
                                snapshotChanged = true,
                            )
                        }
                        outcome = candidate
                        candidate.capabilities?.let { next ->
                            val replacement = synchronized(vehicleOperationLock) {
                                if (generation != vehicleValidationGeneration) null
                                else BydVehicleFieldStore.replaceAutomatically(app, saved, next)
                            } ?: return@runCatching VehicleValidationAttempt(
                                status = status,
                                snapshotChanged = true,
                            )
                            when {
                                replacement.saved -> Unit
                                replacement.snapshotChanged -> {
                                    snapshotChanged = true
                                    outcome = null
                                }
                                else -> {
                                    heldCandidate = next
                                    lostFields = replacement.lostFields
                                    outcome = BydVehicleProbeOutcome(candidate.access)
                                }
                            }
                        }
                    }
                }
                VehicleValidationAttempt(
                    status = status,
                    outcome = outcome,
                    heldCandidate = heldCandidate,
                    lostFields = lostFields,
                    snapshotChanged = snapshotChanged,
                    savedFieldsReadable = readable,
                )
            }
            runOnUiThread {
                val current = generation == vehicleValidationGeneration
                if (current) automaticVehicleValidationInProgress = false
                if (!current || isFinishing || isDestroyed) return@runOnUiThread
                adbCheckFailed = validation.isFailure
                validation.exceptionOrNull()?.let { Log.w(BYD_VEHICLE_TAG, "automatic vehicle validation failed", it) }
                validation.getOrNull()?.let { result ->
                    adbAccessState = result.outcome?.access ?: result.status.state
                    when {
                        result.snapshotChanged -> Unit
                        result.savedFieldsReadable && result.outcome == null -> {
                            // An open offer to replace stays: this check may not have read its lost fields.
                            vehicleProbeOutcome = null
                        }
                        result.lostFields.isNotEmpty() -> {
                            vehicleProbeOutcome = result.outcome
                            pendingVehicleReplacement = result.heldCandidate
                            pendingVehicleReplacementExpected = saved
                            pendingVehicleLostFields = result.lostFields
                        }
                        result.outcome != null -> {
                            vehicleProbeOutcome = result.outcome
                            pendingVehicleReplacement = null
                            pendingVehicleLostFields = emptySet()
                        }
                    }
                    Log.i(
                        BYD_VEHICLE_TAG,
                        "automatic vehicle validation access=${adbAccessState} " +
                            "reprobed=${result.outcome != null} " +
                            "saved=${result.outcome?.capabilities != null && result.lostFields.isEmpty()} " +
                            "lost=${result.lostFields.joinToString()} " +
                            "snapshotChanged=${result.snapshotChanged} " +
                            "error=${result.outcome?.error ?: "none"}",
                    )
                }
                if (page == "settings" && bydVehicleAdvancedExpanded) {
                    render()
                }
                runPendingAutomaticVehicleValidation()
            }
        }
    }

    private fun scheduleAutomaticVehicleValidation() {
        if (!BydOutputSettings.legacyVehicleProbe(this) || AirPlayPersistence.isPhoneBrowserMode(this)) {
            automaticVehicleValidationPending = false
            handler.removeCallbacks(automaticVehicleValidation)
            return
        }
        automaticVehicleValidationStarted = false
        automaticVehicleValidationPending = true
        handler.removeCallbacks(automaticVehicleValidation)
        handler.post(automaticVehicleValidation)
    }

    private fun cancelAutomaticVehicleValidationForUserOperation(
        resumeAfter: Boolean,
    ): BydVehicleCapabilities? = synchronized(vehicleOperationLock) {
        handler.removeCallbacks(automaticVehicleValidation)
        automaticVehicleValidationPending = resumeAfter
        if (resumeAfter) automaticVehicleValidationStarted = false
        vehicleValidationGeneration++
        automaticVehicleValidationInProgress = false
        BydVehicleFieldStore.load(applicationContext)
    }

    private fun runPendingAutomaticVehicleValidation() {
        if (!automaticVehicleValidationPending || adbSwitchChangePending ||
            vehicleAdbWorkInProgress() || automaticVehicleValidationInProgress) return
        handler.removeCallbacks(automaticVehicleValidation)
        handler.post(automaticVehicleValidation)
    }

    /** Whether [status] has every reading an enabled switch needs; null [capabilities] is default mode. */
    private fun enabledVehicleDataReadable(
        capabilities: BydVehicleCapabilities?,
        status: BydAdbAccess.Status,
    ): Boolean {
        if (BydOutputSettings.batteryToIphone(this) && capabilities?.batterySupported != false &&
            (status.batteryPercent == null || status.rangeKm == null)) return false
        if (BydOutputSettings.wheelSpeedToIphone(this) && capabilities?.motionSupported != false &&
            (status.speedKmh == null || status.gear == null)) return false
        if (BydOutputSettings.videoWhileParked(this) && capabilities?.gearSupported != false && status.gear == null) return false
        return true
    }

    private fun adbLinkStatusText(state: BydAdbAccess.State): String = when (state) {
        BydAdbAccess.State.READY -> getString(R.string.adb_access_ready)
        BydAdbAccess.State.NOT_APPROVED -> getString(R.string.adb_enabled_not_approved)
        BydAdbAccess.State.ADB_OFF -> getString(R.string.adb_off)
        BydAdbAccess.State.PAIRING_ONLY -> getString(R.string.adb_pairing_only)
    }

    private fun gearLetter(value: Int): String = when (value) {
        1 -> "P"
        2 -> "R"
        3 -> "N"
        else -> "D"
    }

    private fun reconnectForVehicleSetting() {
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun vehicleDataSwitchesOn() = BydOutputSettings.batteryToIphone(this) ||
        BydOutputSettings.wheelSpeedToIphone(this) || BydOutputSettings.videoWhileParked(this)

    private fun hasPreciseLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // The cluster screen is described at connection time, so a running session reconnects over
    // its current link. The position choices need no call: getString(R.string.apply_and_reconnect) already does it.
    private fun clusterSafeAreaControls(card: LinearLayout) {
        val rect = AirPlayPersistence.loadClusterSafeAreaRect(this)
            ?: DiLink4ClusterDisplay.defaultSafeAreaRect(
                markerXPercent = AirPlayPersistence.loadClusterMarkerXPercent(this),
                markerYPercent = AirPlayPersistence.loadClusterMarkerYPercent(this))
        card.addView(label(getString(R.string.safe_area_mapping_summary,
            rect.width, rect.height, rect.left, rect.top, 1920, 720), 14, MUTED))
        card.addView(actionButton(getString(R.string.cluster_safe_area_edit), false) {
            openClusterSafeAreaEditor()
        }, matchButton(10, 56))
        card.addView(button(getString(R.string.cluster_safe_area_reset), false) {
            AirPlayPersistence.clearClusterSafeAreaRect(this)
            render()
            markReconnectNeeded()
        }, matchButton(10, 56))
        card.addView(label(getString(R.string.cluster_safe_area_hint), 14, MUTED))
    }

    private fun openClusterSafeAreaEditor() {
        clusterSafeAreaDialog?.dismiss()
        val previewOwner = Any()
        val initial = AirPlayPersistence.loadClusterSafeAreaRect(this)
            ?: DiLink4ClusterDisplay.defaultSafeAreaRect(
                markerXPercent = AirPlayPersistence.loadClusterMarkerXPercent(this),
                markerYPercent = AirPlayPersistence.loadClusterMarkerYPercent(this))
        val editor = SafeAreaEditorView(this).apply {
            setBackgroundColor(SURFACE)
            setRect(initial, 1920, 720)
        }
        // A standalone dialog gives the weighted preview an exact available height.
        // AlertDialog's wrap-content custom panel can collapse it to zero.
        val dialog = appDialog().apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val panel = column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(SURFACE)
        }
        panel.addView(label(getString(R.string.cluster_safe_area_edit), 18, TEXT, true))
        panel.addView(label(getString(R.string.cluster_safe_area_live_hint), 14, MUTED))
        panel.addView(ClusterSafeAreaPreviewFrame(this, editor), LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = row()
        actions.addView(button(getString(R.string.cancel), false) { dialog.dismiss() },
            LinearLayout.LayoutParams(0, dp(56), 1f))
        actions.addView(button(getString(if (CarPlayBackgroundSession.hasSession())
            R.string.apply_and_reconnect else R.string.save), true) {
            editor.currentRectForSource()?.let { AirPlayPersistence.saveClusterSafeAreaRect(this, it) }
            dialog.dismiss()
            render()
            reconnectIfRunning()
        }, LinearLayout.LayoutParams(0, dp(56), 1f))
        panel.addView(actions)
        dialog.setContentView(panel, ViewGroup.LayoutParams(-1, -1))
        editor.onRectChanged = { ClusterActivityOutput.updateSafeAreaPreview(previewOwner, it) }
        clusterSafeAreaDialog = dialog
        dialog.setOnDismissListener {
            editor.onRectChanged = null
            ClusterActivityOutput.endSafeAreaPreview(previewOwner)
            if (clusterSafeAreaDialog === dialog) clusterSafeAreaDialog = null
        }
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(),
            (resources.displayMetrics.heightPixels * 0.85f).toInt())
        ClusterActivityOutput.beginSafeAreaPreview(previewOwner, initial, this)
    }

    private fun reconnectIfRunning() {
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    // Saved without dropping CarPlay; the reconnect bar lets the driver choose when.
    private fun markReconnectNeeded() {
        if (AirPlayPersistence.isPhoneBrowserMode(this)) {
            BrowserSettingsChanges.apply(this)
            return
        }
        CarPlayBackgroundSession.snapshot()?.controller?.let(PendingReconnect::mark)
        refreshReconnectBar()
    }

    private fun refreshReconnectBar() {
        reconnectBar?.visibility =
            if (PendingReconnect.isPending(CarPlayBackgroundSession.snapshot()?.controller)) View.VISIBLE else View.GONE
    }

    private fun reconnectBar(): View = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(RAIL_SELECTED, RAIL_SELECTED_BORDER)
        setPadding(dp(20), dp(10), dp(12), dp(10))
        addView(label(getString(R.string.settings_reconnect_pending), 16, TEXT), LinearLayout.LayoutParams(0, -2, 1f))
        addView(button(getString(R.string.settings_reconnect_now), true) {
            // No clear(): if connect() stops early (hotspot off, a permission prompt), the change is still pending.
            reconnectIfRunning()
        }, LinearLayout.LayoutParams(-2, dp(52)).apply { marginStart = dp(12) })
        reconnectBar = this
        refreshReconnectBar()
    }

    private fun onLocationReportingChanged(enabled: Boolean) {
        if (enabled && !hasPreciseLocation()) {
            // Keep the switch off until precise location is actually granted.
            render()
            locationPermission.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ))
            return
        }
        applyLocationReporting(enabled)
    }

    private fun applyLocationReporting(enabled: Boolean) {
        if (AirPlayPersistence.loadLocationReportingEnabled(this) == enabled) return
        AirPlayPersistence.saveLocationReportingEnabled(this, enabled)
        render()
        // Location support is advertised during iAP2 identification, so both enabling and
        // disabling it require a new session. The host also refreshes its location service type.
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
        else toast(getString(R.string.saved_for_your_next_connection))
    }

    private fun applyWirelessLink(mode: WirelessHotspotMode) {
        startupHotspotCancelled = true
        AirPlayPersistence.saveWirelessHotspotMode(this, mode)
        render()
        toast(getString(R.string.saved_for_your_next_connection))
    }

    private fun textInput(title: String, current: String, secret: Boolean, save: (String) -> Unit) {
        val input = EditText(appDialogContext()).apply {
            setText(current)
            setSingleLine()
            inputType = if (secret) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT
            }
        }
        appDialogBuilder().setTitle(title).setView(input)
            .setPositiveButton(getString(R.string.save)) { _, _ -> save(input.text.toString().let { if (secret) it else it.trim() }) }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun resolutionSettingControl(
        parent: LinearLayout,
        titleId: Int,
        hintId: Int,
        range: IntRange,
        default: Int,
        summaryId: Int,
        load: () -> Int,
        reconnects: Boolean = false,
        save: (Int) -> Unit,
    ) {
        val title = getString(titleId)
        fun summary() = getString(R.string.contrib_audio_home_choice_summary, title, getString(summaryId, load()))
        val control = button(summary(), false) {}
        control.setOnClickListener {
            val fields = column().apply { setPadding(dp(24), dp(8), dp(24), dp(8)) }
            val input = EditText(appDialogContext()).apply {
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(load().toString())
            }
            fields.addView(input)
            fields.addView(label(getString(hintId), 14, MUTED))
            val dialog = appDialogBuilder().setTitle(title).setView(fields)
                .setPositiveButton(getString(if (reconnects && CarPlayBackgroundSession.hasSession()) R.string.apply_and_reconnect else R.string.save), null)
                .setNegativeButton(getString(R.string.cancel), null)
                .setNeutralButton(getString(R.string.resolution_reset_defaults), null).create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val value = input.text.toString().trim().toIntOrNull()
                    if (value == null || value !in range) {
                        input.error = getString(R.string.resolution_number_error, range.first, range.last)
                    } else {
                        val changed = value != load()
                        save(value)
                        control.text = summary()
                        dialog.dismiss()
                        if (changed && reconnects && CarPlayBackgroundSession.hasSession()) {
                            connect(AirPlayPersistence.loadWirelessEnabled(this))
                        }
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    input.setText(default.toString())
                    input.error = null
                }
            }
            showResolutionSettingsDialog(dialog, fields)
        }
        parent.addView(control, matchButton(0, 60))
        parent.addView(space(12))
    }

    private fun showResolutionSettingsDialog(dialog: AlertDialog, fields: LinearLayout) {
        dialog.show()
        // AlertDialog replaces the custom view's parameters with MATCH_PARENT. Keep numeric
        // content at its natural height, including on vendor dialog layouts with weighted panels.
        fields.layoutParams = fields.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        val decor = dialog.window?.decorView ?: return
        var panel = fields.parent as? ViewGroup
        while (panel != null && panel !== decor) {
            val params = panel.layoutParams
            if (params is LinearLayout.LayoutParams && params.weight > 0f) {
                panel.layoutParams = params.apply {
                    weight = 0f
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                break
            }
            panel = panel.parent as? ViewGroup
        }
        dialog.window?.let { window ->
            window.setLayout(window.attributes.width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // Run another traversal after the platform has finished its initial button measurement.
        decor.post { if (dialog.isShowing) decor.requestLayout() }
    }

    private fun nightDelaySettingControl(
        parent: LinearLayout,
        titleId: Int,
        hintId: Int,
        range: IntRange,
        default: Int,
        summaryId: Int,
        load: () -> Int,
        reconnects: Boolean = false,
        save: (Int) -> Unit,
    ) {
        val title = getString(titleId)
        fun summary() = getString(R.string.contrib_audio_home_choice_summary, title, getString(summaryId, load()))
        val control = button(summary(), false) {}
        control.setOnClickListener {
            val fields = column().apply { setPadding(dp(24), dp(8), dp(24), dp(8)) }
            val input = EditText(appDialogContext()).apply {
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(load().toString())
            }
            fields.addView(input)
            fields.addView(label(getString(hintId), 14, MUTED))
            val dialog = appDialogBuilder().setTitle(title).setView(fields)
                .setPositiveButton(getString(if (reconnects && CarPlayBackgroundSession.hasSession()) R.string.apply_and_reconnect else R.string.save), null)
                .setNegativeButton(getString(R.string.cancel), null)
                .setNeutralButton(getString(R.string.ambient_light_reset_defaults), null).create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val value = input.text.toString().trim().toIntOrNull()
                    if (value == null || value !in range) {
                        input.error = getString(R.string.custom_number_error, range.first, range.last)
                    } else {
                        val changed = value != load()
                        save(value)
                        control.text = summary()
                        dialog.dismiss()
                        if (changed && reconnects && CarPlayBackgroundSession.hasSession()) {
                            connect(AirPlayPersistence.loadWirelessEnabled(this))
                        }
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    input.setText(default.toString())
                    input.error = null
                }
            }
            showNightModeSettingsDialog(dialog, fields)
        }
        parent.addView(control, matchButton(0, 60))
        parent.addView(space(12))
    }

    private fun ambientLightThresholdControl(parent: LinearLayout) {
        val title = getString(R.string.ambient_light_threshold_title)
        fun summary(): String = getString(
            R.string.contrib_audio_home_choice_summary,
            title,
            getString(R.string.ambient_light_threshold_summary, AirPlayPersistence.loadAmbientLightThreshold(this).lux),
        )

        val control = button(summary(), false) {}
        control.setOnClickListener {
            val fields = column().apply { setPadding(dp(24), dp(8), dp(24), dp(8)) }
            val input = EditText(appDialogContext()).apply {
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(AirPlayPersistence.loadAmbientLightThreshold(this@DiPlayActivity).lux.toString())
            }
            fields.addView(input)
            fields.addView(label(getString(R.string.ambient_light_threshold_hint), 14, MUTED))
            val dialog = appDialogBuilder()
                .setTitle(title)
                .setView(fields)
                .setPositiveButton(getString(R.string.save), null)
                .setNegativeButton(getString(R.string.cancel), null)
                .setNeutralButton(getString(R.string.ambient_light_reset_defaults), null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener saveThreshold@{
                    val lux = input.text.toString().trim().toIntOrNull()
                    if (lux == null || !AmbientLightThreshold.isValid(lux)) {
                        input.error = getString(R.string.ambient_light_threshold_error)
                        return@saveThreshold
                    }
                    AirPlayPersistence.saveAmbientLightThreshold(this, AmbientLightThreshold(lux))
                    control.text = summary()
                    dialog.dismiss()
                }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    input.setText(AmbientLightThreshold.DEFAULT_LUX.toString())
                    input.error = null
                }
            }
            showNightModeSettingsDialog(dialog, fields)
        }
        parent.addView(control, matchButton(0, 60))
        parent.addView(space(12))
    }

    private fun showNightModeSettingsDialog(dialog: AlertDialog, fields: LinearLayout) {
        dialog.show()
        // AlertDialog replaces the custom view's parameters with MATCH_PARENT. Keep numeric
        // content at its natural height, including on vendor dialog layouts with weighted panels.
        fields.layoutParams = fields.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        val decor = dialog.window?.decorView ?: return
        var panel = fields.parent as? ViewGroup
        while (panel != null && panel !== decor) {
            val params = panel.layoutParams
            if (params is LinearLayout.LayoutParams && params.weight > 0f) {
                panel.layoutParams = params.apply {
                    weight = 0f
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                break
            }
            panel = panel.parent as? ViewGroup
        }
        dialog.window?.let { window ->
            window.setLayout(window.attributes.width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // Run another traversal after the platform has finished its initial button measurement.
        decor.post { if (dialog.isShowing) decor.requestLayout() }
    }

    /** Where CarPlay puts its dock; between the two fixed edges it moves at once, otherwise on reconnect. */
    private fun carPlayDockControl(card: LinearLayout) {
        val docks = CarPlayDock.entries
        choice(card, getString(R.string.carplay_dock), listOf(
            getString(R.string.carplay_dock_automatic),
            getString(R.string.carplay_dock_driver_side),
            getString(R.string.carplay_dock_bottom),
        ), docks.indexOf(CarPlayDock.load(this)), reconnects = false) {
            val from = CarPlayDock.load(this)
            val to = docks[it]
            CarPlayDock.save(this, to)
            val session = CarPlayBackgroundSession.snapshot()
            val areas = session?.display?.viewAreas
            val target = to.edge?.let { areas?.withDock(it) }
            if (CarPlayDock.movesLive(from, to) && areas != null && target != null) {
                if (session.controller.showViewArea(target)) areas.use(target)
            } else {
                markReconnectNeeded()
            }
        }
        card.addView(label(getString(R.string.carplay_dock_hint), 14, MUTED).apply { setPadding(0, 0, 0, dp(18)) })
    }

    private fun carButtonControls(parent: LinearLayout) {
        val custom = AirPlayPersistence.loadCustomAirPlayIconFile(this)?.let { BitmapFactory.decodeFile(it.absolutePath) }
        // Phone + browser mode uses the neutral car icon and label from CarButtonDefaults.
        val phoneBrowser = AirPlayPersistence.isPhoneBrowserMode(this)
        val phoneIcon = if (phoneBrowser && custom == null) CarButtonDefaults.phoneBrowserIcon(this) else null
        val preview = row().apply { gravity = Gravity.CENTER_VERTICAL }
        preview.addView(ImageView(this).apply {
            setImageBitmap(custom ?: phoneIcon ?: BitmapFactory.decodeResource(resources, R.raw.ic_car_home))
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(SURFACE, BORDER)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(72), dp(72)).apply { marginEnd = dp(16) })
        val text = column()
        text.addView(label(getString(R.string.car_button_icon), 18, TEXT, true))
        text.addView(label(getString(if (custom != null) R.string.car_button_icon_custom else R.string.default_icon), 14, MUTED).apply { setPadding(0, dp(6), 0, 0) })
        preview.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(preview)
        parent.addView(button(getString(R.string.choose_image), false) {
            launchCarButtonImagePicker(
                openDocument = { iconDocumentPicker.launch(arrayOf("image/*")) },
                getContent = { iconPicker.launch("image/*") },
                documentPickerIsSystem = documentPickerIsSystem(),
            ).onFailure { toast(getString(R.string.this_head_unit_has_no_image_picker)) }
        }, matchButton(16, 60))
        if (custom != null) parent.addView(button(getString(R.string.default_icon), false) {
            AirPlayPersistence.clearCustomAirPlayIcon(this)
            refreshCarButton()
            carButtonSaved()
        }, matchButton(10, 60))
        val name = CarButtonDefaults.label(AirPlayPersistence.loadOemLabel(this), phoneBrowser)
        parent.addView(button("${getString(R.string.car_button_name)} · $name", false) {
            textInput(getString(R.string.car_button_name), name, secret = false) {
                AirPlayPersistence.saveOemLabel(this, it)
                refreshCarButton()
                carButtonSaved()
            }
        }, matchButton(10, 60))
        parent.addView(label(getString(R.string.car_button_description), 14, MUTED).apply { setPadding(0, dp(12), 0, 0) })
    }

    private fun carButtonSaved() {
        markReconnectNeeded()
        if (CarPlayBackgroundSession.hasSession()) toast(getString(R.string.car_button_saved_next_connection))
    }

    // Rebuilds only this card: render() would scroll the page back to the top.
    private fun refreshCarButton() {
        val card = carButtonCard ?: return
        card.removeViews(1, card.childCount - 1)
        carButtonControls(card)
        normalizeSpacing(card)
    }

    private fun carPlaySizeControl(parent: LinearLayout) {
        val sizes = com.shilapi.xcertplay.airplay.CarPlaySize.entries
        val current = com.shilapi.xcertplay.airplay.CarPlaySize.fromWidthMillimeters(AirPlayPersistence.loadWidthPhysicalMm(this))
        choice(parent, getString(R.string.carplay_size), sizes.map { it.localizedLabel(this) }, sizes.indexOf(current)) {
            AirPlayPersistence.saveWidthPhysicalMm(this, sizes[it].widthMillimeters)
        }
        parent.addView(label(getString(R.string.changes_the_size_of_carplay_icons_and_text_applying_a_size), 14, MUTED).apply {
            setPadding(0, 0, 0, dp(18))
        })
    }

    private fun scheduleTimeControl(parent: LinearLayout, start: Boolean) {
        val title = getString(if (start) R.string.carplay_night_start else R.string.carplay_night_end)
        fun labelFor(minute: Int) = "$title · ${String.format(Locale.getDefault(), "%02d:%02d", minute / 60, minute % 60)}"
        val initial = AirPlayPersistence.loadCarPlayNightSchedule(this)
        val control = button(labelFor(if (start) initial.startMinute else initial.endMinute), false) {}
        control.setOnClickListener {
            val current = AirPlayPersistence.loadCarPlayNightSchedule(this)
            val selected = if (start) current.startMinute else current.endMinute
            TimePickerDialog(this, appDialogTheme(), { _, hour, minute ->
                val updatedMinute = hour * 60 + minute
                val other = if (start) current.endMinute else current.startMinute
                if (updatedMinute == other) {
                    toast(getString(R.string.carplay_night_schedule_same_time))
                } else {
                    val updated = if (start) current.copy(startMinute = updatedMinute)
                        else current.copy(endMinute = updatedMinute)
                    AirPlayPersistence.saveCarPlayNightSchedule(this, updated)
                    control.text = labelFor(updatedMinute)
                    handler.post(::checkForAppearanceChange)
                }
            }, selected / 60, selected % 60, true).show()
        }
        parent.addView(control, matchButton(0, 60))
        parent.addView(space(12))
    }

    private fun connect(wireless: Boolean) {
        startupHotspotCancelled = true
        if (wireless && pendingCarHotspotSetup) { toast(getString(R.string.save_your_hotspot_details_in_connection_setup_first)); page = "connection"; render(); return }
        if (setupError != null) { toast(setupError!!); return }
        if (wireless && AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            hotspotError(storedSsid(), storedPassword()) != null) {
            pendingCarHotspotSetup = true
            page = "connection"
            render()
            toast(getString(R.string.save_the_name_and_password_from_the_car_s_hotspot_settings))
            return
        }
        if (wireless && carHotspotOff()) { carHotspotOffDialog(); return }
        if (wireless && DiPlayPreferences.phoneAddress(this) == null) {
            pendingWireless = true; choosePhone(); return
        }
        val preferences = getSharedPreferences("diplay", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !preferences.getBoolean("notification_asked", false)) {
            preferences.edit().putBoolean("notification_asked", true).apply()
            notificationTransport = wireless
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val open = {
            AirPlayPersistence.saveWirelessEnabled(this, wireless)
            openProjection()
        }
        if (CarPlayBackgroundSession.hasSession()) CarPlayBackgroundSession.stop { runOnUiThread { open() } }
        else open()
    }
    private fun openProjection() {
        OwnScreenStart.start(this, Intent(this, CarPlayHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }
    private fun choosePhone() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT); return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            // Android here has no Bluetooth for apps at all, so there is no switch to send the driver to.
            pendingWireless = false
            appDialogBuilder().setTitle(getString(R.string.wireless_carplay_2))
                .setMessage(getString(R.string.bluetooth_cannot_open_connections))
                .setPositiveButton(getString(R.string.got_it), null).show(); return
        }
        if (!adapter.isEnabled) {
            // Back from Bluetooth settings and still off: on some head units the switch will not stay on.
            val message = getString(R.string.enable_the_car_s_bluetooth_and_pair_your_iphone_first) +
                if (bluetoothSettingsVisited) "\n\n" + getString(R.string.bluetooth_will_not_stay_on_hint) else ""
            appDialogBuilder().setTitle(getString(R.string.turn_on_bluetooth))
                .setMessage(message)
                .setPositiveButton(getString(R.string.open_bluetooth)) { _, _ ->
                    bluetoothSettingsVisited = true
                    openBluetoothSettings()
                }
                .setNegativeButton(getString(R.string.later), null).show(); return
        }
        val devices = runCatching { adapter.bondedDevices.sortedBy { it.name ?: "" } }.getOrDefault(emptyList())
        if (devices.isEmpty()) {
            appDialogBuilder().setTitle(getString(R.string.pair_your_iphone))
                .setMessage(getString(R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c))
                .setPositiveButton(getString(R.string.open_bluetooth)) { _, _ -> openBluetoothSettings() }
                .setNegativeButton(getString(R.string.got_it), null).show(); return
        }
        appDialogBuilder().setTitle(getString(R.string.choose_your_iphone))
            .setItems(devices.map { device ->
                val name = device.name ?: getString(R.string.paired_device)
                if (devices.count { it.name == device.name } > 1) "$name · ${device.address.takeLast(5)}" else name
            }.toTypedArray()) { _, index ->
                val device = devices[index]
                DiPlayPreferences.savePhone(this, device.address, device.name ?: "iPhone")
                val start = pendingWireless; pendingWireless = false
                render()
                if (start) connect(true)
            }.setNeutralButton(getString(R.string.pair_another)) { _, _ -> openBluetoothSettings() }
            .setNegativeButton(getString(R.string.cancel)) { _, _ -> pendingWireless = false }.show()
    }

    private fun wirelessHelp() {
        appDialogBuilder().setTitle(getString(R.string.wireless_connection_help))
            .setMessage(getString(R.string.pair_your_iphone_with_the_car_s_bluetooth_keep_wi_fi_on_an))
            .setPositiveButton(getString(R.string.got_it), null)
            .setNeutralButton(getString(R.string.reset_carplay_wi_fi)) { _, _ ->
                confirmWirelessReset()
            }.show()
    }

    private fun handleWirelessRecovery() {
        if (page != "wireless-recovery") return
        page = "home"; render()
        confirmWirelessReset()
    }

    private fun confirmWirelessReset() {
        appDialogBuilder().setTitle(getString(R.string.reset_carplay_wi_fi_2))
            .setMessage(getString(R.string.this_ends_the_existing_wi_fi_direct_connection_including_o))
            .setPositiveButton(getString(R.string.reset_and_connect)) { _, _ ->
                CarPlayBackgroundSession.stop { runOnUiThread { resetWirelessGroup() } }
            }.setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun resetWirelessGroup() {
        val manager = getSystemService(android.net.wifi.p2p.WifiP2pManager::class.java)
        if (manager == null) { toast(getString(R.string.this_head_unit_does_not_support_wi_fi_direct)); return }
        val channel = manager.initialize(this, mainLooper, null)
        try {
            manager.requestGroupInfo(channel) { group ->
                if (group == null) { channel.closeCompat(); connect(true); return@requestGroupInfo }
                manager.removeGroup(channel, object : android.net.wifi.p2p.WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        val deadline = android.os.SystemClock.elapsedRealtime() + 4000
                        fun waitUntilRemoved() {
                            manager.requestGroupInfo(channel) { remaining ->
                                when {
                                    remaining == null -> { channel.closeCompat(); if (!isFinishing && !isDestroyed) connect(true) }
                                    android.os.SystemClock.elapsedRealtime() >= deadline -> {
                                        channel.closeCompat(); toast(getString(R.string.wi_fi_direct_is_still_busy_close_the_other_projection_app))
                                    }
                                    else -> handler.postDelayed({ waitUntilRemoved() }, 200)
                                }
                            }
                        }
                        waitUntilRemoved()
                    }
                    override fun onFailure(reason: Int) { channel.closeCompat(); toast(getString(R.string.could_not_reset_wi_fi_direct_close_the_other_projection_ap)) }
                })
            }
        } catch (_: SecurityException) {
            channel.closeCompat(); permissionHelp(getString(R.string.wireless_permissions), getString(R.string.allow_nearby_devices_and_on_older_android_versions_locatio))
        }
    }

    private fun refreshStatus() {
        val running = CarPlayBackgroundSession.hasSession()
        // A USB session shares this card's status and Disconnect, but not its wireless title or Wi-Fi hint (#742).
        val wired = HomeCardTransport.wired(running, AirPlayPersistence.loadWirelessEnabled(this))
        homeCardTitle?.text = getString(if (wired) R.string.home_usb_carplay else R.string.wireless_carplay)
        homeConnectionHint?.visibility = if (wired) View.GONE else View.VISIBLE
        status?.text = when {
            setupError != null -> getString(R.string.setup_needs_attention)
            CarPlayBackgroundSession.active -> getString(R.string.carplay_connected)
            running -> getString(R.string.connecting_to_your_iphone)
            DiPlayPreferences.phoneAddress(this) != null -> "${getString(R.string.status_ready_for_prefix)}${DiPlayPreferences.phoneName(this)}"
            else -> getString(R.string.ready_when_you_are)
        }
        if (lastRunning != running) {
            connectButton?.text = if (running) getString(R.string.open_carplay) else getString(R.string.connect_phone)
            disconnectButton?.visibility = if (running) View.VISIBLE else View.GONE
            disconnectButton?.isEnabled = true
            lastRunning = running
        }
        connectButton?.isEnabled = setupError == null
        refreshReconnectBar()
        refreshReadiness()
    }
    private fun authorizeClusterRouting() {
        val app = applicationContext
        Thread({
            val result = runCatching {
                com.shilapi.xcertplay.adb.LocalAdb(com.shilapi.xcertplay.adb.AdbKeys.load(app)).use {
                    it.connect(mayAsk = true)
                }
            }.getOrNull()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    toast(if (result == com.shilapi.xcertplay.adb.LocalAdb.Access.READY)
                        getString(R.string.adb_access_ready) else getString(R.string.adb_not_approved))
                    if (result == com.shilapi.xcertplay.adb.LocalAdb.Access.READY) ClusterActivityOutput.retry()
                }
            }
        }, "adb-cluster-authorize").start()
    }

    private fun showLogDialog() {
        val progress = logDialog ?: DiagnosticLogDialog(this,
            changed = { browserAdvancedPage?.refresh() }).also { logDialog = it }
        progress.show()
    }

    private fun reportFileName(debug: Boolean) = "TiPlay-${SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())}.${if (debug) "zip" else "txt"}"

    private fun saveReportToDownloads() {
        if (exportInProgress) return
        if (DiagnosticExportStore.needsStoragePermission(this)) {
            runCatching { reportStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
                .onFailure { exportDiagnostics() }
        } else exportDiagnostics()
    }

    private fun chooseReportDestination() {
        // Some head units omit or disable DocumentsUI. Launch itself can throw, before
        // the result callback and the background writer's exception handler ever run.
        if (exportInProgress) return
        val debug = DiagnosticLogPolicy.level == DiagnosticLogLevel.DEBUG
        runCatching { (if (debug) exportArchive else export).launch(reportFileName(debug)) }
            .onFailure { exportDiagnostics(debug = debug) }
    }

    private fun exportDiagnostics(uri: Uri? = null, debug: Boolean = DiagnosticLogPolicy.level == DiagnosticLogLevel.DEBUG) {
        if (exportInProgress) return
        exportInProgress = true
        exportButton?.apply {
            isEnabled = false
            text = getString(R.string.saving_report)
            if (AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) typeface = Button(this@DiPlayActivity).typeface
        }
        val appContext = applicationContext
        val fileName = reportFileName(debug)
        Thread({
            val result = runCatching {
                val report = diagnosticReportText(appContext, debug)
                val savedReport = DiagnosticReportContent.prepare(appContext, fileName, report, debug).use { content ->
                    if (uri != null) {
                        DiagnosticExportStore.write(appContext.contentResolver, uri, content)
                        DiagnosticExportStore.SavedReport(uri, mimeType = content.mimeType)
                    } else DiagnosticExportStore.saveWithoutPicker(appContext, content)
                }
                savedReport to report
            }
            runOnUiThread {
                exportInProgress = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                exportButton?.apply { isEnabled = true; text = getString(R.string.save_diagnostic_report) }
                if (AirPlayPersistence.isPhoneBrowserMode(this)) {
                    if (result.isSuccess) {
                        val savedReport = result.getOrThrow().first
                        BrowserDiagnosticResultUi.saved(this, savedReport)
                    } else exportButton?.apply {
                        setText(R.string.settings_report_save_failed)
                        TiPlayNativeUi(this@DiPlayActivity).emphasize(this)
                    }
                    return@runOnUiThread
                }
                if (result.isSuccess) {
                    val (savedReport, report) = result.getOrThrow()
                    appDialogBuilder().setTitle(getString(R.string.diagnostic_report_saved))
                        .setMessage(when {
                            savedReport.savedInApp -> getString(R.string.diagnostic_report_saved_in_app)
                            savedReport.savedPath != null -> getString(R.string.diagnostic_report_saved_to_path, savedReport.savedPath)
                            uri == null -> "Downloads/TiPlay/$fileName"
                            else -> getString(R.string.your_report_was_saved_to_the_selected_location)
                        })
                        .apply {
                            if (savedReport.mimeType != "application/zip") setPositiveButton(getString(R.string.view_diagnostic_report)) { _, _ -> showDiagnosticReport(report) }
                        }
                        .setNegativeButton(getString(R.string.done), null)
                        .setNeutralButton(getString(R.string.share)) { _, _ ->
                            runCatching {
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = savedReport.mimeType; putExtra(Intent.EXTRA_STREAM, savedReport.uri)
                                    clipData = android.content.ClipData.newRawUri(getString(R.string.report_clip_label), savedReport.uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }, getString(R.string.share_diagnostic_report)))
                            }.onFailure { showDiagnosticReport(report) }
                        }.show()
                } else {
                    appDialogBuilder().setTitle(getString(R.string.could_not_save_the_report))
                        .setMessage(getString(R.string.check_that_storage_is_available_or_choose_another_save_loc))
                        .setPositiveButton(getString(R.string.choose_location)) { _, _ -> chooseReportDestination() }
                        .setNegativeButton(getString(R.string.close), null).show()
                }
            }
        }, "diplay-export").start()
    }

    /** The text of a diagnostic report. It reads the session logs, so call it off the main thread. */
    private fun diagnosticReportText(appContext: Context, debug: Boolean = false): String = buildString {
        appendLine("TiPlay ${version()} diagnostic report")
        appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
        appendLine("Connection: ${if (AirPlayPersistence.loadWirelessEnabled(appContext)) "wireless" else "USB"}")
        appendLine("Session: ${if (CarPlayBackgroundSession.active) "active" else if (CarPlayBackgroundSession.hasSession()) "connecting" else "stopped"}")
        appendLine("Saved browser car Bluetooth audio: ${CarBluetoothAudio.load(appContext)}")
        appendLine("--- Previous Java crash ---")
        appendLine(CrashRecord.report(appContext))
        appendLine("--- Recent process exits ---")
        appendLine(ProcessExitDiagnostics.report(appContext))
        appendLine("--- Android and browser events ---")
        appendLine(PhoneBrowserLocks.powerSample(appContext, "export"))
        DiagnosticLogSnapshot.appendTo(this, File(appContext.filesDir, "logs"),
            level = if (debug) DiagnosticLogLevel.DEBUG else DiagnosticLogLevel.STANDARD)
    }

    private fun showDiagnosticReport(report: String) {
        val body = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        body.addView(label(getString(R.string.diagnostic_report_copy_hint), 14, MUTED))
        body.addView(label(report, 13, TEXT).apply {
            if (!AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        })
        appDialogBuilder().setTitle(getString(R.string.view_diagnostic_report))
            .setView(ScrollView(appDialogContext()).apply { addView(body) })
            .setPositiveButton(getString(R.string.close), null).show()
    }
    private fun permissionHelp(title: String, body: String) {
        appDialogBuilder().setTitle(title).setMessage(body).setPositiveButton(getString(R.string.app_settings)) { _, _ ->
            openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }.setNegativeButton(getString(R.string.later), null).show()
    }
    private fun openSystem(intent: Intent) { runCatching { startActivity(intent) }.onFailure { toast(getString(R.string.open_this_setting_from_your_car_s_settings_app)) } }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }

    private fun playTestTone(streamType: Int) {
        toneStop?.let { handler.removeCallbacks(it) }
        toneStop = null
        testToneTrack?.let { runCatching { it.stop(); it.release() } }
        testToneTrack = null
        var candidate: AudioTrack? = null
        val track = try {
            val pcm = assets.open("navigation_test.pcm").use { it.readBytes() }
            AudioTrack(streamType, 44100, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, pcm.size, AudioTrack.MODE_STREAM).also {
                candidate = it
                check(it.state == AudioTrack.STATE_INITIALIZED)
                check(it.write(pcm, 0, pcm.size) == pcm.size)
                it.play()
            }
        } catch (error: Exception) {
            val state = candidate?.state ?: AudioTrack.STATE_UNINITIALIZED
            candidate?.let { runCatching { it.release() } }
            Log.w("DiPlay", "playTestTone streamType=$streamType unavailable", error)
            toast(getString(R.string.audio_stream_unavailable, streamType, state))
            return
        }
        Log.i("DiPlay", "playTestTone streamType=$streamType state=${track.state} playState=${track.playState}")
        testToneTrack = track
        val stop = Runnable {
            track.stop()
            track.release()
            if (testToneTrack === track) testToneTrack = null
            toneStop = null
        }
        toneStop = stop
        handler.postDelayed(stop, 4500)
    }

    private val channelButtons = mutableListOf<Button>()

    private fun paintChannel(index: Int, selected: Boolean) {
        val target = channelButtons.getOrNull(index) ?: return
        target.isSelected = selected
        target.setTextColor(if (selected) ON_ACCENT else TEXT)
        target.background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(RIPPLE),
            buttonShape(if (selected) ACCENT else SURFACE, if (selected) ACCENT else BORDER, target.height),
            null
        )
    }

    private fun channelSelector(): ViewGroup {
        channelButtons.clear()
        val grid = GridLayout(this).apply {
            columnCount = 7
            rowCount = 3
            setPadding(0, dp(8), 0, dp(8))
        }
        for (i in 0..20) {
            val btn = Button(this).apply {
                text = i.toString()
                isAllCaps = false
                textSize = 16f
                minHeight = dp(48)
                stateListAnimator = null
                setOnClickListener {
                    val previous = navigationStreamType
                    navigationStreamType = i
                    if (previous != i) {
                        paintChannel(previous, false)
                        paintChannel(i, true)
                    }
                    playTestTone(i)
                }
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = dp(48)
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            grid.addView(btn, params)
            channelButtons.add(btn)
            paintChannel(i, i == navigationStreamType)
        }
        return grid
    }
    private fun version() = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0-beta.1"
    private fun languageSettings(content: LinearLayout) {
        filteredSection(content, SettingsSection.LANGUAGE,
            getString(R.string.language_section_title), R.drawable.ic_dp_language) { card ->
            card.addView(label(getString(R.string.language_hint), 14, MUTED))
            val current = AppLocale.preference(this)
            val languageButton = button("${getString(R.string.language_app_language)} · ${AppLocale.displayName(this, current)}", false) { }
            languageButton.setOnClickListener { AppLocale.showPicker(this) }
            card.addView(languageButton, matchButton(12, 60))
        }
    }

    private fun section(parent: LinearLayout, title: String, icon: Int? = null, build: (LinearLayout) -> Unit) {
        searchIndexSink?.add(title)
        val card = card()
        val heading = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(16)) }
        if (icon != null && !AirPlayPersistence.isPhoneBrowserMode(this)) heading.addView(ImageView(this).apply {
            setImageResource(icon); imageTintList = ColorStateList.valueOf(ACCENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
        heading.addView(label(title, 22, TEXT, true,
            centreGlyphs = icon != null && usesChineseGlyphAlignment(resources.configuration.locales[0].language, title)),
            LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(heading)
        build(card)
        if (page == "settings") normalizeSpacing(card)
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(SETTINGS_BLOCK_GAP_DP) })
    }
    private fun audioFocusControls(parent: LinearLayout) {
        toggle(parent, getString(R.string.settings_disable_media_key_audio_focus),
            getString(R.string.settings_disable_media_key_audio_focus_description),
            AirPlayPersistence.loadDisableMediaKeyAudioFocus(this)) {
            AirPlayPersistence.saveDisableMediaKeyAudioFocus(this, it)
            markReconnectNeeded()
        }
        val enabled = AirPlayPersistence.loadAudioFocusEnabled(this)
        val dependent = column().apply { visibility = if (enabled) View.VISIBLE else View.GONE }
        toggle(parent, getString(R.string.contrib_audio_home_toggle_audio_focus),
            getString(R.string.contrib_audio_home_toggle_audio_focus_desc), enabled) {
            AirPlayPersistence.saveAudioFocusEnabled(this, it)
            markReconnectNeeded()
            dependent.visibility = if (it) View.VISIBLE else View.GONE
        }
        toggle(dependent, getString(R.string.audio_focus_auto_yield), getString(R.string.audio_focus_auto_yield_desc),
            AirPlayPersistence.loadAudioFocusAutoYield(this)) {
            AirPlayPersistence.saveAudioFocusAutoYield(this, it)
            markReconnectNeeded()
        }
        parent.addView(dependent)
    }


    private fun filteredSection(
        parent: LinearLayout,
        key: SettingsSection,
        title: String,
        icon: Int? = null,
        build: (LinearLayout) -> Unit,
    ) {
        if (!showsSection(key)) return
        section(parent, title, icon, build)
    }

    // The phone + browser run mode also hides the cards for head-unit hardware.
    private fun showsSection(key: SettingsSection): Boolean =
        (!AirPlayPersistence.isPhoneBrowserMode(this) || BrowserSettingsPolicy.shows(key)) && settingsSectionFilter?.contains(key) != false &&
            (key !in SettingsInformationArchitecture.headUnitOnlySections || !AirPlayPersistence.isPhoneBrowserMode(this))

    // Routing changes affect the live cluster surface as soon as the host resumes.
    // Ask before saving them instead of promising to defer only part of the change.
    private fun reconnectingToggle(parent: LinearLayout, title: String, description: String,
        value: Boolean, save: (Boolean) -> Unit) {
        toggle(parent, title, description, value) { selected ->
            if (!CarPlayBackgroundSession.hasSession()) {
                save(selected)
            } else {
                appDialogBuilder().setTitle(title).setMessage(description)
                    .setPositiveButton(R.string.apply_and_reconnect) { _, _ ->
                        save(selected)
                        reconnectIfRunning()
                    }
                    .setNegativeButton(R.string.cancel) { _, _ -> render() }
                    .setOnCancelListener { render() }
                    .show()
            }
        }
    }

    private fun toggle(parent: LinearLayout, title: String, description: String, value: Boolean, enabled: Boolean = true, save: (Boolean) -> Unit): Switch {
        searchIndexSink?.add(title)
        if (AirPlayPersistence.isPhoneBrowserMode(this))
            return BrowserNativeSettingsUi(this).toggle(parent, title, description, value, enabled, save)
        val result = SettingsWidgets.createSwitchRow(
            context = this,
            label = title,
            description = description,
            checked = value,
            theme = SettingsTheme.card(palette),
            contentDescription = title,
            enabled = enabled,
            onChanged = save,
        )
        parent.addView(result.rowView)
        return result.switch
    }
    private fun ambientConfigurationLabel(value: AmbientMusicSettings.Values): String {
        val mode = if (!value.music) getString(R.string.settings_ambient_static) else when (value.colorMode) {
            AmbientColorMode.ENERGY -> getString(R.string.settings_ambient_energy)
            AmbientColorMode.BEAT -> getString(R.string.settings_ambient_beat)
            AmbientColorMode.TEMPO -> getString(R.string.settings_ambient_tempo)
            AmbientColorMode.BASS -> getString(R.string.settings_ambient_bass)
            AmbientColorMode.SMART -> getString(R.string.settings_ambient_smart)
        }
        val speed = when (value.speed) { AmbientColorSpeed.SLOW -> getString(R.string.settings_ambient_slow); AmbientColorSpeed.STANDARD -> getString(R.string.settings_ambient_standard); AmbientColorSpeed.FAST -> getString(R.string.settings_ambient_fast) }
        return getString(R.string.settings_ambient_configuration) + " · " + getString(R.string.settings_ambient_summary, getString(if (value.enabled) R.string.settings_ambient_enabled else R.string.settings_ambient_disabled), mode, speed, value.selectedColors.size, value.brightness)
    }

    private fun ambientModeDescription(mode: AmbientColorMode): String = getString(when (mode) {
        AmbientColorMode.ENERGY -> R.string.settings_ambient_mode_energy_desc
        AmbientColorMode.BEAT -> R.string.settings_ambient_mode_beat_desc
        AmbientColorMode.TEMPO -> R.string.settings_ambient_mode_tempo_desc
        AmbientColorMode.BASS -> R.string.settings_ambient_mode_bass_desc
        AmbientColorMode.SMART -> R.string.settings_ambient_mode_smart_desc
    })

    private fun ambientBrightnessText(level: Int): String =
        if (level <= 0) getString(R.string.settings_ambient_minimum) else getString(R.string.settings_ambient_brightness_value, level)

    private fun showAmbientConfiguration() {
        var draft = AmbientMusicSettings.load(this)
        val body = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        body.addView(label(getString(R.string.settings_ambient_parked_notice), 14, MUTED))
        body.addView(space(12))
        body.addView(label(getString(R.string.settings_ambient_behavior_title), 16, ACCENT, bold = true))
        val behavior = label("", 14, MUTED)
        body.addView(behavior)
        body.addView(space(12))
        lateinit var colorGrid: AmbientSwatchGrid
        lateinit var colorHint: TextView
        lateinit var musicOptions: LinearLayout
        fun refreshAmbient() {
            behavior.text = AmbientBehaviorText.lines(this, draft).joinToString("\n") { "• $it" }
            musicOptions.visibility = if (draft.music) View.VISIBLE else View.GONE
            val album = draft.colorSource == AmbientColorSource.ALBUM
            colorGrid.single = !draft.music
            colorGrid.setInteractive(!album)
            colorHint.text = getString(when {
                album -> R.string.settings_ambient_colors_hint_album
                draft.music -> R.string.settings_ambient_colors_hint_follow
                else -> R.string.settings_ambient_colors_hint_fixed
            })
        }
        toggle(body, getString(R.string.settings_ambient_enable), getString(R.string.settings_ambient_enable_description), draft.enabled) {
            draft = draft.copy(enabled = it)
            refreshAmbient()
        }
        toggle(body, getString(R.string.settings_ambient_music), getString(R.string.settings_ambient_music_description), draft.music) {
            draft = draft.copy(music = it)
            if (!it) {
                // Fixed mode shows a single color, the first of the selection, as the lamps do.
                val only = draft.selectedColors.first()
                draft = draft.copy(selectedColors = listOf(only), color = only)
                colorGrid.setSelection(setOf(only))
            }
            refreshAmbient()
        }
        musicOptions = column()
        val modeNote = label(ambientModeDescription(draft.colorMode), 13, MUTED)
        choice(musicOptions, getString(R.string.settings_ambient_color_mode), listOf(getString(R.string.settings_ambient_energy), getString(R.string.settings_ambient_beat), getString(R.string.settings_ambient_tempo), getString(R.string.settings_ambient_bass), getString(R.string.settings_ambient_smart)), draft.colorMode.ordinal, reconnects = false) {
            draft = draft.copy(colorMode = AmbientColorMode.entries[it])
            modeNote.text = ambientModeDescription(draft.colorMode)
        }
        musicOptions.addView(modeNote)
        musicOptions.addView(space(12))
        choice(musicOptions, getString(R.string.settings_ambient_speed), listOf(getString(R.string.settings_ambient_slow), getString(R.string.settings_ambient_standard), getString(R.string.settings_ambient_fast)), draft.speed.ordinal, reconnects = false) {
            draft = draft.copy(speed = AmbientColorSpeed.entries[it])
        }
        body.addView(musicOptions)
        choice(body, getString(R.string.settings_ambient_idle), listOf(getString(R.string.settings_ambient_idle_steady), getString(R.string.settings_ambient_idle_car), getString(R.string.settings_ambient_idle_off)), draft.idle.ordinal, reconnects = false) {
            draft = draft.copy(idle = AmbientIdleBehavior.entries[it])
            refreshAmbient()
        }
        toggle(body, getString(R.string.settings_ambient_album), getString(R.string.settings_ambient_album_description), draft.colorSource == AmbientColorSource.ALBUM) {
            draft = draft.copy(colorSource = if (it) AmbientColorSource.ALBUM else AmbientColorSource.SELECTED)
            refreshAmbient()
        }
        body.addView(space(12))
        body.addView(label(getString(R.string.settings_ambient_colors_title), 16, ACCENT, bold = true))
        colorHint = label("", 13, MUTED)
        body.addView(colorHint)
        body.addView(space(8))
        colorGrid = AmbientSwatchGrid(
            this, ACCENT,
            initial = if (draft.music) draft.selectedColors.toSet() else setOf(draft.selectedColors.first()),
            single = !draft.music,
            onChanged = { colors ->
                val sorted = colors.sorted()
                draft = draft.copy(selectedColors = sorted, color = sorted.first())
            },
            onLastDeselected = { toast(getString(R.string.settings_ambient_select_one)) },
        )
        body.addView(colorGrid)
        body.addView(space(12))
        body.addView(label(getString(R.string.settings_ambient_brightness), 16, ACCENT, bold = true))
        val brightnessValue = label(ambientBrightnessText(draft.brightness), 14, MUTED)
        body.addView(brightnessValue)
        body.addView(SeekBar(this).apply {
            max = 6
            progress = draft.brightness
            contentDescription = getString(R.string.settings_ambient_brightness)
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            thumbTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, level: Int, fromUser: Boolean) {
                    draft = draft.copy(brightness = level)
                    brightnessValue.text = ambientBrightnessText(level)
                    refreshAmbient()
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }, LinearLayout.LayoutParams(-1, dp(48)))
        body.addView(space(12))
        choice(body, getString(R.string.settings_ambient_area), listOf(getString(R.string.settings_ambient_front), getString(R.string.settings_ambient_rear), getString(R.string.settings_ambient_all)), draft.area - 1, reconnects = false) {
            draft = draft.copy(area = it + 1)
            refreshAmbient()
        }
        refreshAmbient()
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.settings_ambient_configuration))
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(getString(R.string.save), null)
            .setNegativeButton(getString(R.string.cancel), null).create()
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.setOnClickListener {
                val selected = draft.copy(colorCycle = draft.music)
                fun commit() {
                    AmbientMusicSettings.save(this, selected)
                    dialog.dismiss()
                    render()
                }
                if (!selected.enabled) commit()
                else {
                    save.isEnabled = false
                    save.text = getString(R.string.settings_ambient_checking)
                    ambientSupportCheck(applicationContext).whenComplete { supported, _ ->
                        runOnUiThread {
                            if (!dialog.isShowing || isFinishing || isDestroyed) return@runOnUiThread
                            save.isEnabled = true
                            save.text = getString(R.string.save)
                            if (supported == true) commit()
                            else toast(getString(R.string.settings_ambient_unavailable))
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    /** Music buffer for one transport. A change reconnects only a running session of that transport. */
    private fun musicBufferChoice(card: LinearLayout, wireless: Boolean) {
        val buffer = com.shilapi.xcertplay.media.MediaAudioBuffer
        val presets = if (wireless) buffer.wirelessPresets else buffer.wiredPresets
        val labels = presets.map { millis ->
            when (millis) {
                buffer.DEFAULT_MILLIS -> getString(R.string.s_300_ms_default)
                buffer.MOST_STABLE_MILLIS -> getString(R.string.s_1000_ms_most_stable)
                else -> getString(R.string.settings_music_buffer_ms, millis)
            }
        }
        val title = getString(if (wireless) R.string.settings_music_buffer_wireless else R.string.settings_music_buffer_wired)
        val sessionTransport = AirPlayPersistence.loadWirelessEnabled(this) == wireless
        choice(card, title, labels,
            presets.indexOf(AirPlayPersistence.loadMediaBufferMillis(this, wireless)).coerceAtLeast(0),
            reconnects = sessionTransport) {
            AirPlayPersistence.saveMediaBufferMillis(this, wireless, presets[it])
        }
    }

    // [announcesReconnect] labels a choice whose [save] reconnects by itself.
    private fun choice(parent: LinearLayout, title: String, options: List<String>, current: Int, reconnects: Boolean = true,
        announcesReconnect: Boolean = reconnects, enabled: Boolean = true, save: (Int) -> Unit) {
        var selection = current
        val button = button("$title · ${options[selection]}", false) {}.apply { isEnabled = enabled }
        button.setOnClickListener {
            var pendingSelection = selection
            appDialogBuilder().setTitle(title)
                .setSingleChoiceItems(options.toTypedArray(), selection) { _, index -> pendingSelection = index }
                .setPositiveButton(getString(if (announcesReconnect && CarPlayBackgroundSession.hasSession()) R.string.apply_and_reconnect else R.string.save)) { _, _ ->
                    if (pendingSelection != selection) {
                        selection = pendingSelection
                        save(selection)
                        button.text = "$title · ${options[selection]}"
                        if (reconnects && CarPlayBackgroundSession.hasSession()) {
                            connect(AirPlayPersistence.loadWirelessEnabled(this))
                        }
                    }
                }.setNegativeButton(getString(R.string.cancel), null).show()
        }
        parent.addView(button, matchButton(0, 60)); parent.addView(space(12))
    }
    private fun card() = column().apply {
        if (!AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) background = rounded(SURFACE, BORDER)
        if (!AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) setPadding(dp(24), dp(24), dp(24), dp(24))
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2) }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2) }
    private class SettingsSearchEditText(context: android.content.Context) : EditText(context) {
        private val glyphBounds = android.graphics.Rect()
        private var measuredHint: String? = null
        private var measuredHintHeight = -1
        private var measuredHintTextSize = -1f
        private var measuredHintBaseline = 0

        override fun onDraw(canvas: android.graphics.Canvas) {
            val value: CharSequence = if (text.isNullOrEmpty()) hint ?: "" else text
            val drawingBaseline = if (text.isNullOrEmpty() && value.isNotEmpty()) hintBaseline(value) else baseline
            val offset = if (baseline >= 0) {
                val contentCentre = paddingTop + (height - paddingTop - paddingBottom) / 2f
                contentCentre - alignedTextCentreY(this, value, glyphBounds, drawingBaseline)
            } else 0f
            // Text, selection and cursor move together.
            val checkpoint = canvas.save()
            canvas.translate(0f, offset)
            super.onDraw(canvas)
            canvas.restoreToCount(checkpoint)
        }

        /**
         * TextView.baseline describes the editable layout, even while it draws a hint, and a hint in
         * a fallback font can sit differently. Measured once per hint, height and text size rather
         * than on every frame of the blinking cursor.
         */
        private fun hintBaseline(value: CharSequence): Int {
            if (value.toString() != measuredHint || height != measuredHintHeight || paint.textSize != measuredHintTextSize) {
                // The editor scrolls horizontally rather than wrapping: lay the hint out on one line.
                val hintWidth = maxOf(
                    (width - compoundPaddingLeft - compoundPaddingRight).coerceAtLeast(1),
                    kotlin.math.ceil(android.text.Layout.getDesiredWidth(value, paint).toDouble()).toInt(),
                )
                val hintLayout = android.text.StaticLayout.Builder.obtain(value, 0, value.length, paint, hintWidth)
                    .setMaxLines(1).setIncludePad(includeFontPadding).apply {
                        if (Build.VERSION.SDK_INT >= 28) setUseLineSpacingFromFallbacks(isFallbackLineSpacing)
                    }.build()
                measuredHintBaseline = extendedPaddingTop +
                    ((height - extendedPaddingTop - extendedPaddingBottom - hintLayout.height).coerceAtLeast(0) / 2) +
                    hintLayout.getLineBaseline(0)
                measuredHint = value.toString()
                measuredHintHeight = height
                measuredHintTextSize = paint.textSize
            }
            return measuredHintBaseline
        }
    }

    private class HeaderTitleView(context: android.content.Context) : TextView(context) {
        private val glyphBounds = android.graphics.Rect()

        override fun onDraw(canvas: android.graphics.Canvas) {
            val value = text.toString()
            paint.getTextBounds(value, 0, value.length, glyphBounds)
            val checkpoint = canvas.save()
            if (layout?.lineCount == 1 && !glyphBounds.isEmpty && baseline >= 0) {
                val textCentre = alignedTextCentreY(this, value, glyphBounds)
                val contentCentre = paddingTop + (height - paddingTop - paddingBottom) / 2f
                canvas.translate(0f, contentCentre - textCentre)
            }
            super.onDraw(canvas)
            canvas.restoreToCount(checkpoint)
        }
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false, centreGlyphs: Boolean = false): TextView {
        if (AirPlayPersistence.isPhoneBrowserMode(this)) return TiPlayNativeUi(this).label(value, heading = size >= 18)
        return (if (centreGlyphs) HeaderTitleView(this) else TextView(this)).apply {
            text = value; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.create("sans-serif", Typeface.NORMAL)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
    }
    private fun headerIconSize(compact: Boolean) = dp(if (compact) 20 else 24)

    private fun headerButton(title: String, icon: Int, compact: Boolean, click: () -> Unit) = button(title, false, click).apply {
        alignVisibleGlyphs = false
        if (compact) textSize = 16f
        includeFontPadding = false
        setTextColor(TEXT)
        setSingleLine(true)
        gravity = Gravity.CENTER
        val iconSize = headerIconSize(compact)
        val drawable = getDrawable(icon)?.mutate()?.apply {
            setTint(TEXT)
            setBounds(0, 0, iconSize, iconSize)
        }
        setCompoundDrawablesRelative(drawable, null, null, null)
        compoundDrawablePadding = dp(8)
        doOnLayout {
            // Use the same text alignment reference as other buttons in this locale.
            if (baseline >= 0 && text.isNotEmpty()) {
                val glyphCentre = textAlignmentCentreY()
                val drawableCentre = paddingTop + (height - paddingTop - paddingBottom) / 2f
                val offset = (glyphCentre - drawableCentre).roundToInt()
                drawable?.setBounds(0, offset, iconSize, iconSize + offset)
                // Move the aligned icon/text group to the button's visual centre.
                contentOffsetY = drawableCentre - glyphCentre
                invalidate()
            }
        }
    }

    private fun layoutCornerRadius(): Float {
        val compact = isCompactLayout && (page != "settings" || !SettingsLayoutPreferences.isActive(this))
        return dp(if (compact) 44 else 52) * 20f / 56
    }

    private fun buttonShape(color: Int, stroke: Int, heightPx: Int = 0) = rounded(color, stroke).apply {
        cornerRadius = if (heightPx > 0) minOf(dp(24).toFloat(), heightPx * 20f / 56) else layoutCornerRadius()
    }

    private fun buttonFocusRing() = focusRing(
        (layoutCornerRadius() / resources.displayMetrics.density).roundToInt(),
    )

    private fun button(title: String, primary: Boolean, click: () -> Unit) = SettingButton(this, MUTED, ACCENT).apply {
        if (AirPlayPersistence.isPhoneBrowserMode(this@DiPlayActivity)) {
            text = title
            searchIndexSink?.add(title.substringBefore(VALUE_SEPARATOR))
            setOnClickListener { click() }
            return@apply
        }
        isAllCaps = false; textSize = 18f; setTextColor(if (primary) ON_ACCENT else TEXT)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(RIPPLE), buttonShape(if (primary) ACCENT else BUTTON, if (primary) ACCENT else BORDER), null)
        setPadding(dp(16), 0, dp(16), 0); minHeight = dp(56); stateListAnimator = null
        compoundDrawablePadding = dp(12)
        foreground = buttonFocusRing()
        text = title
        searchIndexSink?.add(title.substringBefore(VALUE_SEPARATOR))
        setOnClickListener { click() }
        doOnLayout {
            val shape = buttonShape(if (primary) ACCENT else BUTTON, if (primary) ACCENT else BORDER, height)
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(RIPPLE), shape, null)
            foreground = focusRing((shape.cornerRadius / resources.displayMetrics.density).roundToInt())
        }
    }

    private fun iconButton(icon: Int, description: String, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(ACCENT)
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        stateListAnimator = null
        background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(RIPPLE),
            buttonShape(BUTTON, BORDER),
            null,
        )
        foreground = buttonFocusRing()
        setOnClickListener { click() }
    }

    // For an action whose label happens to contain the separator, such as "Turn on … · ADB".
    private fun actionButton(title: String, primary: Boolean, click: () -> Unit) =
        button(title, primary, click).apply { action = true; text = title }

    /**
     * Text in the "Title · Value" form opens a choice, so it reads as a setting row:
     * start-aligned, muted value, chevron. Any other text stays a centred action button.
     * The plain text is unchanged, so callers and tests keep matching "Title · Value".
     */
    private class SettingButton(
        context: android.content.Context,
        private val muted: Int,
        private val accent: Int,
    ) : Button(context) {
        var action = false
        var contentOffsetY = 0f
        var alignVisibleGlyphs = true
        private val glyphBounds = android.graphics.Rect()

        fun textAlignmentCentreY(): Float {
            return alignedTextCentreY(this, text, glyphBounds)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            var offset = contentOffsetY
            if (alignVisibleGlyphs) {
                offset = 0f
                // Wrapped labels keep Android's multiline layout. Measure single-line labels
                // on every draw so changing a setting value also updates its visual centre.
                if (layout?.lineCount == 1 && baseline >= 0) {
                    val textCentre = textAlignmentCentreY()
                    val contentCentre = paddingTop + (height - paddingTop - paddingBottom) / 2f
                    offset = contentCentre - textCentre
                }
                // The chevron is already centred by TextView; compensate for the text shift.
                compoundDrawablesRelative.filterNotNull().forEach { drawable ->
                    val bounds = drawable.bounds
                    val top = -offset.roundToInt()
                    drawable.setBounds(bounds.left, top, bounds.right, top + bounds.height())
                }
            }
            val checkpoint = canvas.save()
            canvas.translate(0f, offset)
            super.onDraw(canvas)
            canvas.restoreToCount(checkpoint)
        }

        override fun setText(text: CharSequence?, type: BufferType?) {
            if (AirPlayPersistence.isPhoneBrowserMode(context)) {
                super.setText(text?.toString(), type)
                setCompoundDrawablesRelative(null, null, null, null)
                return
            }
            val split = if (action) -1 else text?.indexOf(VALUE_SEPARATOR) ?: -1
            if (text == null || split <= 0) {
                super.setText(text, type)
                gravity = Gravity.CENTER
                setCompoundDrawablesRelative(null, null, null, null)
                return
            }
            val styled = android.text.SpannableString(text).apply {
                setSpan(android.text.style.ForegroundColorSpan(muted), split, text.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            super.setText(styled, BufferType.SPANNABLE)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                context.getDrawable(R.drawable.ic_dp_chevron)?.mutate()?.apply { setTint(accent) }, null)
        }
    }
    // Remote and D-pad users need to see where they are; touch mode never shows it.
    private fun focusRing(radiusDp: Int = 20) = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(Color.TRANSPARENT); cornerRadius = dp(radiusDp).toFloat(); setStroke(dp(3), FOCUS_RING)
        })
    }

    private fun rounded(color: Int, stroke: Int) = GradientDrawable().apply { setColor(color); cornerRadius = layoutCornerRadius() * 1.35f; setStroke(dp(1), stroke) }
    private fun matchButton(top: Int = 0, height: Int = 68) = LinearLayout.LayoutParams(-1, dp(height)).apply { topMargin = dp(top) }
    private fun space(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(height)); tag = SPACER }

    /**
     * One vertical rhythm for every card, whatever margins each control builder chose:
     * buttons are one height with one gap, a note under a button closes its group with a larger gap,
     * and the last item adds nothing to the card's own padding.
     */
    private fun normalizeSpacing(container: LinearLayout, isCard: Boolean = true) {
        if (AirPlayPersistence.isPhoneBrowserMode(this)) {
            BrowserNativeSettingsUi(this).normalizeSpacing(container)
            return
        }
        if (container.orientation != LinearLayout.VERTICAL) return
        for (i in container.childCount - 1 downTo 0) {
            if (container.getChildAt(i).tag == SPACER) container.removeViewAt(i)
        }
        fun isNote(view: View?) = view is TextView && view !is Button
        fun isToggleRow(view: View?) = view is LinearLayout && view.orientation == LinearLayout.HORIZONTAL &&
            (0 until view.childCount).any { view.getChildAt(it) is Switch }
        fun isControl(view: View?) = view is Button || isToggleRow(view)
        var previous: View? = null
        var last: View? = null
        var noteFollowsButton = false
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            val next = container.getChildAt(i + 1)
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            when {
                child is Button -> {
                    lp.height = dp(CONTROL_HEIGHT_DP); lp.topMargin = 0
                    lp.bottomMargin = dp(if (isNote(next)) NOTE_ATTACH_GAP_DP else CONTROL_GAP_DP)
                }
                // Toggle rows carried their own vertical padding, which doubled the gap after a button.
                isToggleRow(child) -> {
                    child.setPadding(child.paddingLeft, 0, child.paddingRight, 0)
                    lp.topMargin = 0
                    lp.bottomMargin = dp(if (isNote(next)) NOTE_ATTACH_GAP_DP else CONTROL_GAP_DP)
                }
                child is TextView -> {
                    if (!isNote(previous)) noteFollowsButton = isControl(previous)
                    child.setPadding(child.paddingLeft, 0, child.paddingRight, 0)
                    lp.topMargin = 0
                    // Lines of one note stay together; the gap after the last line closes the group.
                    lp.bottomMargin = dp(when {
                        isNote(next) -> NOTE_LINE_GAP_DP
                        noteFollowsButton -> GROUP_GAP_DP
                        else -> CONTROL_GAP_DP
                    })
                }
                child is LinearLayout && child.orientation == LinearLayout.VERTICAL -> {
                    normalizeSpacing(child, isCard = false)
                    lp.topMargin = 0; lp.bottomMargin = 0
                }
                // Any other row (an icon preview, a status line) gets the same gap; the card heading keeps its padding.
                i > 0 || !isCard -> { lp.topMargin = 0; lp.bottomMargin = dp(CONTROL_GAP_DP) }
            }
            child.layoutParams = lp
            if (child.visibility != View.GONE) last = child
            previous = child
        }
        // A nested group keeps its trailing gap so it does not touch the control after it.
        if (isCard && !(last is LinearLayout && last.orientation == LinearLayout.VERTICAL)) {
            (last?.layoutParams as? LinearLayout.LayoutParams)?.let { it.bottomMargin = 0; last.layoutParams = it }
        }
    }
    // Rounded, not truncated: below 160 dpi dp(1) became 0 and every border vanished.
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun startAppearanceUpdates() {
        appearanceUpdatesResumed = true
        appearanceObserverRemoval?.invoke()
        appearanceObserverRemoval = AppAppearanceRuntime.observeHost {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                checkForAppearanceChange()
            } else {
                handler.post { if (appearanceUpdatesResumed) checkForAppearanceChange() }
            }
        }
        handler.removeCallbacks(appearancePoll)
        handler.post(appearancePoll)
        applyPendingAppearanceRender()
    }

    private fun checkForAppearanceChange() {
        if (refreshAppearance()) {
            requestAppearanceRender()
        }
    }

    private fun requestAppearanceRender(focusAppearanceButton: Boolean = false) {
        appearanceRenderPending = true
        appearanceButtonFocusPending = appearanceButtonFocusPending || focusAppearanceButton
        if (!appearanceUpdatesResumed || shouldDeferAppearanceRender(
                windowKeyLearning = windowLearning != null,
                serviceKeyLearning = WheelKeyService.isLearning(),
            )
        ) return
        appearanceRenderPending = false
        val restoreAppearanceButton = appearanceButtonFocusPending
        appearanceButtonFocusPending = false
        render(
            appearanceOnly = true,
            preferredFocusTag = APPEARANCE_BUTTON_TAG.takeIf { restoreAppearanceButton },
        )
    }

    private fun applyPendingAppearanceRender() {
        if (!appearanceRenderPending) return
        handler.post {
            if (appearanceRenderPending && appearanceUpdatesResumed &&
                !shouldDeferAppearanceRender(
                    windowKeyLearning = windowLearning != null,
                    serviceKeyLearning = WheelKeyService.isLearning(),
                )
            ) {
                requestAppearanceRender()
            }
        }
    }

    private fun refreshAppearance(): Boolean {
        val resolved = resolveAppNightNow()
        if (resolved == appNight && palette === DiPlayPalette.of(resolved)) return false
        appNight = resolved
        palette = DiPlayPalette.of(resolved)
        return true
    }

    // The system draws the next launch's starting window before any app code runs. API 33 is the first
    // release that lets the app choose it; older head units keep the dark frame. Auto stays dark: the time
    // of the next launch is unknown, and a dark frame in daylight is safer than a bright frame at night.
    private fun rememberLaunchAppearance() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val light = AirPlayPersistence.loadAppAppearance(this) == AppAppearance.LIGHT
        splashScreen.setSplashScreenTheme(if (light) R.style.Theme_Xcertplay_Light else R.style.Theme_Xcertplay)
    }

    private fun applyWindowAppearance() {
        window.setBackgroundDrawable(ColorDrawable(palette.background))
        window.statusBarColor = palette.systemBar
        window.navigationBarColor = palette.systemBar
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = palette.systemBarIconsAreDark
            isAppearanceLightNavigationBars = palette.systemBarIconsAreDark
        }
        applyFullscreenMode()
    }

    private val BG get() = palette.background
    private val SURFACE get() = palette.surface
    private val BUTTON get() = palette.button
    private val BORDER get() = palette.outline
    private val ACCENT get() = palette.accent
    private val ON_ACCENT get() = palette.onAccent
    private val RAIL_SELECTED get() = palette.railSelected
    private val RAIL_SELECTED_BORDER get() = palette.railSelectedOutline
    private val TEXT get() = palette.primaryText
    private val MUTED get() = palette.secondaryText
    private val WARNING get() = palette.warning
    private val READY get() = palette.success
    private val RIPPLE get() = palette.ripple
    private val FOCUS_RING get() = palette.focusRing

    companion object {
        private fun alignedTextCentreY(
            view: TextView,
            text: CharSequence,
            bounds: android.graphics.Rect,
            drawingBaseline: Int = view.baseline,
        ): Float {
            if (usesChineseGlyphAlignment(view.resources.configuration.locales[0].language, text)) {
                val value = text.toString()
                view.paint.getTextBounds(value, 0, value.length, bounds)
                return drawingBaseline + (bounds.top + bounds.bottom) / 2f
            }
            // Keep the baseline stable when labels contain descenders or accents.
            val metrics = view.paint.fontMetrics
            return drawingBaseline + (metrics.ascent + metrics.descent) / 2f
        }

        private fun usesChineseGlyphAlignment(language: String, text: CharSequence): Boolean {
            return language == "zh" && text.isNotBlank() &&
                text.none { it in 'A'..'Z' || it in 'a'..'z' }
        }

        internal fun isLauncherIntent(intent: Intent): Boolean =
            intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
                !intent.hasExtra("page")

        private const val BYD_VEHICLE_TAG = "DiPlay-BYD13"
        private const val VEHICLE_VALIDATION_RETRY_MILLIS = 500L

        // BYD's settings app answers sixty standard android.settings actions with an activity in its
        // "unsupport" package instead of a real screen. It does nothing but report string/unsupport_tips
        // ("the multimedia system does not support this operation"), and startActivity reports success
        // when it reaches it, so reaching it cannot be told apart from a real screen by catching a throw.
        private const val BYD_SETTINGS_PACKAGE = "com.byd.vehiclesettings"
        private const val BYD_SETTINGS_TAG = "DiPlay-Settings"

        // BYD's own screens. An explicit component skips intent-filter matching, so the decoy cannot
        // answer one. Source: docs/BYD-settings-entry-points.md.
        private val BYD_BLUETOOTH_MANAGER =
            ComponentName("com.byd.btsetting", "com.byd.btsetting.BluetoothManagerDialog")
        private val BYD_HOTSPOT =
            ComponentName(BYD_SETTINGS_PACKAGE, "$BYD_SETTINGS_PACKAGE.system.mvp.view.link.hotspot.PerHospotActivity")

        private const val ADB_KEY_SAVE_WAIT_MILLIS = 500L
        private const val APPEARANCE_POLL_MILLIS = 2_000L
        private const val APPEARANCE_BUTTON_TAG = "app_appearance_button"
        private const val SETTINGS_SEARCH_BUTTON_TAG = "settings_search_button"
        private const val SETTINGS_HEADER_COMPACT_GAP_DP = 8
        private const val SETTINGS_HEADER_GAP_DP = 12
        private const val SETTINGS_SEARCH_RESULTS_GAP_DP = 6
        private const val SETTINGS_SEARCH_RESULTS_SHORT_HEIGHT_DP = 200
        private const val SETTINGS_SEARCH_RESULTS_HEIGHT_DP = 380
        private const val VALUE_SEPARATOR = " · "
        private const val SEARCH_HIGHLIGHT_MILLIS = 900L
        private const val SPACER = "spacer"
        private const val CONTROL_HEIGHT_DP = 60
        private const val CONTROL_GAP_DP = 12
        private const val GROUP_GAP_DP = 20
        private const val NOTE_LINE_GAP_DP = 4
        private const val NOTE_ATTACH_GAP_DP = 6
        private const val SETTINGS_BLOCK_GAP_DP = 16
    }
}
