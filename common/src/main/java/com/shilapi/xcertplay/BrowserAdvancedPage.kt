package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.diagnostics.RawTraffic
import java.util.concurrent.CancellationException
import java.io.Closeable

/** Pending requests can already be canceled when persistence fails. */
internal fun attemptAirPlayTrustClear(clear: () -> Unit): Boolean = try {
    clear()
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IllegalStateException) {
    false
}

/** Product-owned advanced controls; upstream settings remain available through their internal API. */
internal class BrowserAdvancedPage(
    private val activity: Activity,
    private val changed: () -> Unit,
    private val returnToMain: () -> Unit,
    private val showLogs: () -> Unit,
    private val saveDiagnosticLevel: (Context, DiagnosticLogLevel) -> Unit = { context, level ->
        AirPlayPersistence.saveDiagnosticLogLevel(context, level)
    },
    private val reportFactory: (Activity, () -> Boolean, () -> Unit) -> A2uiDiagnosticReportActionView =
        { host, busy, action -> A2uiDiagnosticReportActionView(host, busy, action) },
) {
    private val ui = TiPlayNativeUi(activity)
    private val spacing = BrowserNativeSettingsUi(activity)
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    val view: View = spacing.page(content, ::retireHiddenReport, ::restoreDiagnosticOutcome)
    private fun heading(id: Int) {
        val heading = A2uiAboutTextView(activity, "advanced-heading-$id",
            listOf(AboutTextLine(activity.getString(id), "h3")))
        content.addView(heading.view.also(spacing::section),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16); bottomMargin = ui.dp(8) })
    }
    private lateinit var debugControl: A2uiDiagnosticSwitchView
    private var diagnosticBusyWatch: Closeable? = null
    private var diagnosticCaptureWatch: Closeable? = null
    private var diagnosticStopWatch: Closeable? = null
    private lateinit var reportControl: A2uiDiagnosticReportActionView
    private val airPlayControl: A2uiBooleanSettingView
    private val carPlayControl: A2uiBooleanSettingView
    private val locationControl: A2uiBooleanSettingView
    private val audioControl: A2uiBooleanSettingView
    private val rightHandDriveControl: A2uiBooleanSettingView
    private lateinit var frameRateControl: A2uiFrameRateView
    private val backControl: A2uiBackButtonView
    private lateinit var forgetAirPlayControl: A2uiLocalActionButtonView

    init {
        backControl = A2uiBackButtonView(activity, onBack = returnToMain)
        content.addView(backControl.view, LinearLayout.LayoutParams(-1, -2))
        frameRateControl = A2uiFrameRateView(activity, read = { AirPlayPersistence.loadFps(activity) },
            choose = { fps, updateLabel ->
                AirPlayPersistence.saveFps(activity, fps)
                updateLabel()
                configurationChanged()
            })
        content.addView(frameRateControl.view, LinearLayout.LayoutParams(-1, -2))
        heading(R.string.carplay_controls)
        carPlayControl = A2uiBooleanSettingView(activity, "carplay-settings",
            R.string.settings_carplay_disable, R.string.settings_carplay_disable_description,
            read = { BrowserCarPlaySettings.disabled(activity) },
            save = { BrowserCarPlaySettings.setDisabled(activity, it) }, showChangeFeedback = true, contextualFeedback = true,
            feedbackText = { disabled -> activity.getString(
                if (disabled) R.string.settings_carplay_disabled else R.string.settings_carplay_enabled) })
        content.addView(carPlayControl.view, LinearLayout.LayoutParams(-1, -2))
        locationControl = A2uiBooleanSettingView(activity, "location-settings",
            R.string.settings_browser_location_disable, R.string.settings_browser_location_disable_description,
            read = { com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity) },
            save = {
                com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, it)
                configurationChanged()
            }, showChangeFeedback = true, contextualFeedback = true,
            feedbackText = { disabled -> activity.getString(
                if (disabled) R.string.settings_browser_location_disabled_status else R.string.settings_browser_location_enabled_status) })
        content.addView(locationControl.view, LinearLayout.LayoutParams(-1, -2))
        audioControl = A2uiBooleanSettingView(activity, "carplay-audio-settings",
            R.string.settings_disable_carplay_audio, R.string.settings_disable_carplay_audio_description,
            read = { BrowserCarPlayAudioSettings.disabled(activity) },
            save = {
                BrowserCarPlayAudioSettings.saveDisabled(activity, it)
                configurationChanged()
            }, showChangeFeedback = true, contextualFeedback = true)
        content.addView(audioControl.view, LinearLayout.LayoutParams(-1, -2))
        rightHandDriveControl = A2uiBooleanSettingView(activity, "right-hand-drive-settings",
            R.string.right_hand_drive, R.string.place_carplay_s_controls_closer_to_the_driver,
            read = { AirPlayPersistence.loadRightHandDrive(activity) },
            save = {
                AirPlayPersistence.saveRightHandDrive(activity, it)
                configurationChanged()
            }, showChangeFeedback = true, contextualFeedback = true)
        content.addView(rightHandDriveControl.view, LinearLayout.LayoutParams(-1, -2))
        heading(R.string.settings_airplay_title)
        airPlayControl = A2uiBooleanSettingView(activity, "airplay-settings",
            R.string.settings_airplay_disable, R.string.settings_airplay_disable_description,
            read = { AirPlayReceiverSettings.isDisabled(activity) },
            save = { AirPlayReceiverSettings.setDisabled(activity, it) }, showChangeFeedback = true, contextualFeedback = true,
            feedbackText = { disabled -> activity.getString(
                if (disabled) R.string.settings_airplay_disabled_status else R.string.settings_airplay_enabled_status) })
        content.addView(airPlayControl.view, LinearLayout.LayoutParams(-1, -2))
        forgetAirPlayControl = A2uiLocalActionButtonView(activity, LocalSettingsAction.FORGET_AIRPLAY, onAction = {
            val cleared = attemptAirPlayTrustClear { AirPlayDeviceTrustStore.forgetAll(activity) }
            forgetAirPlayControl.showFeedback(if (cleared) R.string.settings_airplay_devices_forgotten
                else R.string.settings_airplay_devices_forget_failed)
        })
        content.addView(forgetAirPlayControl.view, LinearLayout.LayoutParams(-1, -2))
        heading(R.string.diagnostics)
        debugControl = A2uiDiagnosticSwitchView(activity,
            read = { RawTraffic.enabled },
            isBusy = { DiagnosticLogActions.busy || DiagnosticLogActions.hasPendingSwitchOutcome() },
            change = { enabled ->
                if (enabled) {
                    DiagnosticLogActions.runWhenIdle {
                        try {
                            saveDiagnosticLevel(activity, DiagnosticLogLevel.DEBUG)
                            DiagnosticLogDialog.captureStartedInForeground()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            debugControl.showFeedback(R.string.settings_logs_action_failed)
                        } finally {
                            refreshDiagnostic()
                        }
                    }
                } else if (!enabled && !DiagnosticLogActions.tryStopFromSwitch(activity, ::refresh)) {
                    debugControl.stopRejected()
                }
            })
        content.addView(debugControl.view, LinearLayout.LayoutParams(-1, -2))
        reportControl = reportFactory(activity, { DiagnosticLogActions.busy }) {
            if (!DiagnosticLogActions.busy && view.isAttachedToWindow && view.isShown && !activity.isFinishing && !activity.isDestroyed) showLogs()
        }
        content.addView(reportControl.view, LinearLayout.LayoutParams(-1, -2))
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                diagnosticBusyWatch?.close()
                diagnosticCaptureWatch?.close()
                diagnosticStopWatch?.close()
                diagnosticStopWatch = DiagnosticLogActions.registerSwitch(activity, debugControl)
                diagnosticBusyWatch = DiagnosticLogActions.observeBusy { busy -> reportControl.setBusy(busy); refreshDiagnostic() }
                diagnosticCaptureWatch = DiagnosticLogs.observeCaptureState { refreshDiagnostic() }
                refreshDiagnostic()
            }
            override fun onViewDetachedFromWindow(v: View) {
                diagnosticBusyWatch?.close(); diagnosticBusyWatch = null
                diagnosticCaptureWatch?.close(); diagnosticCaptureWatch = null
                diagnosticStopWatch?.close(); diagnosticStopWatch = null
            }
        })
        refresh()
    }

    fun revealPendingDiagnostic(outcomeId: Long) {
        if (::debugControl.isInitialized) debugControl.revealPendingDiagnostic(outcomeId)
    }

    private fun restoreDiagnosticOutcome() {
        if (::debugControl.isInitialized) debugControl.view.post { DiagnosticLogActions.switchReady(activity) }
    }

    private fun retireHiddenReport() {
        if (::forgetAirPlayControl.isInitialized) forgetAirPlayControl.visibilityLost()
        if (::debugControl.isInitialized) debugControl.visibilityLost()
        if (::reportControl.isInitialized) reportControl.visibilityLost()
        if (::frameRateControl.isInitialized) frameRateControl.visibilityLost()
    }

    private fun configurationChanged() {
        changed()
        refresh()
    }

    fun refresh() {
        frameRateControl.refresh()
        carPlayControl.refresh()
        locationControl.refresh()
        audioControl.refresh()
        rightHandDriveControl.refresh()
        airPlayControl.refresh()
        refreshDiagnostic()
        spacing.normalizeSpacing(content, recursive = true)
    }

    private fun refreshDiagnostic() {
        if (activity.isFinishing || activity.isDestroyed) return
        debugControl.refresh()
        reportControl.refresh()
    }
}
