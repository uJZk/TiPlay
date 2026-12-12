package com.shilapi.xcertplay

import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.view.Surface
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.Rule
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.mockito.Mockito.mock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w1000dp-h700dp")
class CarPlaySettingsNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private var activity: DiPlayActivity? = null

    @Before fun setUp() { grantBrowserSettingsReceiverPermission() }

    @After fun tearDown() {
        activity?.finish()
        CarPlayBackgroundSession.clear()
        PendingReconnect.clear()
        context.getSharedPreferences("diplay", 0).edit().clear().commit()
        context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
    }

    @Test fun advancedSettingsKeepSystemBarsVisibleAfterFocusWithOldFullscreenPreferences() {
        AirPlayPersistence.saveHideTopBar(context, true)
        AirPlayPersistence.saveHideBottomBar(context, true)
        val screen = open(SettingsCategory.ADVANCED)
        repeat(2) {
            screen.window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            screen.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            screen.onWindowFocusChanged(true)
            assertEquals(0, screen.window.attributes.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN)
            assertEquals(0, screen.window.decorView.systemUiVisibility and
                (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION))
            screen.onWindowFocusChanged(false)
        }
    }

    @Test fun oldDisplayEntryNowOpensTheConsolidatedAdvancedMenu() {
        val screen = open(SettingsCategory.DISPLAY)
        awaitFrameRate(screen)
        val labels = labels(screen)
        assertFalse(labels.any { it.startsWith(screen.getString(R.string.carplay_night_mode)) })
        assertFalse(labels.any { it.startsWith(screen.getString(R.string.settings_interface_size)) })
        for (id in listOf(R.string.resolution, R.string.carplay_size)) {
            assertFalse("Duplicate host control: ${screen.getString(id)}",
                labels.any { it.startsWith(screen.getString(id)) })
        }
        assertFalse(labels.contains(screen.getString(R.string.settings_overview)))
        assertFalse(labels.contains(screen.getString(R.string.settings_search)))
        compose.onNodeWithText(screen.getString(R.string.frame_rate) + " · 60 fps").assertExists()
        awaitAudio(screen)
        assertEquals(SettingsCategory.ADVANCED, CarPlaySettingsNavigation.category(screen.intent))
    }

    @Test fun connectionPageDoesNotDuplicateMainMenuBrowserOrStartupControls() {
        val screen = open(SettingsCategory.CONNECTION)
        val labels = labels(screen)
        assertFalse(labels.contains(screen.getString(R.string.settings_phone_browser_mode)))
        assertFalse(labels.contains(screen.getString(R.string.connect_when_diplay_opens)))
        assertFalse(labels.any { it.startsWith(screen.getString(R.string.settings_browser_page_address)) })
        assertFalse(labels.contains(screen.getString(R.string.open_connection_setup)))
        assertFalse(labels.contains(screen.getString(R.string.open_after_the_car_starts)))
    }

    @Test fun advancedPageIncludesVideoVehicleAndDiagnosticsWithoutIdentityFields() {
        val screen = open(SettingsCategory.ADVANCED)
        val labels = labels(screen)
        assertFalse(labels.contains(screen.getString(R.string.call_echo_cancellation)))
        assertFalse(labels.contains(screen.getString(R.string.split_screen_areas)))
        assertFalse(labels.contains(screen.getString(R.string.efficient_video)))
        assertFalse(labels.contains(screen.getString(R.string.advanced_audio_channel_mapping)))
        awaitAudio(screen)
        val rightHandDrive = screen.getString(R.string.right_hand_drive)
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(rightHandDrive)).fetchSemanticsNodes().isNotEmpty()
        }
        val diagnostics = screen.getString(R.string.diagnostics)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(diagnostics)).fetchSemanticsNodes().isNotEmpty()
        }
        val report = screen.getString(R.string.settings_view_logs)
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(report)).fetchSemanticsNodes().size == 1
        }
        for (id in listOf(R.string.manufacturer, R.string.model, R.string.oem_label,
            R.string.mfi_certificate_signing_target)) {
            assertFalse(screen.getString(id), labels.contains(screen.getString(id)))
        }
    }

    @Test fun backReturnsDirectlyToTheMainPageWithoutApplyingUnchangedSettings() {
        val screen = open(SettingsCategory.AUDIO)
        awaitBack(screen)
        compose.onNodeWithText(screen.getString(R.string.back)).performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.isFinishing
        }
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(CarPlayHostActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra(CarPlaySettingsNavigation.MAIN, false))

        assertTrue(screen.isFinishing)
    }

    @Test fun aboutBackReturnsToMainThroughTheActualHost() {
        AirPlayPersistence.saveRunMode(context, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        controller.get().scheduleOpenUpdateCheck = {}
        val screen = controller.setup().get().also { activity = it }
        awaitBack(screen)
        compose.onNodeWithText(screen.getString(R.string.back)).performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); screen.isFinishing }
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(CarPlayHostActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra(CarPlaySettingsNavigation.MAIN, false))
    }

    @Test fun advancedVideoChangesNotifyTheHostImmediatelyWithoutLeavingThePage() {
        val screen = open(SettingsCategory.ADVANCED)
        awaitFrameRate(screen)
        val session = mock(CarPlayController::class.java)
        var stops = 0
        var changes = 0
        val listener = BrowserSettingsChanges.listen(context) { changes++ }
        CarPlayBackgroundSession.store(session, mock(AndroidMediaSink::class.java), 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) { stops++ }
        CarPlayBackgroundSession.active = true
        assertEquals(60, AirPlayPersistence.loadFps(context))
        assertTrue(AirPlayPersistence.loadHevcEnabled(context))
        compose.onNodeWithTag("frame-rate-choice").performClick()
        awaitFrameNode("frame-rate-cancel")
        compose.onNodeWithTag("frame-rate-cancel").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60, AirPlayPersistence.loadFps(context))
        assertFalse(PendingReconnect.isPending(session))
        compose.onNodeWithTag("frame-rate-choice").performClick()
        awaitFrameNode("frame-rate-option-30")
        compose.onNodeWithTag("frame-rate-option-30").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            AirPlayPersistence.loadFps(context) == 30
        }
        assertEquals(30, AirPlayPersistence.loadFps(context))
        assertFalse(PendingReconnect.isPending(session))
        assertEquals(1, changes)
        awaitAudio(screen)
        compose.onNodeWithText(screen.getString(R.string.settings_disable_carplay_audio)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(BrowserCarPlayAudioSettings.disabled(context))
        assertEquals(2, changes)
        assertFalse(PendingReconnect.isPending(session))
        assertSame(session, CarPlayBackgroundSession.snapshot()?.controller)
        assertEquals(0, stops)
        assertNull(shadowOf(screen).nextStartedActivity)
        awaitBack(screen)
        compose.onNodeWithText(screen.getString(R.string.back)).performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.isFinishing
        }
        assertTrue(shadowOf(screen).nextStartedActivity.getBooleanExtra(CarPlaySettingsNavigation.MAIN, false))
        assertEquals(2, changes)
        listener.close()
        assertTrue(screen.isFinishing)
    }

    @Test fun searchIndexesAdditionalPagesWithoutReintroducingTheOldOverviewOrResolutionControl() {
        val screen = open(SettingsCategory.DISPLAY)
        @Suppress("UNCHECKED_CAST")
        val results = screen.javaClass.getDeclaredMethod("buildSettingsSearchIndex")
            .apply { isAccessible = true }.invoke(screen) as List<DiPlayActivity.SettingsSearchResult>
        assertFalse(results.any { it.title == screen.getString(R.string.settings_phone_browser_mode) })
        assertFalse(results.any { it.category == SettingsCategory.OVERVIEW })
        assertFalse(results.any { it.title.startsWith(screen.getString(R.string.resolution)) })
        assertEquals(setOf(SettingsCategory.ADVANCED), results.map { it.category }.toSet())
        assertTrue(results.any { it.title == screen.getString(R.string.frame_rate) })
        assertTrue(results.any { it.title == screen.getString(R.string.settings_disable_carplay_audio) })
        assertTrue(results.any { it.title == screen.getString(R.string.save_diagnostic_report) })
    }

    @Test fun homeSettingsButtonOpensTheHostMenu() {
        val screen = Robolectric.buildActivity(DiPlayActivity::class.java).setup().get().also { activity = it }
        descendants(screen.window.decorView).filterIsInstance<Button>()
            .single { it.text == screen.getString(R.string.settings) }.performClick()
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(CarPlayHostActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra(CarPlaySettingsNavigation.MENU, false))
    }

    private fun open(category: SettingsCategory): DiPlayActivity {
        val screen = Robolectric.buildActivity(DiPlayActivity::class.java,
            CarPlaySettingsNavigation.pageIntent(context, category)).setup().get().also { activity = it }
        val label = screen.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        return screen
    }

    private fun awaitAudio(screen: DiPlayActivity) {
        val label = screen.getString(R.string.settings_disable_carplay_audio)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
    }

    private fun awaitBack(screen: DiPlayActivity) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(screen.getString(R.string.back))).fetchSemanticsNodes().size == 1
        }
    }

    private fun awaitFrameRate(screen: DiPlayActivity) = awaitFrameNode("frame-rate-choice")

    private fun awaitFrameNode(tag: String) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runCatching { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }.getOrDefault(false)
        }
    }

    private fun labels(screen: DiPlayActivity) = descendants(screen.window.decorView)
        .filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
