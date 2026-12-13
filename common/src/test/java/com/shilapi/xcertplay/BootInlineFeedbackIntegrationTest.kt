package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiDataPath
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real local A2UI model and phone page, with Robolectric windows and synthetic boolean settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BootInlineFeedbackIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private val prefs get() = activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
    private val key = "auto_start_on_boot"
    private var existed = false
    private var prior = false
    private lateinit var priorMode: CarPlayRunMode
    private var page: BrowserMainSettingsMenu? = null
    private var direct: A2uiBooleanSettingView? = null
    private val bootLabel get() = activity.getString(R.string.settings_browser_boot_connect)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        priorMode = AirPlayPersistence.loadRunMode(activity)
        existed = prefs.contains(key)
        if (existed) prior = prefs.getBoolean(key, false)
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        AirPlayPersistence.saveAutoStartOnBoot(activity, false)
        compose.runOnUiThread { controller.windowFocusChanged(true) }
    }

    @After fun cleanup() {
        try {
            compose.runOnUiThread {
                page?.dispose()
                direct?.dispose()
                if (!activity.isDestroyed) controller.pause().stop().destroy()
            }
        } finally {
            val edit = prefs.edit()
            if (existed) edit.putBoolean(key, prior) else edit.remove(key)
            edit.commit()
            AirPlayPersistence.saveRunMode(activity, priorMode)
        }
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(8_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }
    private fun countTag(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun switch(label: String = bootLabel) = compose.onNodeWithText(label)
    private fun feedback(id: String) = compose.onNodeWithTag("$id-feedback", useUnmergedTree = true)
    private fun attachPage() {
        val created = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        page = created
        compose.runOnUiThread { activity.setContentView(created.view); controller.windowFocusChanged(true) }
        await("boot switch is ready") { activity.window.decorView.hasWindowFocus() &&
            compose.onAllNodes(hasText(bootLabel)).fetchSemanticsNodes().size == 1 }
        val field = BrowserMainSettingsMenu::class.java.getDeclaredField("bootControl").apply { isAccessible = true }
        val host = (field.get(created) as A2uiBooleanSettingView).view
        val scroll = created.view as ScrollView
        await("boot row laid out") { host.isAttachedToWindow && host.width > 0 && host.height > 0 }
        compose.runOnUiThread {
            val rect = Rect(0, 0, host.width, host.height)
            scroll.offsetDescendantRectToMyCoords(host, rect)
            scroll.scrollTo(0, (rect.top - scroll.height / 3).coerceAtLeast(0))
        }
        switch().assertIsDisplayed()
    }
    private fun attachDirect(control: A2uiBooleanSettingView, label: String = bootLabel) {
        direct = control
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("direct switch ready") { activity.window.decorView.hasWindowFocus() &&
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
    }
    private fun assertFeedback(id: String, label: String, expected: Int) {
        await("feedback visible in semantics") { countTag("$id-feedback") == 1 }
        val row = switch(label).fetchSemanticsNode()
        val result = feedback(id).fetchSemanticsNode()
        assertTrue("feedback follows the triggering switch", result.positionInWindow.y >=
            row.positionInWindow.y + row.size.height - 1f)
        assertEquals(LiveRegionMode.Polite, result.config[SemanticsProperties.LiveRegion])
        val state = activity.getString(expected)
        assertEquals(if (id == "browser-start-on-boot") "$label · $state" else state,
            result.config[SemanticsProperties.Text].single().text)
    }

    @Test fun phoneSwitchPersistsBothValuesAndShowsFeedbackUnderItsRow() {
        attachPage()
        switch().assertIsOff()
        assertEquals(0, countTag("browser-start-on-boot-feedback"))
        switch().performClick()
        await("enabled persisted") { AirPlayPersistence.loadAutoStartOnBoot(activity) && countTag("browser-start-on-boot-feedback") == 1 }
        switch().assertIsOn()
        assertFeedback("browser-start-on-boot", bootLabel, R.string.enabled_value)
        switch().performClick()
        await("disabled persisted") { !AirPlayPersistence.loadAutoStartOnBoot(activity) &&
            countTag("browser-start-on-boot-feedback") == 1 &&
            feedback("browser-start-on-boot").fetchSemanticsNode().config[SemanticsProperties.Text].single().text ==
                "$bootLabel · ${activity.getString(R.string.disabled_value)}" }
        switch().assertIsOff()
        assertFeedback("browser-start-on-boot", bootLabel, R.string.disabled_value)
        compose.onNodeWithTag("browser-start-on-boot-feedback-dismiss", useUnmergedTree = true).performClick()
        await("feedback can be dismissed") { countTag("browser-start-on-boot-feedback") == 0 }
        switch().assertIsOff()
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
    }

    /** Observe the actual SDK data model so merely enqueueing the old echo cannot satisfy the test. */
    private fun modelValue(processor: Processor): Any? = runCatching {
        val surface = processor.activeSurfaces.value.single()
        val model = surface.javaClass.getMethod("getDataModel").invoke(surface)
        model.javaClass.getMethod("get", A2uiDataPath::class.java).invoke(model, A2uiDataPath("/selected"))
    }.getOrNull()

    @Test fun realSdkRapidDoubleClickKeepsLastPreferenceAndFeedback() {
        val writes = mutableListOf<Boolean>()
        val control = A2uiBooleanSettingView(activity, "inline-boot", R.string.settings_browser_boot_connect,
            description = null,
            read = { AirPlayPersistence.loadAutoStartOnBoot(activity) },
            save = { value ->
                AirPlayPersistence.saveAutoStartOnBoot(activity, value)
                writes.add(AirPlayPersistence.loadAutoStartOnBoot(activity))
            }, showChangeFeedback = true)
        attachDirect(control)
        switch().assertIsOff()
        val action = requireNotNull(switch().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread {
            assertTrue(action()); assertTrue(action())
            assertEquals(listOf(true, false), writes)
        }
        await("last change persisted and feedback available") {
            !AirPlayPersistence.loadAutoStartOnBoot(activity) && countTag("inline-boot-feedback") == 1
        }
        switch().assertIsOff()
        assertEquals(listOf(true, false), writes)
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertFeedback("inline-boot", bootLabel, R.string.disabled_value)
    }

    @Test fun observedSdkEchoRetiresFeedbackThatContradictsDisplayedValue() {
        val writes = mutableListOf<Boolean>()
        val processor = AtomicReference<Processor>()
        val control = A2uiBooleanSettingView(activity, "inline-boot", R.string.settings_browser_boot_connect,
            description = null,
            read = { AirPlayPersistence.loadAutoStartOnBoot(activity) },
            save = { value ->
                AirPlayPersistence.saveAutoStartOnBoot(activity, value)
                writes.add(AirPlayPersistence.loadAutoStartOnBoot(activity))
            }, processorFactory = { catalog -> A2uiMessageProcessor(catalogs = listOf(catalog)).also(processor::set) },
            showChangeFeedback = true)
        attachDirect(control)
        val action = requireNotNull(switch().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread { assertTrue(action()); assertTrue(action()) }
        await("latest user choice and SDK model settle") {
            writes == listOf(true, false) && modelValue(requireNotNull(processor.get())) == false &&
                countTag("inline-boot-feedback") == 1
        }
        switch().assertIsOff()
        assertFeedback("inline-boot", bootLabel, R.string.disabled_value)
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(activity))

        // This old echo is deliberately injected; it is not evidence that the SDK emits it naturally.
        compose.runOnUiThread {
            requireNotNull(processor.get()).processMessage(A2uiUpdateDataModelMessage("inline-boot", "/selected", true))
        }
        await("the SDK model receives the old value and contradictory feedback retires") {
            modelValue(requireNotNull(processor.get())) == true && countTag("inline-boot-feedback") == 0
        }
        switch().assertIsOn()
        assertFalse("a model echo must not change the real preference", AirPlayPersistence.loadAutoStartOnBoot(activity))
        assertEquals(listOf(true, false), writes)
    }

    @Test fun reentrantRefreshDoesNotAnnounceARejectedValue() {
        var stored = false
        lateinit var control: A2uiBooleanSettingView
        control = A2uiBooleanSettingView(activity, "inline-boot", R.string.settings_browser_boot_connect,
            description = null, read = { stored }, save = { requested -> stored = !requested; control.refresh() },
            showChangeFeedback = true)
        attachDirect(control)
        switch().performClick()
        switch().assertIsOff()
        assertFalse(stored)
        assertEquals(0, countTag("inline-boot-feedback"))
    }

    @Test fun externalRefreshClearsOldFeedbackAndKeepsTheSwitchUsable() {
        var stored = false
        var writes = 0
        val control = A2uiBooleanSettingView(activity, "inline-boot", R.string.settings_browser_boot_connect,
            description = null, read = { stored }, save = { stored = it; writes++ },
            showChangeFeedback = true)
        attachDirect(control)
        switch().performClick()
        await("first change is displayed") { stored && countTag("inline-boot-feedback") == 1 }
        compose.runOnUiThread { stored = false; control.refresh() }
        await("refresh retires the old result") { countTag("inline-boot-feedback") == 0 }
        switch().assertIsOff()
        assertEquals(1, writes)
        switch().performClick()
        await("new change works after refresh") { stored && countTag("inline-boot-feedback") == 1 }
        assertEquals(2, writes)
        assertFeedback("inline-boot", bootLabel, R.string.enabled_value)
    }

    @Test fun otherBooleanControlsKeepOriginalNoFeedbackBehavior() {
        var stored = false
        val label = activity.getString(R.string.settings_airplay_disable)
        val control = A2uiBooleanSettingView(activity, "ordinary-boolean", R.string.settings_airplay_disable,
            description = null, read = { stored }, save = { stored = it })
        attachDirect(control, label)
        switch(label).assertIsOff().performClick()
        await("ordinary control persisted") { stored }
        switch(label).assertIsOn()
        assertEquals(0, countTag("ordinary-boolean-feedback"))
    }
}
