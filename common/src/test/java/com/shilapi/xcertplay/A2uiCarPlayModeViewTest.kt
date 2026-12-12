package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiCarPlayModeViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: org.robolectric.android.controller.ActivityController<ComponentActivity>
    private lateinit var page: BrowserMainSettingsMenu
    private var changes = 0
    private val title get() = activity.getString(R.string.settings_browser_carplay_connection_mode)
    private val buttonTag = "carplay-mode-button"
    private fun optionTag(mode: BrowserCarPlaySettings.Mode) = "carplay-mode-option-${mode.name}"

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver", "tiplay_browser_network"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        // Wireless selection requires a valid saved network. These mode tests are
        // about selection semantics, while invalid edits are exercised separately.
        AirPlayPersistence.saveManualHotspotSsid(activity, "Mode test hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "mode-test-password")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        page = create()
        activity.setContentView(page.view)
        awaitButton()
    }

    @After fun cleanup() {
        compose.runOnIdle {
            page.dispose()
            // Do not leak the synthetic network into another test sharing this sandbox.
            activity.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
            activity.setContentView(TextView(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
    }
    private fun create() = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, { changes++ })
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun nodes(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private fun awaitButton() = await { nodes(buttonTag).size == 1 }
    private fun awaitMode(mode: BrowserCarPlaySettings.Mode) = await {
        compose.onAllNodes(hasTestTag(buttonTag) and hasText("$title · ${expected(mode)}")).fetchSemanticsNodes().size == 1
    }
    private fun open() {
        compose.onNodeWithTag(buttonTag).performClick()
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).size == 1 }
    }
    private fun choose(mode: BrowserCarPlaySettings.Mode) {
        open()
        compose.onNodeWithTag(optionTag(mode)).performClick()
        awaitMode(mode)
    }
    private fun expected(mode: BrowserCarPlaySettings.Mode) = activity.getString(when (mode) {
        BrowserCarPlaySettings.Mode.ALL -> R.string.settings_carplay_mode_all
        BrowserCarPlaySettings.Mode.WIRELESS -> R.string.default_connection_wireless
        BrowserCarPlaySettings.Mode.USB -> R.string.default_connection_usb
    })
    private fun control() = BrowserMainSettingsMenu::class.java.getDeclaredField("connectionMode")
        .apply { isAccessible = true }.get(page) as A2uiCarPlayModeView
    private fun capturedOption(mode: BrowserCarPlaySettings.Mode): () -> Unit {
        // Exercise the same session callback as the Compose option, even after its
        // LayoutNode is detached and the UI test semantics wrapper no longer exists.
        assertNotNull(compose.onNodeWithTag(optionTag(mode)).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val getter = A2uiCarPlayModeView::class.java.getDeclaredMethod("getActiveDialog").apply { isAccessible = true }
        val session = requireNotNull(getter.invoke(control()))
        val select = session.javaClass.getDeclaredMethod("select", BrowserCarPlaySettings.Mode::class.java)
            .apply { isAccessible = true }
        return { select.invoke(session, mode); Unit }
    }

    @Test fun actualA2uiModelUpdatesTheVisibleModeWithoutCallingHost() {
        val updaterField = A2uiCarPlayModeView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updater = updaterField.get(control()) as (List<String>) -> Unit
        val saved = BrowserCarPlaySettings.mode(activity)
        val next = if (saved == BrowserCarPlaySettings.Mode.USB) BrowserCarPlaySettings.Mode.ALL else BrowserCarPlaySettings.Mode.USB
        compose.runOnIdle { updater(listOf(next.name)) }
        awaitMode(next)
        assertEquals(saved, BrowserCarPlaySettings.mode(activity))
        assertEquals(0, changes)
    }

    @Test fun choicesPreserveBothReceiverSettingsAndApplyEverySelection() {
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                BrowserCarPlaySettings.setDisabled(activity, carDisabled)
                AirPlayReceiverSettings.setDisabled(activity, airDisabled)
            }
            for (mode in BrowserCarPlaySettings.Mode.entries) {
                val before = changes
                choose(mode)
                assertEquals(mode, BrowserCarPlaySettings.mode(activity))
                assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
                assertEquals(before + 1, changes)
            }
        }
    }

    @Test fun repeatedSelectionsCancelAndReattachmentPreserveChoice() {
        repeat(30) { choose(BrowserCarPlaySettings.Mode.entries[it % 3]) }
        open()
        compose.onNodeWithTag("carplay-mode-cancel").performClick()
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).isEmpty() }
        assertEquals(30, changes)
        assertEquals(BrowserCarPlaySettings.Mode.USB, BrowserCarPlaySettings.mode(activity))
        compose.runOnIdle { activity.setContentView(TextView(activity)); activity.setContentView(page.view) }
        awaitButton(); awaitMode(BrowserCarPlaySettings.Mode.USB)
        assertEquals(30, changes)
        compose.runOnIdle { page.dispose(); page = create(); activity.setContentView(page.view) }
        awaitButton(); awaitMode(BrowserCarPlaySettings.Mode.USB)
    }

    @Test fun allModeIgnoresTemporaryUsbTransportSelection() {
        choose(BrowserCarPlaySettings.Mode.ALL)
        compose.runOnIdle { page.transportSelected(false) }
        assertEquals(BrowserCarPlaySettings.Mode.ALL, BrowserCarPlaySettings.mode(activity))
        assertTrue(page.draft.allTransports)
        assertTrue(page.draft.wireless)
        assertEquals(1, changes)
    }

    @Test fun invalidEditedNetworkRejectsAllWithoutOverwritingAndReportsBelowMode() {
        compose.runOnIdle {
            page.dispose()
            BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.USB)
            AirPlayPersistence.saveManualHotspotSsid(activity, "Saved hotspot")
            AirPlayPersistence.saveManualHotspotPassphrase(activity, "saved-password")
            AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
            page = create()
            activity.setContentView(page.view)
        }
        awaitButton()
        await { nodes("network-ssid").size == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        open()
        compose.onNodeWithTag(optionTag(BrowserCarPlaySettings.Mode.ALL)).performClick()
        await { nodes("carplay-mode-error").size == 1 }
        assertEquals(BrowserCarPlaySettings.Mode.USB, BrowserCarPlaySettings.mode(activity))
        assertEquals("Saved hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals("saved-password", AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertEquals(0, changes)
        val button = compose.onNodeWithTag(buttonTag).fetchSemanticsNode().boundsInRoot
        val error = compose.onNodeWithTag("carplay-mode-error").fetchSemanticsNode().boundsInRoot
        assertTrue(error.top >= button.bottom)
    }

    @Test fun choosingModeDoesNotEndAnActiveAirPlaySession() {
        TeslaBrowserLink.pauseCarPlayDisplay()
        try {
            assertTrue(TeslaBrowserLink.awaitIdle())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(TeslaBrowserLink.airPlayActive)
            choose(BrowserCarPlaySettings.Mode.USB)
            choose(BrowserCarPlaySettings.Mode.WIRELESS)
            choose(BrowserCarPlaySettings.Mode.ALL)
            assertTrue(TeslaBrowserLink.airPlayActive)
            assertEquals(3, changes)
        } finally {
            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue(TeslaBrowserLink.awaitIdle())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(TeslaBrowserLink.airPlayActive)
        }
    }

    @Test fun buttonAndDialogOptionsHaveAccessibleRolesAndMinimumHeight() {
        val button = compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue(button.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        open()
        for (mode in BrowserCarPlaySettings.Mode.entries) {
            val option = compose.onNodeWithTag(optionTag(mode)).fetchSemanticsNode()
            assertEquals(Role.RadioButton, option.config[SemanticsProperties.Role])
            assertEquals(mode == BrowserCarPlaySettings.mode(activity), option.config[SemanticsProperties.Selected])
            assertTrue(option.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        }
        compose.onNodeWithTag("carplay-mode-cancel").performClick()
        assertEquals(0, changes)
    }

    @Test fun openDialogRetiresWhenDetachedAndRejectsCapturedOption() {
        val initial = BrowserCarPlaySettings.mode(activity)
        open()
        val stale = capturedOption(BrowserCarPlaySettings.Mode.USB)
        compose.runOnIdle { activity.setContentView(TextView(activity)); stale() }
        assertEquals(initial, BrowserCarPlaySettings.mode(activity))
        assertEquals(0, changes)
        // No Compose root exists while the activity shows a native TextView. Check
        // the old session is retired, then reattach and exercise a real new option.
        val getter = A2uiCarPlayModeView::class.java.getDeclaredMethod("getActiveDialog").apply { isAccessible = true }
        assertNull(getter.invoke(control()))
        compose.runOnIdle { stale(); activity.setContentView(page.view) }
        awaitButton(); choose(BrowserCarPlaySettings.Mode.USB)
        assertEquals(1, changes)
    }

    private fun assertHiddenDialogRetires(hideAncestor: Boolean) {
        val initial = BrowserCarPlaySettings.mode(activity)
        val ancestor = FrameLayout(activity)
        if (hideAncestor) compose.runOnIdle {
            activity.setContentView(TextView(activity))
            ancestor.addView(page.view)
            activity.setContentView(ancestor)
        }
        awaitButton(); open()
        val stale = capturedOption(BrowserCarPlaySettings.Mode.USB)
        compose.runOnIdle {
            val target = if (hideAncestor) ancestor else page.view
            target.visibility = View.GONE
            target.visibility = View.VISIBLE
            stale()
        }
        assertEquals(initial, BrowserCarPlaySettings.mode(activity))
        assertEquals(0, changes)
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).isEmpty() }
        awaitButton(); choose(BrowserCarPlaySettings.Mode.USB)
        assertEquals(1, changes)
    }

    @Test fun hiddenPageCannotReplayOldChoice() = assertHiddenDialogRetires(hideAncestor = false)
    @Test fun hiddenAncestorCannotReplayOldChoice() = assertHiddenDialogRetires(hideAncestor = true)

    @Test fun doubleOpenAndCancelRejectStaleChoice() {
        val initial = BrowserCarPlaySettings.mode(activity)
        val openAction = requireNotNull(compose.onNodeWithTag(buttonTag).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        compose.runOnIdle { openAction(); openAction() }
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).size == 1 }
        val stale = capturedOption(BrowserCarPlaySettings.Mode.USB)
        compose.onNodeWithTag("carplay-mode-cancel").performClick()
        compose.runOnIdle { stale() }
        assertEquals(initial, BrowserCarPlaySettings.mode(activity))
        assertEquals(0, changes)
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).isEmpty() }
        choose(BrowserCarPlaySettings.Mode.USB)
        assertEquals(1, changes)
    }

    @Test fun disposeWhileAttachedClosesDialogAndRejectsCapturedOption() {
        val initial = BrowserCarPlaySettings.mode(activity)
        open()
        val stale = capturedOption(BrowserCarPlaySettings.Mode.USB)
        compose.runOnIdle { page.dispose(); stale() }
        assertEquals(initial, BrowserCarPlaySettings.mode(activity))
        assertEquals(0, changes)
        assertEquals(View.GONE, control().view.visibility)
        await { nodes(optionTag(BrowserCarPlaySettings.Mode.ALL)).isEmpty() }
    }

    @Test fun disposedBeforeBootstrapCannotRegisterModeCallbackLater() {
        compose.runOnIdle { page.dispose(); page = create(); page.dispose(); activity.setContentView(page.view) }
        val mode = control()
        compose.runOnIdle { mode.view.createComposition() }
        compose.waitForIdle()
        val updater = A2uiCarPlayModeView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        assertNull(updater.get(mode))
        assertEquals(View.GONE, mode.view.visibility)
        assertFalse(mode.view.isShown)
        assertEquals(0, changes)
    }
}
