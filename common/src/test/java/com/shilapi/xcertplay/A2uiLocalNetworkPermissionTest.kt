package com.shilapi.xcertplay

import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", shadows = [A2uiLocalNetworkPermissionTest.Denied::class])
class A2uiLocalNetworkPermissionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private lateinit var rows: LinearLayout

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        TeslaBrowserLink.resetForTest()
        LocalNetworkPermission.markRequested(activity)
        rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        activity.setContentView(rows)
    }

    @After fun cleanup() {
        compose.runOnUiThread {
            activity.setContentView(View(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
        assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
        activity.getSharedPreferences("tiplay_browser_link", 0).edit().remove("local_network_requested").commit()
        LocalNetworkPermission.resetForTest()
        TeslaBrowserLink.resetForTest()
    }

    @Test fun failedSettingsLaunchShowsLiveFeedbackBelowTheAction() {
        var attempts = 0
        compose.runOnUiThread {
            TeslaBrowserLinkCard(activity, indexing = false,
                colors = HotspotExtraAddressCard.Colors(0, 0, 0),
                note = { TextView(activity).apply { text = it } },
                settingRow = { parent, _, _ -> parent.addView(TextView(activity)) },
                actionRow = { _, _, _ -> error("Phone action must be A2UI") },
                requestLocalNetwork = { error("Settings path must not request permission") },
                rerender = {}, compactEndpoint = true, hintReporter = { _, _ -> },
                hotspotReader = { null }, openSystemSettings = { attempts++; throw ActivityNotFoundException() },
            ).build(rows)
        }
        val label = activity.getString(R.string.settings_browser_local_network_allow)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runCatching { compose.onNodeWithText(label).fetchSemanticsNode(); true }.getOrDefault(false)
        }
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runCatching { compose.onAllNodes(hasTestTag("local-action-feedback")).fetchSemanticsNodes().size == 1 }.getOrDefault(false)
        }
        assertEquals(1, attempts)
        val button = compose.onNodeWithText(label).fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("local-action-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        compose.onNodeWithText(activity.getString(R.string.open_this_setting_from_your_car_s_settings_app)).assertExists()
        compose.runOnUiThread { rows.removeAllViews() }
        compose.onNodeWithTag("local-action-feedback").assertDoesNotExist()
    }

    @Implements(LocalNetworkPermission::class, isInAndroidSdk = false)
    class Denied {
        @Suppress("EXPOSED_FUNCTION_RETURN_TYPE")
        @Implementation fun state(context: Context): LocalNetworkPermission.State = LocalNetworkPermission.State.DENIED
    }
}
