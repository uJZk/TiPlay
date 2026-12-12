package com.shilapi.xcertplay

import android.app.Activity
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en")
class A2uiBooleanSettingViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private var controllerReady = false
    private lateinit var setting: A2uiBooleanSettingView
    private var stored = false
    private val writes = mutableListOf<Boolean>()
    private val label get() = activity.getString(R.string.settings_airplay_disable)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controllerReady = true
        setting = A2uiBooleanSettingView(activity, "test", R.string.settings_airplay_disable,
            R.string.settings_airplay_disable_description, { stored }, {
                stored = it
                writes.add(it)
                setting.refresh() // emulate synchronous configurationChanged() re-entry
            })
        activity.setContentView(setting.view)
        awaitView()
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            try {
                if (controllerReady) activity.setContentView(TextView(activity))
            } finally {
                try {
                    if (::setting.isInitialized) setting.dispose()
                } finally {
                    if (::activity.isInitialized) activity.finish()
                    if (controllerReady) controller.pause().stop().destroy()
                }
            }
        }
    }
    // Robolectric pauses the Android looper separately from the Compose test clock.
    // The semantics node is the barrier proving the processor built the surface.
    private fun awaitView(expectedLabel: String = label) = compose.waitUntil(5_000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.onAllNodes(hasText(expectedLabel)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun directA2uiUpdaterChangesDisplayedModelWithoutHostSave() {
        val field = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val updateModel = field.get(setting) as (Boolean) -> Unit
        compose.runOnIdle { updateModel(true) }
        compose.onNodeWithText(label).assertIsOn()
        assertFalse(stored)
        assertTrue(writes.isEmpty())
        compose.runOnIdle { updateModel(false) }
        compose.onNodeWithText(label).assertIsOff()
    }

    @Test fun interleavedRefreshAndRapidClicksUseLatestAndReattach() {
        val action = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            repeat(20) { action() }
            stored = true
            setting.refresh()
            action() // immediately toggle the refreshed value, without recomposition
            stored = true
            setting.refresh()
            activity.setContentView(TextView(activity))
            stored = false
            setting.refresh() // while detached
            activity.setContentView(setting.view)
        }
        awaitView()
        compose.onNodeWithText(label).assertIsOff()
        assertFalse(stored)
        assertEquals(21, writes.size)
        assertEquals(false, writes.last())
    }
    @Test fun newerReentrantRefreshIsNotOverwrittenByClick() {
        var saved = false
        lateinit var controlled: A2uiBooleanSettingView
        controlled = A2uiBooleanSettingView(activity, "reentrant", R.string.settings_carplay_disable,
            R.string.settings_carplay_disable_description, { saved }, {
                saved = !it // an independently refreshed authoritative value
                controlled.refresh()
            })
        compose.runOnIdle { activity.setContentView(controlled.view) }
        val newLabel = activity.getString(R.string.settings_carplay_disable)
        awaitView(newLabel)
        compose.onNodeWithText(newLabel).performClick()
        compose.onNodeWithText(newLabel).assertIsOff()
        assertFalse(saved)
    }

    @Test fun refreshBeforeInitialAttachmentReplaysLatestValue() {
        var saved = false
        val fresh = A2uiBooleanSettingView(activity, "initial", R.string.settings_carplay_disable,
            R.string.settings_carplay_disable_description, { saved }, { saved = it })
        compose.runOnIdle {
            saved = true
            fresh.refresh()
            activity.setContentView(fresh.view)
        }
        val newLabel = activity.getString(R.string.settings_carplay_disable)
        awaitView(newLabel)
        compose.onNodeWithText(newLabel).assertIsOn()
    }

    @Test fun staleClickAfterReattachmentCannotWrite() {
        val oldAction = captureHostToggle()
        compose.runOnIdle {
            activity.setContentView(TextView(activity))
            activity.setContentView(setting.view)
        }
        awaitView()
        compose.runOnIdle { oldAction() }
        assertFalse(stored)
        assertTrue(writes.isEmpty())
        compose.onNodeWithText(label).assertIsOff().performClick()
        assertTrue(stored)
        assertEquals(listOf(true), writes)
    }

    @Test fun terminalDisposeRejectsCapturedClickAndRefresh() {
        val oldAction = captureHostToggle()
        compose.runOnIdle { setting.dispose(); oldAction(); setting.refresh(); setting.dispose() }
        assertFalse(stored)
        assertTrue(writes.isEmpty())
        assertEquals(android.view.View.GONE, setting.view.visibility)
    }

    private fun captureHostToggle(): () -> Unit {
        val token = A2uiBooleanSettingView::class.java.getDeclaredField("activeToken").apply { isAccessible = true }.get(setting)
        val updater = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }.get(setting)
        val toggle = A2uiBooleanSettingView::class.java.getDeclaredMethod("toggle", Any::class.java,
            kotlin.jvm.functions.Function1::class.java, Boolean::class.javaPrimitiveType, android.view.View::class.java)
            .apply { isAccessible = true }
        return { toggle.invoke(setting, token, updater, false, setting.view); Unit }
    }

}
