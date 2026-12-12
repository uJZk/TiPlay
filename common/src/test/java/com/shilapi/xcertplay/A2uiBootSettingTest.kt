package com.shilapi.xcertplay

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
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
class A2uiBootSettingTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var page: BrowserMainSettingsMenu
    private var changes = 0
    private var permissionRequests = 0
    private val label get() = activity.getString(R.string.settings_browser_boot_connect)

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio")) {
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        }
        AirPlayPersistence.saveAutoStartOnBoot(activity, false)
        page = create()
        activity.setContentView(page.view)
        awaitBoot()
    }

    @After fun cleanup() {
        page.dispose()
        activity.finish()
    }

    private fun create(setupOnly: Boolean = false) = BrowserMainSettingsMenu(
        activity, BrowserConnectionDraft.load(activity),
        requestPermissions = { permissionRequests++ }, advanced = {}, about = {},
        settingsChanged = { changes++ }, setupOnly = setupOnly,
    )

    private fun awaitBoot() = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    // Verify that the surface actually consumes its A2UI model independently of persistence.
    private fun bootSurface(): A2uiBooleanSettingView = BrowserMainSettingsMenu::class.java.declaredFields
        .filter { it.type == A2uiBooleanSettingView::class.java }
        .mapNotNull { it.isAccessible = true; it.get(page) as? A2uiBooleanSettingView }
        .single()

    @Test fun a2uiModelControlsDisplayedValueWithoutSaving() {
        val updater = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateModel = updater.get(bootSurface()) as (Boolean) -> Unit
        compose.runOnIdle { updateModel(true) }
        compose.onNodeWithText(label).assertIsOn()
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertEquals(0, changes)
        assertEquals(0, permissionRequests)
        compose.runOnIdle { updateModel(false) }
        compose.onNodeWithText(label).assertIsOff()
    }

    @Test fun bootSwitchHasAccessibleRoleAndMinimumTouchHeight() {
        val node = compose.onNodeWithText(label).fetchSemanticsNode()
        assertEquals(Role.Switch, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
    }

    @Test fun togglePersistsIndependentlyForEveryReceiverCombination() {
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                BrowserCarPlaySettings.setDisabled(activity, carDisabled)
                AirPlayReceiverSettings.setDisabled(activity, airDisabled)
            }
            for (expected in listOf(true, false)) {
                compose.onNodeWithText(label).performClick()
                if (expected) compose.onNodeWithText(label).assertIsOn()
                else compose.onNodeWithText(label).assertIsOff()
                assertEquals(expected, AirPlayPersistence.loadAutoStartOnBoot(activity))
                assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
                assertFalse(DiPlayPreferences.autoConnect(activity))
                assertEquals(0, changes)
                assertEquals(0, permissionRequests)
            }
        }
    }

    @Test fun bootReceiverUsesTheSwitchValueAndRequestsBrowserConnectionOnlyWhenEnabled() {
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        DiPlayPreferences.saveAutoConnect(activity, false)
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(activity.applicationContext) {
            override fun startActivity(intent: Intent) { launches.add(intent) }
        }
        val boot = Intent(Intent.ACTION_BOOT_COMPLETED)
        BootReceiver().onReceive(context, boot)
        assertTrue(launches.isEmpty())

        compose.onNodeWithText(label).performClick()
        BootReceiver().onReceive(context, boot)
        assertEquals(1, launches.size)
        assertEquals(CarPlayHostActivity::class.java.name, launches.single().component!!.className)
        assertTrue(launches.single().getBooleanExtra(BrowserBootConnectionSettings.CONNECT_AFTER_BOOT, false))
        assertTrue(launches.single().flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertFalse(DiPlayPreferences.autoConnect(activity))

        compose.onNodeWithText(label).performClick()
        BootReceiver().onReceive(context, boot)
        assertEquals(1, launches.size)
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertEquals(0, changes)
        assertEquals(0, permissionRequests)
    }

    @Test fun rapidClicksAndExternalRefreshUseLatestValueAcrossReattachmentAndRecreation() {
        val click = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            repeat(21) { click() }
            assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
            AirPlayPersistence.saveAutoStartOnBoot(activity, false)
            page.refresh()
            click() // same frame: toggles the refreshed false, not an older model echo
            assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
            activity.setContentView(TextView(activity))
            AirPlayPersistence.saveAutoStartOnBoot(activity, false)
            page.refresh()
            activity.setContentView(page.view)
        }
        awaitBoot()
        compose.onNodeWithText(label).assertIsOff()
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
        compose.onNodeWithText(label).performClick()
        assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
        compose.runOnIdle {
            page.dispose()
            page = create()
            activity.setContentView(page.view)
        }
        awaitBoot()
        compose.onNodeWithText(label).assertIsOn()
        assertEquals(0, changes)
        assertEquals(0, permissionRequests)
    }

    @Test fun setupOnlyDoesNotShowOrAlterBootSetting() {
        compose.runOnIdle {
            page.dispose()
            AirPlayPersistence.saveAutoStartOnBoot(activity, true)
            page = create(setupOnly = true)
            activity.setContentView(page.view)
        }
        // Wait for the other A2UI surface so absence is not an initialization race.
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("network-source-LOCAL")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasTestTag("network-source-LAN")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(label).assertDoesNotExist()
        assertFalse(descendants(page.view).filterIsInstance<Switch>().any { it.text == label })
        assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertEquals(0, changes)
        assertEquals(0, permissionRequests)
    }

    @Test fun disposeRejectsCapturedOldCallbackWithoutPreventingNewPage() {
        val oldAction = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            page.dispose() // old surface remains attached during this call
            // Compose may reject an action captured from a node after the node is disposed.
            try { oldAction() } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("not currently attached"))
            }
        }
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertEquals(0, changes)
        assertEquals(0, permissionRequests)
        compose.runOnIdle {
            page = create()
            activity.setContentView(page.view)
        }
        awaitBoot()
        compose.onNodeWithText(label).performClick()
        assertTrue(AirPlayPersistence.loadAutoStartOnBoot(activity))
    }
}
