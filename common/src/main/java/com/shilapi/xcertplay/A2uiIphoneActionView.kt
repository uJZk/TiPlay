package com.shilapi.xcertplay

import android.app.Activity
import android.text.BidiFormatter
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.shilapi.xcertplay.host.R

/** A fixed action and independently updated, locally displayed selection state. */
internal class A2uiIphoneActionView(
    private val activity: Activity,
    onChoose: () -> Unit,
    processorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    onDispatch: () -> Unit = {},
    onOpenBluetoothSettings: (A2uiLocalActionButtonView.FeedbackLease) -> Unit = {},
    bluetoothSettingsProcessorFactory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
    },
    onBluetoothSettingsDispatch: () -> Unit = {},
) {
    private var selection: String? = null
    private var status by mutableStateOf(activity.getString(R.string.setup_iphone_none))
    private val action = A2uiLocalActionButtonView(
        activity, LocalSettingsAction.CHOOSE_IPHONE, onChoose, processorFactory,
        buttonTag = "iphone_choose_action", buttonSuffix = {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Text(" · " + BidiFormatter.getInstance(isRtl).unicodeWrap(status), Modifier.testTag("iphone_selected_status"))
        },
        feedbackTag = "iphone-action-feedback", onAcceptedDispatch = onDispatch,
    )
    private lateinit var settingsAction: A2uiLocalActionButtonView
    var bluetoothSettingsOffered = false
        private set
    init {
        settingsAction = A2uiLocalActionButtonView(activity, LocalSettingsAction.IPHONE_BLUETOOTH_SETTINGS,
            onAction = action@{
                val lease = settingsAction.captureFeedbackLease() ?: return@action
                settingsAction.clearFeedback()
                onOpenBluetoothSettings(lease)
            }, processorFactory = bluetoothSettingsProcessorFactory,
            buttonTag = "iphone-bluetooth-settings-action", feedbackTag = "iphone-bluetooth-settings-feedback",
            onAcceptedDispatch = onBluetoothSettingsDispatch)
        settingsAction.setVisible(false)
    }
    val view: FrameLayout = object : FrameLayout(activity) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) { action.visibilityLost(); settingsAction.visibilityLost(); clearBluetoothOffFeedback() }
        }
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) { action.visibilityLost(); settingsAction.visibilityLost(); clearBluetoothOffFeedback() }
        }
    }.apply {
        tag = "iphone_action_host"
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(action.view, LinearLayout.LayoutParams(-1, -2))
            addView(settingsAction.view, LinearLayout.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -2))
    }

    /** selectionChanged is true when the underlying identity changed even if its name did not. */
    fun updateSelection(name: String?, selectionChanged: Boolean) {
        if (selection != name || selectionChanged) action.invalidatePendingAction()
        selection = name
        status = if (name == null) activity.getString(R.string.setup_iphone_none)
            else name
    }

    fun visibilityLost() { action.visibilityLost(); settingsAction.visibilityLost() }
    fun retireBluetoothSettingsAction() = settingsAction.visibilityLost()
    fun captureFeedbackLease() = action.captureFeedbackLease()
    fun showPersistentFeedback(message: Int, lease: A2uiLocalActionButtonView.FeedbackLease) =
        action.showPersistentFeedback(message, lease)
    /** A returned system permission reports its current state without scrolling the page. */
    fun showPermissionStatus(message: Int) = action.showPersistentFeedbackWithoutReveal(message)
    fun showBluetoothOffFeedback(message: Int, lease: A2uiLocalActionButtonView.FeedbackLease) {
        if (action.showPersistentFeedback(message, lease, acknowledged = ::clearBluetoothOffFeedback)) {
            bluetoothSettingsOffered = true
            settingsAction.setVisible(true)
        }
    }
    fun showBluetoothSettingsFeedback(message: Int, lease: A2uiLocalActionButtonView.FeedbackLease) =
        settingsAction.showPersistentFeedback(message, lease)
    fun clearBluetoothOffFeedback() {
        if (!bluetoothSettingsOffered) return
        bluetoothSettingsOffered = false
        settingsAction.setVisible(false)
        action.clearFeedback()
    }
    fun clearFeedback() { clearBluetoothOffFeedback(); action.clearFeedback() }
    fun dispose() { settingsAction.dispose(); action.dispose() }
}
