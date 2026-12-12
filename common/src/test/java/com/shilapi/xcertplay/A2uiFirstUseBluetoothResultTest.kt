package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter

/** Synthetic settings returns exercise the real A2UI action; no device setting is changed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseBluetoothResultTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val attempts = CopyOnWriteArrayList<String>()
    private var failPreferred = false
    private var failFallback = false

    @Before fun setup() {
        AppLocale.save(app, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        setEnabled(false)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        setEnabled(false)
        AppLocale.save(app, AppLocale.SYSTEM)
    }

    private fun setEnabled(enabled: Boolean) {
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(enabled)
    }

    private fun open(onOpen: (String) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            it.get().openPermissionSettings = { intent ->
                val action = requireNotNull(intent.action)
                attempts += action
                onOpen(action)
                if ((action == Settings.ACTION_BLUETOOTH_SETTINGS && failPreferred) ||
                    (action == Settings.ACTION_SETTINGS && failFallback)) throw ActivityNotFoundException()
            }
        }.setup()
        focusWindow()
    }

    private fun focusWindow() {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        runCatching { compose.onAllNodes(hasText("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }

    private fun label(enabled: Boolean) = activity.getString(R.string.settings_permission_bluetooth) +
        if (enabled) " ✓" else " ✕"

    private fun countText(resource: Int) =
        compose.onAllNodes(hasText(activity.getString(resource))).fetchSemanticsNodes().size

    private fun awaitButton(enabled: Boolean) = await {
        compose.onAllNodes(hasText(label(enabled))).fetchSemanticsNodes().size == 1
    }

    private fun click(enabled: Boolean) {
        awaitButton(enabled)
        compose.onNodeWithText(label(enabled)).performClick()
    }

    private fun returnFromSettings(enabled: Boolean) {
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            setEnabled(enabled)
            requireNotNull(controller).resume()
        }
        focusWindow()
    }

    private fun assertResultBelowButton(enabled: Boolean) {
        val resource = if (enabled) R.string.settings_bluetooth_enabled
            else R.string.settings_bluetooth_disabled
        await { countText(resource) == 1 && compose.onAllNodes(hasText(label(enabled))).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithText(label(enabled)).fetchSemanticsNode()
        val result = compose.onNodeWithTag("bluetooth-settings-error").fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
        assertTrue("Result belongs below the actual Bluetooth settings button", result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(0, countText(if (enabled) R.string.settings_bluetooth_disabled
            else R.string.settings_bluetooth_enabled))
    }

    private fun assertNoResult() {
        assertEquals(0, countText(R.string.settings_bluetooth_enabled))
        assertEquals(0, countText(R.string.settings_bluetooth_disabled))
    }

    @Test fun preferredSettingsReturnReportsActualBluetoothChangeBelowItsButton() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        assertEquals(listOf(Settings.ACTION_BLUETOOTH_SETTINGS), attempts.toList())
        assertNoResult() // Merely opening settings is not a permission change.
        returnFromSettings(enabled = true)
        assertResultBelowButton(enabled = true)
        assertFalse(activity.isFinishing)
    }

    @Test
    @Config(sdk = [30, 31])
    fun preferredBluetoothSettingsReportsActualChangeOnAndroid11And12() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        assertEquals(listOf(Settings.ACTION_BLUETOOTH_SETTINGS), attempts.toList())
        assertNoResult()
        returnFromSettings(enabled = true)
        assertResultBelowButton(enabled = true)
    }

    @Test fun genericFallbackDoesNotClaimBluetoothChanges() {
        setEnabled(true)
        failPreferred = true
        open()
        click(enabled = true)
        await { attempts.size == 2 }
        assertEquals(listOf(Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS), attempts.toList())
        assertNoResult()
        returnFromSettings(enabled = false)
        awaitButton(enabled = false)
        assertNoResult()
    }

    @Test fun unchangedReturnAndLaterExternalChangeDoNotInventAnActionResult() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        returnFromSettings(enabled = false)
        awaitButton(enabled = false)
        assertNoResult()
        returnFromSettings(enabled = true) // No Bluetooth action owns this later change.
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun failedDestinationsDoNotOwnExternalChangeAndRetryCanReportItsOwnResult() {
        failPreferred = true
        failFallback = true
        open()
        click(enabled = false)
        await { attempts.size == 2 && countText(R.string.settings_system_settings_unavailable) == 1 }
        returnFromSettings(enabled = true)
        awaitButton(enabled = true)
        assertNoResult()
        failPreferred = false
        failFallback = false
        click(enabled = true)
        await { attempts.size == 3 && countText(R.string.settings_system_settings_unavailable) == 0 }
        returnFromSettings(enabled = false)
        assertResultBelowButton(enabled = false)
    }

    @Test fun externalChangeClearsAResultThatNoLongerMatchesSystemState() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        returnFromSettings(enabled = true)
        assertResultBelowButton(enabled = true)
        returnFromSettings(enabled = false)
        awaitButton(enabled = false)
        assertNoResult()
    }

    @Test fun separateSettingsVisitsReportOnlyTheirOwnActualChange() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        returnFromSettings(enabled = true)
        assertResultBelowButton(enabled = true)
        click(enabled = true)
        await { attempts.size == 2 && countText(R.string.settings_bluetooth_enabled) == 0 }
        returnFromSettings(enabled = false)
        assertResultBelowButton(enabled = false)
    }

    @Test fun recreatedPageDoesNotAttributeAnUnrequestedExternalChange() {
        open()
        awaitButton(enabled = false)
        compose.runOnUiThread {
            requireNotNull(controller).pause().stop().destroy()
            controller = null
            setEnabled(true)
        }
        open()
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun recreatingPageWhileASettingsTicketIsPendingDoesNotClaimItsReturn() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause().stop().destroy()
            controller = null
            setEnabled(true)
        }
        open()
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun missingAdapterOnReturnDoesNotClaimBluetoothWasDisabled() {
        setEnabled(true)
        open()
        click(enabled = true)
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            ShadowBluetoothAdapter.setIsBluetoothSupported(false)
            assertNull(app.getSystemService(BluetoothManager::class.java).adapter)
            requireNotNull(controller).resume()
        }
        focusWindow()
        awaitButton(enabled = false)
        assertNoResult()
    }

    @Test fun connectRuntimeRequestDoesNotInheritAnEarlierBluetoothSettingsTicket() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        click(enabled = false)
        await { shadowOf(activity).lastRequestedPermission != null }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            setEnabled(true)
            requireNotNull(controller).resume()
        }
        focusWindow()
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun connectAppSettingsReturnDoesNotReportBluetoothStateAsItsResult() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        app.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.BLUETOOTH_CONNECT, true).commit()
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.single())
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            setEnabled(true)
            requireNotNull(controller).resume()
        }
        focusWindow()
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun lostConnectPermissionDoesNotMakeTheAdapterLookDisabled() {
        setEnabled(true)
        open()
        click(enabled = true)
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            setEnabled(false)
            requireNotNull(controller).resume()
        }
        focusWindow()
        awaitButton(enabled = false)
        assertNoResult()
    }

    @Test fun hiddenBluetoothRowDoesNotClaimTheReturn() {
        open()
        click(enabled = false)
        await { attempts.size == 1 }
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            activity.window.decorView.findViewWithTag<View>("bluetooth_permission_row").visibility = View.GONE
            setEnabled(true)
            requireNotNull(controller).resume()
        }
        focusWindow()
        awaitButton(enabled = true)
        assertNoResult()
    }

    @Test fun synchronousReturnBeforeLauncherThrowsPreservesResultAndSkipsFallback() {
        open(onOpen = { action ->
            if (action == Settings.ACTION_BLUETOOTH_SETTINGS) {
                // Exercise the real Activity lifecycle callback synchronously inside the injected launcher.
                requireNotNull(controller).pause()
                setEnabled(true)
                requireNotNull(controller).resume()
                requireNotNull(controller).windowFocusChanged(true)
                throw ActivityNotFoundException()
            }
        })
        click(enabled = false)
        await { attempts.isNotEmpty() && countText(R.string.settings_bluetooth_enabled) == 1 }
        assertEquals(listOf(Settings.ACTION_BLUETOOTH_SETTINGS), attempts.toList())
        assertEquals(0, countText(R.string.settings_system_settings_unavailable))
        assertResultBelowButton(enabled = true)
    }

}
