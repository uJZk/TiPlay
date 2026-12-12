package com.shilapi.xcertplay

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en")
class BrowserAdvancedPageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var page: BrowserAdvancedPage
    private var returns = 0
    private var changes = 0
    private var progressShows = 0
    private var onChange: (() -> Unit)? = null
    private val audioLabel get() = activity.getString(R.string.settings_disable_carplay_audio)
    private val rightHandDriveLabel get() = activity.getString(R.string.right_hand_drive)

    @Before fun setup() {
        val controller = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("xcertplay_airplay", "diplay", "tiplay_permission_requests", "tiplay_airplay_receiver", "tiplay_carplay", "tiplay_browser_audio"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        page = create()
        activity.setContentView(page.view)
    }

    @After fun cleanup() {
        AirPlayPersistence.saveDiagnosticLogLevel(activity, DiagnosticLogLevel.STANDARD)
        DiagnosticLogs.resetForTest()
        activity.finish()
    }

    private fun create() = BrowserAdvancedPage(activity,
        changed = { changes++; onChange?.invoke() },
        returnToMain = { returns++ }, showLogs = { progressShows++ })

    private fun awaitAudio() = compose.waitUntil(5_000) {
        compose.onAllNodes(androidx.compose.ui.test.hasText(audioLabel)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun awaitDebug() = compose.waitUntil(5_000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.onAllNodes(androidx.compose.ui.test.hasText(activity.getString(R.string.settings_debug_logging)))
            .fetchSemanticsNodes().size == 1
    }

    private fun awaitBack() = compose.waitUntil(5_000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.onAllNodes(androidx.compose.ui.test.hasText(activity.getString(R.string.back))).fetchSemanticsNodes().size == 1
    }

    private fun awaitRightHandDrive() = compose.waitUntil(5_000) {
        compose.onAllNodes(androidx.compose.ui.test.hasText(rightHandDriveLabel)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun sectionHeadingsRemainAccessibleAndOrderedAfterRefreshAndReattachment() {
        val titles = listOf(R.string.carplay_controls, R.string.settings_airplay_title, R.string.diagnostics)
            .map { activity.getString(it) }
        fun assertHeadings() {
            compose.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                titles.all { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().size == 1 }
            }
            val nodes = titles.map { compose.onNodeWithText(it).fetchSemanticsNode() }
            nodes.forEach { assertTrue(it.config.contains(SemanticsProperties.Heading)) }
            assertTrue(nodes[0].positionInWindow.y < nodes[1].positionInWindow.y)
            assertTrue(nodes[1].positionInWindow.y < nodes[2].positionInWindow.y)
            val content = (page.view as android.widget.ScrollView).getChildAt(0) as android.widget.LinearLayout
            listOf(2, 7, 10).forEach { index ->
                val params = content.getChildAt(index).layoutParams as android.widget.LinearLayout.LayoutParams
                assertEquals((24 * activity.resources.displayMetrics.density).toInt(), params.topMargin)
                assertEquals(0, params.bottomMargin)
            }
        }
        assertHeadings()
        compose.runOnUiThread {
            page.refresh()
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        assertHeadings()
    }

    @Test fun advancedSwitchesReportTheirSavedSettingBelowTheTrigger() {
        val controls = listOf(
            Triple("carplay-settings", R.string.settings_carplay_disable, { BrowserCarPlaySettings.disabled(activity) }),
            Triple("location-settings", R.string.settings_browser_location_disable,
                { com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity) }),
            Triple("carplay-audio-settings", R.string.settings_disable_carplay_audio,
                { BrowserCarPlayAudioSettings.disabled(activity) }),
            Triple("right-hand-drive-settings", R.string.right_hand_drive,
                { AirPlayPersistence.loadRightHandDrive(activity) }),
            Triple("airplay-settings", R.string.settings_airplay_disable,
                { AirPlayReceiverSettings.isDisabled(activity) }),
        )
        controls.forEach { (id, labelResource, read) ->
            val label = activity.getString(labelResource)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            repeat(2) {
                val before = read()
                val expectedText = when (id) {
                    "carplay-settings" -> if (!before) "CarPlay disabled" else "CarPlay enabled"
                    "location-settings" -> if (!before) "Browser location disabled" else "Browser location enabled"
                    "airplay-settings" -> if (!before) "AirPlay disabled" else "AirPlay enabled"
                    else -> "$label · ${activity.getString(if (!before) R.string.enabled_value else R.string.disabled_value)}"
                }
                compose.onNodeWithText(label).performClick()
                compose.waitUntil(5_000) {
                    read() != before && compose.onAllNodes(hasTestTag("$id-feedback") and hasText(expectedText),
                        useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }
                val row = compose.onNodeWithText(label).fetchSemanticsNode()
                val feedback = compose.onNodeWithTag("$id-feedback", useUnmergedTree = true).fetchSemanticsNode()
                assertTrue("$id feedback follows its switch", feedback.positionInWindow.y >=
                    row.positionInWindow.y + row.size.height - 1f)
                assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
                assertEquals(expectedText, feedback.config[SemanticsProperties.Text].single().text)
            }
        }
    }

    @Test fun advancedRapidToggleAndExternalRefreshKeepFeedbackAccurate() {
        awaitRightHandDrive()
        compose.runOnIdle { AirPlayPersistence.saveRightHandDrive(activity, false); page.refresh() }
        val action = requireNotNull(compose.onNodeWithText(rightHandDriveLabel)
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { assertTrue(action()); assertTrue(action()) }
        val feedbackTag = "right-hand-drive-settings-feedback"
        compose.waitUntil(5_000) {
            !AirPlayPersistence.loadRightHandDrive(activity) &&
                compose.onAllNodes(hasTestTag(feedbackTag), useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        assertEquals("$rightHandDriveLabel · ${activity.getString(R.string.disabled_value)}", compose.onNodeWithTag(feedbackTag, useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text)
        compose.runOnIdle { AirPlayPersistence.saveRightHandDrive(activity, true); page.refresh() }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag(feedbackTag), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn()
    }

    @Test fun rightHandDrivePersistsBeforeEachHostNotificationInEveryReceiverMode() {
        awaitRightHandDrive()
        val observed = mutableListOf<Boolean>()
        onChange = { observed += AirPlayPersistence.loadRightHandDrive(activity) }
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                activity.getSharedPreferences("tiplay_carplay", 0).edit().putBoolean("disabled", carDisabled).commit()
                activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", airDisabled).commit()
                AirPlayPersistence.saveRightHandDrive(activity, false)
                page.refresh()
            }
            val before = changes
            compose.onNodeWithText(rightHandDriveLabel).assertIsOff().performClick()
            compose.onNodeWithText(rightHandDriveLabel).assertIsOn().performClick()
            assertEquals(listOf(true, false), observed.takeLast(2))
            assertEquals(before + 2, changes)
            assertFalse(AirPlayPersistence.loadRightHandDrive(activity))
            assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
            assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
        }
        assertEquals(8, observed.size)
    }

    @Test fun rightHandDriveUsesA2uiModelAndLatestHostStateAcrossReattachmentAndRecreation() {
        awaitRightHandDrive()
        val control = BrowserAdvancedPage::class.java.getDeclaredField("rightHandDriveControl")
            .apply { isAccessible = true }.get(page)
        val updaterField = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateModel = updaterField.get(control) as (Boolean) -> Unit
        compose.runOnIdle { updateModel(true) }
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn()
        assertFalse(AirPlayPersistence.loadRightHandDrive(activity))
        assertEquals(0, changes)
        compose.runOnIdle {
            page.refresh()
            activity.setContentView(TextView(activity))
            AirPlayPersistence.saveRightHandDrive(activity, true)
            page.refresh()
            activity.setContentView(page.view)
        }
        awaitRightHandDrive()
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn()
        assertEquals(0, changes)
        compose.runOnIdle {
            page = create()
            activity.setContentView(page.view)
        }
        awaitRightHandDrive()
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn().performClick()
        assertFalse(AirPlayPersistence.loadRightHandDrive(activity))
        assertEquals(1, changes)
    }

    @Test fun rapidRightHandDriveActionsEachPersistBeforeNotifying() {
        awaitRightHandDrive()
        val observed = mutableListOf<Boolean>()
        onChange = { observed += AirPlayPersistence.loadRightHandDrive(activity) }
        val action = requireNotNull(compose.onNodeWithText(rightHandDriveLabel)
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(21) { action() } }
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn()
        assertTrue(AirPlayPersistence.loadRightHandDrive(activity))
        assertEquals(List(21) { it % 2 == 0 }, observed)
        assertEquals(21, changes)
        compose.runOnIdle {
            AirPlayPersistence.saveRightHandDrive(activity, false)
            page.refresh()
            action()
        }
        compose.onNodeWithText(rightHandDriveLabel).assertIsOn()
        assertTrue(AirPlayPersistence.loadRightHandDrive(activity))
        assertEquals(22, changes)
        assertTrue(observed.last())
    }

    @Test fun advancedSettingsApplyImmediatelyAndReturnNeverAppliesAgain() {
        awaitAudio()
        compose.onNodeWithText(audioLabel).assertIsOff().performClick()
        assertTrue(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(1, changes)
        assertEquals(0, returns)
        awaitBack()
        compose.onNodeWithText(activity.getString(R.string.back)).performClick()
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            returns == 1
        }
        assertEquals(1, returns)
        assertEquals(1, changes)
        compose.onNodeWithText(audioLabel).assertIsOn().performClick()
        assertEquals(2, changes)
        assertFalse(BrowserCarPlayAudioSettings.disabled(activity))
    }

    @Test fun recreationReadsAlreadyAppliedConfigurationWithoutPendingState() {
        awaitAudio()
        compose.onNodeWithText(audioLabel).performClick()
        val saved = BrowserCarPlayAudioSettings.disabled(activity)
        page = create()
        activity.setContentView(page.view)
        awaitAudio()
        assertTrue(saved)
        compose.onNodeWithText(audioLabel).assertIsOn()
        awaitBack()
        compose.onNodeWithText(activity.getString(R.string.back)).assertExists()
        assertEquals(1, changes)
    }

    @Test fun audioSwitchReflectsActualA2uiModelWithoutSaving() {
        awaitAudio()
        val control = BrowserAdvancedPage::class.java.getDeclaredField("audioControl").apply { isAccessible = true }.get(page)
        val updaterField = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateModel = updaterField.get(control) as (Boolean) -> Unit
        compose.runOnIdle { updateModel(true) }
        compose.onNodeWithText(audioLabel).assertIsOn()
        assertFalse(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(0, changes)
    }

    @Test fun staleAudioActionCannotSaveAfterDetachOrReattachment() {
        awaitAudio()
        // Exercise the actual host binding: Compose may reject a captured semantics
        // action before dispatch when its original node has been detached.
        val control = BrowserAdvancedPage::class.java.getDeclaredField("audioControl")
            .apply { isAccessible = true }.get(page) as A2uiBooleanSettingView
        val tokenField = A2uiBooleanSettingView::class.java.getDeclaredField("activeToken").apply { isAccessible = true }
        val updaterField = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        val oldToken = requireNotNull(tokenField.get(control))
        val oldUpdater = requireNotNull(updaterField.get(control))
        val toggle = A2uiBooleanSettingView::class.java.getDeclaredMethod("toggle", Any::class.java,
            kotlin.jvm.functions.Function1::class.java, Boolean::class.javaPrimitiveType, android.view.View::class.java)
            .apply { isAccessible = true }
        val oldAction = { toggle.invoke(control, oldToken, oldUpdater, false, control.view); Unit }
        compose.runOnIdle {
            activity.setContentView(TextView(activity))
            oldAction()
        }
        assertFalse(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(0, changes)
        compose.runOnIdle { activity.setContentView(page.view) }
        awaitAudio()
        assertNotSame(oldToken, requireNotNull(tokenField.get(control)))
        assertNotNull(updaterField.get(control))
        compose.runOnIdle { oldAction() }
        assertFalse(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(0, changes)
        compose.onNodeWithText(audioLabel).assertIsOff().performClick()
        assertTrue(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(1, changes)
    }

    @Test fun audioSwitchKeepsReceiversIndependentAndAppliesEachUserAction() {
        awaitAudio()
        assertEquals(Role.Switch, compose.onNodeWithText(audioLabel).fetchSemanticsNode().config[SemanticsProperties.Role])
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                activity.getSharedPreferences("tiplay_carplay", 0).edit().putBoolean("disabled", carDisabled).commit()
                activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", airDisabled).commit()
                BrowserCarPlayAudioSettings.saveDisabled(activity, false)
                page.refresh()
            }
            val before = changes
            compose.onNodeWithText(audioLabel).assertIsOff().performClick()
            compose.onNodeWithText(audioLabel).assertIsOn()
            assertTrue(BrowserCarPlayAudioSettings.disabled(activity))
            assertEquals(before + 1, changes)
            assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
            assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
        }
    }

    @Test fun audioSwitchSavesAndUpdatesBluetoothBeforeNotifyingHost() {
        val preferences = activity.getSharedPreferences("tiplay_car_bluetooth", 0)
        val oldAddress = preferences.getString("address", null)
        val oldName = preferences.getString("name", null)
        val owner = Any()
        val observed = mutableListOf<Pair<Boolean, CarBluetoothConnection.Attempt>>()
        try {
            preferences.edit().putString("address", "02:00:00:00:00:01").putString("name", "Car").commit()
            BrowserCarPlayAudioSettings.saveDisabled(activity, false)
            CarBluetoothConnection.sessionActive(activity, owner)
            CarBluetoothConnection.selectionChanged(activity, forceRetry = true)
            assertEquals(CarBluetoothConnection.Attempt.UNSUPPORTED, CarBluetoothConnection.attempt)
            onChange = { observed += BrowserCarPlayAudioSettings.disabled(activity) to CarBluetoothConnection.attempt }
            awaitAudio()
            compose.onNodeWithText(audioLabel).assertIsOff().performClick()
            compose.onNodeWithText(audioLabel).assertIsOn().performClick()
            assertEquals(listOf(true to CarBluetoothConnection.Attempt.NONE,
                false to CarBluetoothConnection.Attempt.UNSUPPORTED), observed)
            assertEquals(2, changes)
        } finally {
            onChange = null
            CarBluetoothConnection.sessionEnded(activity, owner)
            preferences.edit().putString("address", oldAddress).putString("name", oldName).commit()
        }
    }

    @Test fun audioRapidClicksAndExternalRefreshSurviveReattachment() {
        awaitAudio()
        val action = requireNotNull(compose.onNodeWithText(audioLabel).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(21) { action() } }
        compose.onNodeWithText(audioLabel).assertIsOn()
        assertTrue(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(21, changes)
        compose.runOnIdle {
            BrowserCarPlayAudioSettings.saveDisabled(activity, false)
            page.refresh()
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        awaitAudio()
        compose.onNodeWithText(audioLabel).assertIsOff()
        assertEquals(21, changes)
        compose.onNodeWithText(audioLabel).performClick()
        assertTrue(BrowserCarPlayAudioSettings.disabled(activity))
        assertEquals(22, changes)
    }

    @Test fun browserVideoHasNoManualCodecToggle() {
        assertFalse(views(page.view).filterIsInstance<TextView>().any {
            it.text.toString().contains("HEVC")
        })
    }

    @Test fun locationOptOutStillAppliesWithoutAPermissionChecklist() {
        val label = activity.getString(R.string.settings_browser_location_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOff().performClick()
        assertTrue(com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity))
        assertEquals(1, changes)
        compose.onNodeWithText(label).assertIsOn().performClick()
        assertFalse(com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity))
        assertEquals(2, changes)
    }

    @Test fun locationTogglePreservesBothReceiversAndRequestsOneApplyInAllModes() {
        val label = activity.getString(R.string.settings_browser_location_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            activity.getSharedPreferences("tiplay_carplay", 0).edit().putBoolean("disabled", carDisabled).commit()
            activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", airDisabled).commit()
            com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, false)
            page.refresh()
            val before = changes
            compose.onNodeWithText(label).assertIsOff().performClick()
            assertTrue(com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity))
            assertEquals(before + 1, changes)
            assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
            assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
        }
    }

    @Test fun locationRapidClicksAndRefreshKeepLatestSetting() {
        val label = activity.getString(R.string.settings_browser_location_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        val action = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(20) { action() } }
        compose.onNodeWithText(label).assertIsOff()
        assertFalse(com.shilapi.xcertplay.location.BrowserLocationSettings.disabled(activity))
        assertEquals(20, changes)
        compose.runOnIdle {
            com.shilapi.xcertplay.location.BrowserLocationSettings.setDisabled(activity, true)
            page.refresh()
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOn()
        assertEquals(20, changes) // Refresh never repeats reconnect or writes settings.
    }

    @Test fun disablingAirPlayIsDefaultOffPersistsAndDoesNotRequireCarPlayReconnect() {
        val label = activity.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOff().performClick()
        assertTrue(AirPlayReceiverSettings.isDisabled(activity))
        assertEquals(0, changes)
        AirPlayReceiverSettings.setDisabled(activity, false)
        page.refresh()
        compose.onNodeWithText(label).assertIsOff()
        AirPlayReceiverSettings.setDisabled(activity, true)
        page.refresh()
        compose.onNodeWithText(label).assertIsOn()
        page = create()
        activity.setContentView(page.view)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOn().performClick()
        assertFalse(AirPlayReceiverSettings.isDisabled(activity))
    }

    @Test fun twoRapidAirPlaySwitchActionsApplyBothUserChoices() {
        val label = activity.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOff()
        val action = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(20) { action() } }
        compose.onNodeWithText(label).assertIsOff()
        assertFalse(AirPlayReceiverSettings.isDisabled(activity))
        compose.runOnIdle { repeat(21) { action() } }
        compose.onNodeWithText(label).assertIsOn()
        assertTrue(AirPlayReceiverSettings.isDisabled(activity))
        assertEquals(0, changes)
    }

    @Test fun rapidExternalRefreshKeepsLatestValueAcrossReattachment() {
        val label = activity.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            repeat(20) {
                AirPlayReceiverSettings.setDisabled(activity, it % 2 == 0)
                page.refresh()
            }
            AirPlayReceiverSettings.setDisabled(activity, true)
            page.refresh()
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOn()
        assertTrue(AirPlayReceiverSettings.isDisabled(activity))
        assertEquals(0, changes)
    }

    @Test fun airPlaySwitchKeepsItsValueAcrossDetachAndReattach() {
        val label = activity.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).performClick()
        assertTrue(AirPlayReceiverSettings.isDisabled(activity))
        compose.runOnIdle {
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOn().performClick()
        assertFalse(AirPlayReceiverSettings.isDisabled(activity))
        assertEquals(0, changes)
    }

    @Test fun carPlaySwitchKeepsAirPlayIndependentInAllFourCombinations() {
        val carLabel = activity.getString(R.string.settings_carplay_disable)
        val airLabel = activity.getString(R.string.settings_airplay_disable)
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(carLabel)).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(androidx.compose.ui.test.hasText(airLabel)).fetchSemanticsNodes().isNotEmpty()
        }
        var broadcasts = 0
        val subscription = BrowserSettingsChanges.listen(activity) { broadcasts++ }
        try {
            for (airDisabled in listOf(false, true)) for (carDisabled in listOf(false, true)) {
                AirPlayReceiverSettings.setDisabled(activity, airDisabled)
                BrowserCarPlaySettings.setDisabled(activity, carDisabled)
                page.refresh()
                if (carDisabled) compose.onNodeWithText(carLabel).assertIsOn()
                else compose.onNodeWithText(carLabel).assertIsOff()
                if (airDisabled) compose.onNodeWithText(airLabel).assertIsOn()
                else compose.onNodeWithText(airLabel).assertIsOff()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                broadcasts = 0
                compose.onNodeWithText(carLabel).performClick()
                assertEquals(!carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals(1, broadcasts)
                assertEquals(0, changes)
            }
        } finally { subscription.close() }
    }

    @Test fun carPlayRapidSwitchPreservesActiveAirPlayAndEveryBroadcast() {
        val carLabel = activity.getString(R.string.settings_carplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(carLabel)).fetchSemanticsNodes().isNotEmpty() }
        var broadcasts = 0
        val subscription = BrowserSettingsChanges.listen(activity) { broadcasts++ }
        TeslaBrowserLink.pauseCarPlayDisplay()
        try {
            assertTrue(TeslaBrowserLink.airPlayActive)
            val action = requireNotNull(compose.onNodeWithText(carLabel).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnIdle { repeat(20) { action() } }
            compose.onNodeWithText(carLabel).assertIsOff()
            assertFalse(BrowserCarPlaySettings.disabled(activity))
            assertTrue(TeslaBrowserLink.airPlayActive)
            assertEquals(20, broadcasts)
            compose.runOnIdle { repeat(21) { action() } }
            compose.onNodeWithText(carLabel).assertIsOn()
            assertTrue(BrowserCarPlaySettings.disabled(activity))
            assertTrue(TeslaBrowserLink.airPlayActive)
            assertEquals(41, broadcasts)
        } finally {
            subscription.close()
            TeslaBrowserLink.resumeCarPlayDisplay()
            assertTrue("AirPlay cleanup must reach the link worker", TeslaBrowserLink.awaitIdle())
        }
    }

    @Test fun bothA2uiSwitchesHaveAccessibleRolesAndMinimumTouchHeight() {
        for (id in listOf(R.string.settings_airplay_disable, R.string.settings_carplay_disable,
            R.string.settings_browser_location_disable, R.string.right_hand_drive)) {
            val label = activity.getString(id)
            compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
            val node = compose.onNodeWithText(label).fetchSemanticsNode()
            assertEquals(androidx.compose.ui.semantics.Role.Switch,
                node.config[androidx.compose.ui.semantics.SemanticsProperties.Role])
            assertTrue("$label height=${node.size.height}",
                node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        }
    }

    @Test fun carPlayExternalChangesRefreshAndSurviveReattachment() {
        val label = activity.getString(R.string.settings_carplay_disable)
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            repeat(20) {
                BrowserCarPlaySettings.setDisabled(activity, it % 2 == 0)
                page.refresh()
            }
            BrowserCarPlaySettings.setDisabled(activity, true)
            page.refresh()
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsOn()
        assertTrue(BrowserCarPlaySettings.disabled(activity))
        assertEquals(0, changes)
    }

    @Test fun resetAirPlayTrustButtonClearsRememberedDevicesWithoutReconnect() {
        val store = AirPlayDeviceTrustStore(activity)
        val fingerprint = "a".repeat(64)
        store.remember(fingerprint)
        assertTrue(store.contains(fingerprint))
        val label = activity.getString(R.string.settings_forget_airplay_devices)
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            !store.contains(fingerprint)
        }
        assertFalse(store.contains(fingerprint))
        assertEquals(0, changes)
    }

    @Test fun debugDescriptionIsVisibleInTheSwitchAccessibilityTreeBeforeEnabling() {
        val description = activity.getString(R.string.settings_debug_mode_description)
        awaitDebug()
        val switch = compose.onNodeWithText(activity.getString(R.string.settings_debug_logging), useUnmergedTree = true)
        val notice = compose.onNodeWithText(description, useUnmergedTree = true)
        assertEquals(1, compose.onAllNodes(androidx.compose.ui.test.hasText(description), useUnmergedTree = true)
            .fetchSemanticsNodes().size)
        assertTrue(notice.fetchSemanticsNode().boundsInWindow.top >= switch.fetchSemanticsNode().boundsInWindow.bottom)
        val accessibleSwitch = compose.onNodeWithText(activity.getString(R.string.settings_debug_logging)).fetchSemanticsNode()
        assertEquals(Role.Switch, accessibleSwitch.config[SemanticsProperties.Role])
        assertTrue(accessibleSwitch.config[SemanticsProperties.Text].any { it.text == description })
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertEquals(0, progressShows)
    }

    @Test @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun debugDescriptionWrapsAtTwoTimesFontInRtl() {
        val resources = activity.resources
        val original = android.content.res.Configuration(resources.configuration)
        @Suppress("DEPRECATION")
        resources.updateConfiguration(android.content.res.Configuration(original).apply { fontScale = 2f }, resources.displayMetrics)
        try {
            activity.setContentView(TextView(activity))
            page = create()
            activity.setContentView(page.view)
            awaitDebug()
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            val notice = compose.onNodeWithText(activity.getString(R.string.settings_debug_mode_description), useUnmergedTree = true)
            val node = notice.fetchSemanticsNode()
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) == true)
            val layout = results.single()
            assertTrue(kotlin.math.abs(layout.layoutInput.density.fontScale - 2f) < 0.01f)
            assertFalse("notice width overflow: size=${layout.size} constraints=${layout.layoutInput.constraints} " +
                "lines=${layout.lineCount} horizontalBounds=${(0 until layout.lineCount).map { layout.getLineLeft(it) to layout.getLineRight(it) }}", layout.didOverflowWidth)
            assertFalse("notice height overflow: size=${layout.size} constraints=${layout.layoutInput.constraints} " +
                "lines=${layout.lineCount}", layout.didOverflowHeight)
            assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, true))
            assertTrue((0 until layout.lineCount).none { layout.isLineEllipsized(it) })
            val headings = listOf(R.string.carplay_controls, R.string.settings_airplay_title, R.string.diagnostics)
                .map { activity.getString(it) }
            compose.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                headings.all { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().size == 1 }
            }
            headings.forEach { title ->
                val heading = compose.onNodeWithText(title).fetchSemanticsNode()
                assertTrue(heading.config.contains(SemanticsProperties.Heading))
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                assertTrue(heading.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
                val text = layouts.single()
                assertTrue(kotlin.math.abs(text.layoutInput.density.fontScale - 2f) < 0.01f)
                assertFalse("heading width overflow: $title", text.didOverflowWidth)
                assertFalse("heading height overflow: $title", text.didOverflowHeight)
                assertTrue("heading ellipsized: $title", (0 until text.lineCount).none { text.isLineEllipsized(it) })
            }
            assertEquals(Role.Switch, compose.onNodeWithText(activity.getString(R.string.settings_debug_logging))
                .fetchSemanticsNode().config[SemanticsProperties.Role])
            assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        } finally {
            @Suppress("DEPRECATION")
            resources.updateConfiguration(original, resources.displayMetrics)
        }
    }

    @Test fun debugSwitchAndViewLogsAreSeparateAndApplyWithoutReconnect() {
        val label = activity.getString(R.string.settings_debug_logging)
        awaitDebug()
        compose.onNodeWithText(label).assertIsOff()
        clickReport()
        assertEquals(1, progressShows)
        assertEquals(DiagnosticLogLevel.STANDARD, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        compose.onNodeWithText(label).performClick()
        assertEquals(DiagnosticLogLevel.DEBUG, AirPlayPersistence.loadDiagnosticLogLevel(activity))
        assertEquals(1, progressShows)
        assertFalse(DiagnosticLogDialog.claimRestartPrompt())
        assertEquals(0, changes)
        page = create()
        activity.setContentView(page.view)
        awaitDebug()
        compose.onNodeWithText(label).assertIsOn()
        clickReport()
        assertEquals(2, progressShows)
        assertEquals(1, compose.onAllNodes(androidx.compose.ui.test.hasText(
            activity.getString(R.string.settings_view_logs))).fetchSemanticsNodes().size)
    }

    @Test fun productAdvancedHasOnlyRequestedDescriptionsAndOneReportAction() {
        val labels = views(page.view).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        awaitRightHandDrive()
        assertEquals(1, compose.onAllNodes(androidx.compose.ui.test.hasText(
            activity.getString(R.string.place_carplay_s_controls_closer_to_the_driver)))
            .fetchSemanticsNodes().size)
        for (id in listOf(R.string.settings_browser_next_connection_hint, R.string.settings_browser_advanced_summary,
            R.string.choose_save_location, R.string.wireless_connection_help, R.string.choose_image))
            assertFalse(labels.contains(activity.getString(id)))
        assertFalse(labels.any { it.startsWith(activity.getString(R.string.settings_permission_microphone) + " ") })
        clickReport()
        assertEquals(1, progressShows)
    }

    @Test fun advancedSettingsNeverRenderADuplicatePermissionChecklist() {
        page.refresh()
        val labels = views(page.view).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertFalse(labels.contains(activity.getString(R.string.settings_permission_group)))
        for (id in listOf(R.string.nearby_devices, R.string.settings_permission_location,
            R.string.settings_permission_microphone, R.string.settings_permission_notifications))
            assertFalse(labels.any { it.startsWith(activity.getString(id) + " ") })
    }

    @Test fun aboutStartsWithReturnAndDescribesThePhoneAndBrowserProduct() {
        val root = BrowserAboutPage.build(activity, "0.2.13") { }
        activity.setContentView(root)
        val description = activity.getString(R.string.settings_phone_about_description)
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(description)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(activity.getString(R.string.back))).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(activity.getString(R.string.back)).assertExists()
        compose.onNodeWithText("0.2.13").assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_phone_about_tagline)).assertExists()
        assertTrue(description.contains("Android phone"))
        assertTrue(description.contains("car browser"))
        assertTrue(description.contains("CarPlay"))
        assertTrue(description.contains("AirPlay"))
        assertTrue(description.contains("experimental accessory identity"))
        assertTrue(description.contains("not Apple-certified"))
        compose.onNodeWithText(activity.getString(R.string.an_independent_carplay_receiver_for_android_head_units_wir))
            .assertDoesNotExist()
        compose.onNodeWithText(activity.getString(R.string.about_public_preview_prefix), substring = true)
            .assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun phoneAboutDescribesBothFeaturesInChinese() {
        val root = BrowserAboutPage.build(activity, "0.2.13") { }
        activity.setContentView(root)
        val description = activity.getString(R.string.settings_phone_about_description)
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(description)).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(description.contains("安卓手机"))
        assertTrue(description.contains("车载浏览器"))
        assertTrue(description.contains("CarPlay"))
        assertTrue(description.contains("AirPlay"))
        assertTrue(description.contains("实验性配件身份"))
        assertTrue(description.contains("未经 Apple 认证"))
    }

    private fun clickReport() {
        val label = activity.getString(R.string.settings_view_logs)
        val previous = progressShows
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            progressShows > previous
        }
    }

    private fun button(id: Int) = views(page.view).filterIsInstance<Button>().single { it.text == activity.getString(id) }
    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
    }
}
