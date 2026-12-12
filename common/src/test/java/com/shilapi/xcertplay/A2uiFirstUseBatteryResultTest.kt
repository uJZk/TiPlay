package com.shilapi.xcertplay

import android.content.ActivityNotFoundException
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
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

/** Synthetic settings returns exercise the real A2UI action; no device setting is changed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseBatteryResultTest {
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
        setExempt(false)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        setExempt(false)
        AppLocale.save(app, AppLocale.SYSTEM)
    }

    private fun setExempt(exempt: Boolean) {
        shadowOf(app.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(app.packageName, exempt)
    }

    private fun open(onOpen: (String) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().openPermissionSettings = { intent ->
                val action = requireNotNull(intent.action)
                attempts += action
                onOpen(action)
                if ((action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS && failPreferred) ||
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

    private fun label(exempt: Boolean) = activity.getString(R.string.settings_ignore_battery_optimization) +
        if (exempt) " ✓" else " ✕"

    private fun countText(resource: Int) =
        compose.onAllNodes(hasText(activity.getString(resource))).fetchSemanticsNodes().size

    private fun awaitButton(exempt: Boolean) = await {
        compose.onAllNodes(hasText(label(exempt))).fetchSemanticsNodes().size == 1
    }

    private fun click(exempt: Boolean) {
        awaitButton(exempt)
        compose.onNodeWithText(label(exempt)).performClick()
    }

    private fun returnFromSettings(exempt: Boolean) {
        compose.runOnUiThread {
            requireNotNull(controller).pause()
            setExempt(exempt)
            requireNotNull(controller).resume()
        }
        focusWindow()
    }

    private fun assertResultBelowButton(exempt: Boolean) {
        val resource = if (exempt) R.string.settings_battery_optimization_ignored
            else R.string.settings_battery_optimization_applied
        await { countText(resource) == 1 && compose.onAllNodes(hasText(label(exempt))).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithText(label(exempt)).fetchSemanticsNode()
        val result = compose.onNodeWithTag("battery-optimization-error").fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
        assertTrue("Result belongs below the actual battery settings button", result.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(0, countText(if (exempt) R.string.settings_battery_optimization_applied
            else R.string.settings_battery_optimization_ignored))
    }

    private fun assertNoResult() {
        assertEquals(0, countText(R.string.settings_battery_optimization_ignored))
        assertEquals(0, countText(R.string.settings_battery_optimization_applied))
    }

    @Test fun preferredSettingsReturnReportsActualExemptionBelowItsButton() {
        open()
        click(exempt = false)
        await { attempts.size == 1 }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), attempts.toList())
        assertNoResult() // Merely opening settings is not a permission change.
        returnFromSettings(exempt = true)
        assertResultBelowButton(exempt = true)
        assertFalse(activity.isFinishing)
    }

    @Test fun fallbackSettingsReturnReportsActualRevocationBelowItsButton() {
        setExempt(true)
        failPreferred = true
        open()
        click(exempt = true)
        await { attempts.size == 2 }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_SETTINGS), attempts.toList())
        assertNoResult()
        returnFromSettings(exempt = false)
        assertResultBelowButton(exempt = false)
    }

    @Test fun unchangedReturnAndLaterExternalChangeDoNotInventAnActionResult() {
        open()
        click(exempt = false)
        await { attempts.size == 1 }
        returnFromSettings(exempt = false)
        awaitButton(exempt = false)
        assertNoResult()
        returnFromSettings(exempt = true) // No battery action owns this later change.
        awaitButton(exempt = true)
        assertNoResult()
    }

    @Test fun failedDestinationsDoNotOwnExternalChangeAndRetryCanReportItsOwnResult() {
        failPreferred = true
        failFallback = true
        open()
        click(exempt = false)
        await { attempts.size == 2 && countText(R.string.settings_battery_settings_unavailable) == 1 }
        returnFromSettings(exempt = true)
        awaitButton(exempt = true)
        assertNoResult()
        failPreferred = false
        failFallback = false
        click(exempt = true)
        await { attempts.size == 3 && countText(R.string.settings_battery_settings_unavailable) == 0 }
        returnFromSettings(exempt = false)
        assertResultBelowButton(exempt = false)
    }

    @Test fun externalChangeClearsAResultThatNoLongerMatchesSystemState() {
        open()
        click(exempt = false)
        await { attempts.size == 1 }
        returnFromSettings(exempt = true)
        assertResultBelowButton(exempt = true)
        returnFromSettings(exempt = false)
        awaitButton(exempt = false)
        assertNoResult()
    }

    @Test fun separateSettingsVisitsReportOnlyTheirOwnActualChange() {
        open()
        click(exempt = false)
        await { attempts.size == 1 }
        returnFromSettings(exempt = true)
        assertResultBelowButton(exempt = true)
        click(exempt = true)
        await { attempts.size == 2 && countText(R.string.settings_battery_optimization_ignored) == 0 }
        returnFromSettings(exempt = false)
        assertResultBelowButton(exempt = false)
    }

    @Test fun recreatedPageDoesNotAttributeAnUnrequestedExternalChange() {
        open()
        awaitButton(exempt = false)
        compose.runOnUiThread {
            requireNotNull(controller).pause().stop().destroy()
            controller = null
            setExempt(true)
        }
        open()
        awaitButton(exempt = true)
        assertNoResult()
    }

    @Test fun synchronousReturnBeforeLauncherThrowsPreservesResultAndSkipsFallback() {
        open(onOpen = { action ->
            if (action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                // Exercise the real Activity lifecycle callback synchronously inside the injected launcher.
                requireNotNull(controller).pause()
                setExempt(true)
                requireNotNull(controller).resume()
                requireNotNull(controller).windowFocusChanged(true)
                throw ActivityNotFoundException()
            }
        })
        click(exempt = false)
        await { attempts.isNotEmpty() && countText(R.string.settings_battery_optimization_ignored) == 1 }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), attempts.toList())
        assertEquals(0, countText(R.string.settings_battery_settings_unavailable))
        assertResultBelowButton(exempt = true)
    }

}
