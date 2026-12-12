package com.shilapi.xcertplay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.bluetooth.BluetoothManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class FirstUseActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun clearSetup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio"))
            context.getSharedPreferences(name, 0).edit().clear().commit()
        // USB needs no saved iPhone/network credentials. Tests of wireless validate them separately.
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
    }

    @Test fun firstOpenShowsChecklistAndSubsequentOpenRoutesToMain() {
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertPrimary(activity, R.string.onboarding_grant_missing)
        assertNull(shadowOf(activity).nextStartedActivity)
        finishSetup(controller)
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
        val next = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        assertTrue(next.get().isFinishing)
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(next.get()).nextStartedActivity.component?.className)
        next.pause().stop().destroy()
    }

    @Test fun completedSetupLauncherSchedulesAnOpenCheck() {
        context.getSharedPreferences("tiplay_first_use", 0).edit().putBoolean("setup_completed", true).commit()
        val calls = mutableListOf<android.content.Context>()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java)
        controller.get().scheduleOpenUpdateCheck = { calls += it }
        controller.create()
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(controller.get()).nextStartedActivity.component?.className)
        assertEquals(listOf(context), calls)
        controller.destroy()
    }

    @Test fun completedSetupOpensMainWhenUpdateSchedulingFails() {
        context.getSharedPreferences("tiplay_first_use", 0).edit().putBoolean("setup_completed", true).commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java)
        controller.get().scheduleOpenUpdateCheck = { throw IllegalStateException("synthetic scheduling failure") }
        controller.create()
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(controller.get()).nextStartedActivity.component?.className)
        assertTrue(controller.get().isFinishing)
        controller.destroy()
    }

    @Test fun initialSetupReviewAndRecreationScheduleOnResume() {
        val calls = mutableListOf<android.content.Context>()
        val initial = Robolectric.buildActivity(FirstUseActivity::class.java)
        initial.get().scheduleOpenUpdateCheck = { calls += it }
        initial.create()
        assertTrue(calls.isEmpty())
        initial.start().resume()
        assertEquals(listOf(context), calls)
        initial.pause().stop().destroy()
        calls.clear()

        val review = Robolectric.buildActivity(FirstUseActivity::class.java,
            Intent(context, FirstUseActivity::class.java).putExtra(FirstUseActivity.REVIEW, true))
        review.get().scheduleOpenUpdateCheck = { calls += it }
        review.create()
        assertTrue(calls.isEmpty())
        review.start().resume()
        assertEquals(listOf(context), calls)
        review.pause().stop().destroy()
        calls.clear()

        val restored = Robolectric.buildActivity(FirstUseActivity::class.java)
        restored.get().scheduleOpenUpdateCheck = { calls += it }
        restored.create(Bundle())
        assertTrue(calls.isEmpty())
        restored.start().resume()
        assertEquals(listOf(context), calls)
        restored.pause().stop().destroy()
    }

    @Test fun oldIntroductionCompletionDoesNotSkipActualSetup() {
        context.getSharedPreferences("tiplay_first_use", 0).edit().putBoolean("completed", true).commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        assertFalse(controller.get().isFinishing)
        assertPrimary(controller.get(), R.string.onboarding_grant_missing)
        controller.pause().stop().destroy()
    }

    @Test fun wirelessChecklistDoesNotRequireOrModifyConnectionConfiguration() {
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        awaitHelpHeading(activity)
        assertFalse(views(activity.window.decorView).filterIsInstance<Button>()
            .any { it.text == activity.getString(R.string.choose_iphone) })
        assertNull(BrowserConnectionDraft.load(context).phoneAddress)
        finishSetup(controller)
        assertTrue(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
        assertEquals(BrowserCarPlaySettings.Mode.WIRELESS, BrowserCarPlaySettings.mode(context))
        assertNull(BrowserConnectionDraft.load(context).phoneAddress)
        controller.pause().stop().destroy()
    }

    @Test fun usbVpnChecklistFollowsCarPlayEnabledState() {
        ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
        try {
            for (disabled in listOf(true, false)) {
                BrowserCarPlaySettings.setDisabled(context, disabled)
                val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
                val activity = controller.get()
                val label = activity.getString(R.string.onboarding_usb_vpn) + " ✕"
                if (disabled) {
                    compose.waitForIdle()
                    assertTrue(compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isEmpty())
                } else {
                    compose.waitUntil(5_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
                    assertEquals(Role.Button, compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsProperties.Role])
                }
                controller.pause().stop().destroy()
            }
        } finally {
            ShadowVpnService.setPrepareResult(null)
        }
    }

    @Test fun missingUsbVpnRequiresConfirmationOnlyWhenCarPlayIsEnabled() {
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        BrowserPermissionStatus.runtimeGroups(context).forEach {
            shadowOf(context).grantPermissions(*it.permissions.toTypedArray())
        }
        ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
        try {
            BrowserCarPlaySettings.setDisabled(context, true)
            var controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
            focusHost(controller)
            clickPrimary(controller, R.string.onboarding_finish)
            assertTrue(controller.get().isFinishing)
            controller.pause().stop().destroy()

            context.getSharedPreferences("tiplay_first_use", 0).edit().clear().commit()
            BrowserCarPlaySettings.setDisabled(context, false)
            controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
            focusHost(controller)
            clickPrimary(controller, R.string.onboarding_finish)
            assertFalse(controller.get().isFinishing)
            awaitDialog()
            cancelDialog()
            controller.pause().stop().destroy()
        } finally {
            ShadowVpnService.setPrepareResult(null)
        }
    }

    @Test fun disabledReceiversDoNotRequireBluetoothAndReenablingRefreshesTheChecklist() {
        val receiverPrefs = context.getSharedPreferences("tiplay_airplay_receiver", 0)
        BrowserCarPlaySettings.setDisabled(context, true)
        receiverPrefs.edit().putBoolean("disabled", true).commit()
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        try {
            val activity = controller.get()
            val content = LinearLayout(activity)
            val page = BrowserPermissionsPage(activity, content) { }
            val nearby = requireNotNull(content.findViewWithTag<View>("nearby_permission_row"))
            assertEquals(View.GONE, content.findViewWithTag<View>("bluetooth_permission_row").visibility)
            assertEquals(View.GONE, nearby.visibility)
            assertFalse(Manifest.permission.BLUETOOTH_CONNECT in page.missingRuntimePermissions())
            assertFalse(Manifest.permission.NEARBY_WIFI_DEVICES in page.missingRuntimePermissions())
            assertTrue(page.allGranted())

            receiverPrefs.edit().putBoolean("disabled", false).commit()
            page.refresh()
            assertEquals(View.VISIBLE, content.findViewWithTag<View>("bluetooth_permission_row").visibility)
            assertEquals(View.VISIBLE, nearby.visibility)
            assertTrue(Manifest.permission.BLUETOOTH_CONNECT in page.missingRuntimePermissions())
            assertTrue(Manifest.permission.BLUETOOTH_ADVERTISE in page.missingRuntimePermissions())

            receiverPrefs.edit().putBoolean("disabled", true).commit()
            BrowserCarPlaySettings.setDisabled(context, false)
            page.refresh()
            assertTrue(Manifest.permission.BLUETOOTH_CONNECT in page.missingRuntimePermissions())
            assertFalse(Manifest.permission.BLUETOOTH_ADVERTISE in page.missingRuntimePermissions())
        } finally {
            controller.pause().stop().destroy()
            receiverPrefs.edit().putBoolean("disabled", false).commit()
            BrowserCarPlaySettings.setDisabled(context, false)
        }
    }

    @Test fun permanentlyDeniedBluetoothCanBeRecoveredFromChecklist() {
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.BLUETOOTH_ADVERTISE)
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        context.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.BLUETOOTH_CONNECT, true).commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        focusHost(controller)
        val nearby = requireNotNull(controller.get().window.decorView.findViewWithTag<View>("nearby_permission_row"))
        compose.runOnUiThread { nearby.requestRectangleOnScreen(Rect(0, 0, nearby.width, nearby.height), true) }
        compose.onNodeWithTag("onboarding-nearby-action").performClick()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            shadowOf(controller.get()).peekNextStartedActivity() != null
        }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(controller.get()).nextStartedActivity.action)
        assertFalse(controller.get().isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun recreationShowsOnlyChecklistAndBackDoesNotCompleteIt() {
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        saved.putInt("first_use_step", 2) // Old wizard state cannot restore a removed step.
        val restored = Robolectric.buildActivity(FirstUseActivity::class.java).create(saved).start().resume().visible()
        val activity = restored.get()
        awaitHelpHeading(activity)
        assertPrimary(activity, R.string.onboarding_grant_missing)
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
        assertFalse(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
        restored.pause().stop().destroy()
    }

    @Test fun grantMissingRequestsOnlyMissingAndRefreshesAfterResult() {
        val granted = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context).grantPermissions(*granted)
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        clickPrimary(controller, R.string.onboarding_grant_missing)
        val request = shadowOf(activity).lastRequestedPermission
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), request.requestedPermissions)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertPrimary(activity, R.string.onboarding_finish)
        assertFalse(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
        controller.pause().stop().destroy()
    }

    @Test fun disabledFeaturesDoNotRequestMicrophoneOrLocation() {
        BrowserCarPlayAudioSettings.saveDisabled(context, true)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, true)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        clickPrimary(controller, R.string.onboarding_grant_missing)
        val requested = shadowOf(controller.get()).lastRequestedPermission.requestedPermissions.toList()
        assertFalse(Manifest.permission.RECORD_AUDIO in requested)
        assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in requested)
        assertFalse(Manifest.permission.ACCESS_COARSE_LOCATION in requested)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [29, 32])
    fun locationExplanationFollowsWirelessAndForwardingIndependently() {
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, true)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        try {
            val activity = controller.get()
            val content = LinearLayout(activity)
            activity.setContentView(content)
            val page = BrowserPermissionsPage(activity, content) { }
            val row = content.findViewWithTag<View>("location_permission_row")
            val wireless = activity.getString(R.string.settings_wireless_location_permission_reason)
            val forwarding = activity.getString(R.string.settings_browser_location_permission_reason)
            assertEquals(View.VISIBLE, row.visibility)
            assertLocationReason(wireless)

            com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, false)
            page.refresh()
            assertLocationReason("$wireless $forwarding")

            BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
            page.refresh()
            assertLocationReason(forwarding)
            com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, true)
            page.refresh()
            assertEquals(View.GONE, row.visibility)

            BrowserCarPlaySettings.setDisabled(context, true)
            BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
            com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, false)
            page.refresh()
            assertEquals(View.GONE, row.visibility)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun modernAndroidWirelessOnlyDescribesEnabledLocationForwarding() {
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, false)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        try {
            val content = LinearLayout(controller.get())
            controller.get().setContentView(content)
            BrowserPermissionsPage(controller.get(), content) { }
            assertLocationReason(controller.get().getString(R.string.settings_browser_location_permission_reason))
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(sdk = [32], qualifiers = "zh-rCN-w320dp-h480dp")
    fun oldAndroidWirelessOnlyShowsChineseWirelessLocationReason() {
        BrowserCarPlaySettings.setDisabled(context, false)
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.WIRELESS)
        com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(context, true)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        try {
            val content = LinearLayout(controller.get())
            controller.get().setContentView(content)
            BrowserPermissionsPage(controller.get(), content) { }
            assertLocationReason("旧版 Android 的无线连接可能需要位置权限。")
        } finally { controller.pause().stop().destroy() }
    }

    private fun assertLocationReason(expected: String) {
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("location-permission-reason") and hasText(expected))
                .fetchSemanticsNodes().size == 1
        }
        val reason = compose.onNodeWithTag("location-permission-reason").fetchSemanticsNode()
        val action = compose.onNodeWithTag("onboarding-location-action").fetchSemanticsNode()
        assertTrue("explanation must follow the location action", reason.boundsInWindow.top >= action.boundsInWindow.bottom)
    }

    @Test fun airPlayOnlyChecklistDoesNotRequestOrShowMicrophone() {
        BrowserCarPlaySettings.setDisabled(context, true)
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        clickPrimary(controller, R.string.onboarding_grant_missing)
        val requested = shadowOf(activity).lastRequestedPermission.requestedPermissions.toList()
        assertFalse(Manifest.permission.RECORD_AUDIO in requested)
        assertTrue(Manifest.permission.BLUETOOTH_CONNECT in requested)
        assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in requested)
        assertFalse(Manifest.permission.ACCESS_COARSE_LOCATION in requested)
        assertFalse(views(activity.window.decorView).filterIsInstance<Button>().any {
            it.visibility == View.VISIBLE && (it.text.startsWith(activity.getString(R.string.settings_permission_microphone)) ||
                it.text.startsWith(activity.getString(R.string.settings_permission_location)))
        })
        assertEquals(View.GONE, activity.window.decorView.findViewWithTag<View>("location_permission_row").visibility)
        assertEquals(View.GONE, activity.window.decorView.findViewWithTag<View>("microphone_permission_row").visibility)
        controller.pause().stop().destroy()
    }

    @Test fun batchRequestsAvailableGrantsBeforeOpeningSettingsForPermanentDenial() {
        val denied = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context).denyPermissions(*denied)
        context.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        clickPrimary(controller, R.string.onboarding_grant_missing)
        val requested = shadowOf(controller.get()).lastRequestedPermission.requestedPermissions.toList()
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in requested)
        assertFalse(Manifest.permission.RECORD_AUDIO in requested)
        assertNotEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(controller.get()).nextStartedActivity?.action)
        // Grants made in Android settings are read again on resume, without an activity result.
        controller.pause()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        controller.resume()
        val microphoneLabel = controller.get().getString(R.string.settings_permission_microphone) + " ✓"
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("onboarding-microphone-action") and hasText(microphoneLabel))
                .fetchSemanticsNodes().size == 1
        }
        controller.pause().stop().destroy()
    }

    @Test fun permanentDenialOffersAppSettingsAndFinishRequiresExplicitConfirmation() {
        val permissions = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        shadowOf(context).denyPermissions(*permissions)
        context.getSharedPreferences("tiplay_permission_requests", 0).edit().apply {
            permissions.forEach { putBoolean(it, true) }
        }.commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        clickPrimary(controller, R.string.onboarding_grant_missing)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        focusHost(controller)
        clickContinue(activity)
        assertFalse(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
        cancelDialog()
        assertFalse(activity.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun checklistActionsKeepSpacingAndTouchHeightWithoutStepNavigation() {
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java).setup()
        val activity = controller.get()
        val nav = activity.window.decorView.findViewWithTag<LinearLayout>("onboarding_navigation")
        val density = activity.resources.displayMetrics.density
        assertTrue(nav.childCount in 1..2)
        for (i in 0 until nav.childCount) {
            val child = nav.getChildAt(i)
            val params = child.layoutParams as LinearLayout.LayoutParams
            assertEquals(if (i == 0 || child.visibility == View.GONE) 0 else (8 * density).toInt(), params.topMargin)
            assertEquals(0, params.bottomMargin)
            when (child) {
                is Button -> assertTrue(child.minHeight >= (48 * density).toInt())
                is FrameLayout -> {
                    assertEquals("onboarding_primary_action", child.tag)
                    assertEquals("The primary host must contain exactly one ComposeView", 1,
                        views(child).filterIsInstance<ComposeView>().count())
                    compose.waitUntil(5_000) {
                        shadowOf(android.os.Looper.getMainLooper()).idle()
                        compose.onAllNodes(hasTestTag("onboarding-primary-action")).fetchSemanticsNodes().size == 1
                    }
                    val node = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
                    assertEquals(Role.Button, node.config[SemanticsProperties.Role])
                    assertTrue("The actual primary button must expose a click", node.config.contains(SemanticsActions.OnClick))
                    assertTrue("The actual primary button must be at least 48dp tall", node.size.height >= (48 * density).toInt())
                }
                else -> assertTrue(child is ComposeView)
            }
        }
        controller.pause().stop().destroy()
    }

    @Test fun reviewingCompletedSetupReturnsWithoutLaunchingAnotherHost() {
        context.getSharedPreferences("tiplay_first_use", 0).edit().putBoolean("setup_completed", true).commit()
        val controller = Robolectric.buildActivity(FirstUseActivity::class.java,
            Intent(context, FirstUseActivity::class.java).putExtra(FirstUseActivity.REVIEW, true)).setup()
        finishSetup(controller)
        assertTrue(controller.get().isFinishing)
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        controller.pause().stop().destroy()
    }

    private fun awaitHelpHeading(activity: FirstUseActivity) {
        val text = activity.getString(R.string.onboarding_help)
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
        }
        assertTrue(compose.onNodeWithText(text).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }

    private fun focusHost(controller: ActivityController<FirstUseActivity>) {
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            controller.get().window.decorView.hasWindowFocus()
        }
    }

    private fun dialogVisible() =
        compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1

    private fun awaitDialog() {
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            dialogVisible() && ShadowDialog.getShownDialogs().any { it.isShowing }
        }
        val dialog = ShadowDialog.getShownDialogs().last { it.isShowing }
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            if (!decor.hasWindowFocus()) {
                val root = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
        }
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            decor.hasWindowFocus()
        }
    }

    private fun confirmDialog() {
        awaitDialog()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val nodes = compose.onAllNodes(hasTestTag("onboarding-missing-confirm")).fetchSemanticsNodes()
            nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
        compose.onNodeWithTag("onboarding-missing-confirm").performClick()
    }

    private fun cancelDialog() {
        awaitDialog()
        compose.onNodeWithTag("onboarding-missing-cancel").performClick()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            !dialogVisible()
        }
    }

    private fun clickContinue(activity: FirstUseActivity) {
        val label = activity.getString(R.string.onboarding_continue)
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            dialogVisible() || activity.isFinishing
        }
    }

    private fun finishSetup(controller: ActivityController<FirstUseActivity>) {
        focusHost(controller)
        val activity = controller.get()
        val continuation = activity.window.decorView.findViewWithTag<View>("onboarding_continue_action")
        if (continuation?.visibility == View.VISIBLE) clickContinue(activity)
        else clickPrimary(controller, R.string.onboarding_finish)
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            dialogVisible() || activity.isFinishing
        }
        if (dialogVisible()) confirmDialog()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.isFinishing
        }
    }

    private fun assertPrimary(activity: FirstUseActivity, id: Int) {
        val label = activity.getString(id)
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("onboarding-primary-action") and hasText(label)).fetchSemanticsNodes().size == 1
        }
        assertEquals(Role.Button, compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode().config[SemanticsProperties.Role])
    }

    private fun clickPrimary(controller: ActivityController<FirstUseActivity>, id: Int) {
        val activity = controller.get()
        focusHost(controller)
        assertPrimary(activity, id)
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        compose.waitUntil(5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (id == R.string.onboarding_finish) dialogVisible() || activity.isFinishing
            else shadowOf(activity).lastRequestedPermission != null || shadowOf(activity).peekNextStartedActivity() != null
        }
    }

    private fun button(activity: FirstUseActivity, id: Int) = views(activity.window.decorView)
        .filterIsInstance<Button>().single { it.text == activity.getString(id) }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }
}
