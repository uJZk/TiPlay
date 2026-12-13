package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R

internal object BrowserAboutPage {
    fun build(activity: Activity, version: String, updates: (LinearLayout) -> Unit = {},
        top: (LinearLayout) -> Unit = {},
        backFactory: (Activity, () -> Unit) -> A2uiLocalActionButtonView = { host, action ->
            A2uiLocalActionButtonView(host, LocalSettingsAction.ABOUT_BACK, onAction = action)
        }, onAccessibilityInteraction: () -> Unit = {},
        onScrollPositionChanged: (android.widget.ScrollView) -> Unit = {}, back: () -> Unit): View {
        val spacing = BrowserNativeSettingsUi(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        top(content)
        val backControl = backFactory(activity, back)
        content.addView(backControl.view, LinearLayout.LayoutParams(-1, -2))
        val introduction = A2uiAboutTextView(activity, "about-introduction", listOf(
            AboutTextLine(activity.getString(R.string.diplay), "h1"),
            AboutTextLine(activity.getString(R.string.settings_phone_about_tagline), "body"),
            AboutTextLine(version, "h2"),
            AboutTextLine(activity.getString(R.string.settings_phone_about_description), "body"),
        ), card = true)
        content.addView(introduction.view.also(spacing::section), LinearLayout.LayoutParams(-1, -2))
        updates(content)
        val openSource = A2uiAboutTextView(activity, "about-open-source", listOf(
            AboutTextLine(activity.getString(R.string.made_possible_by_open_source), "h3"),
            AboutTextLine(activity.getString(R.string.receiver_based_on_xcertplay_licensed_under_gpl_3_0_diplay), "body"),
        ), card = true)
        content.addView(openSource.view.also(spacing::section), LinearLayout.LayoutParams(-1, -2))
        spacing.normalizeSpacing(content, recursive = true)
        return spacing.page(content, onAccessibilityInteraction = onAccessibilityInteraction,
            onScrollPositionChanged = onScrollPositionChanged)
    }
}
