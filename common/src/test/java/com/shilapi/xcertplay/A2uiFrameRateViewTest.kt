package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiFrameRateViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: org.robolectric.android.controller.ActivityController<ComponentActivity>
    private lateinit var page: BrowserAdvancedPage
    private val observed = mutableListOf<Int>()
    private val title get() = activity.getString(R.string.frame_rate)
    private val rates = (AirPlayDisplaySettings.MIN_FPS..AirPlayDisplaySettings.MAX_FPS
        step AirPlayDisplaySettings.FPS_STEP).toList()

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver", "tiplay_browser_audio"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        AirPlayPersistence.saveFps(activity, rates.first())
        page = create()
        activity.setContentView(page.view)
        awaitButton()
    }

    @After fun cleanup() { controller.pause().stop().destroy() }
    private fun create() = BrowserAdvancedPage(activity,
        changed = { observed += AirPlayPersistence.loadFps(activity) }, returnToMain = {}, showLogs = {})
    private fun control() = ReflectionHelpers.getField<A2uiFrameRateView>(page, "frameRateControl")
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        runCatching(condition).getOrDefault(false)
    }
    private fun awaitButton() = await { compose.onAllNodes(hasTestTag("frame-rate-choice")).fetchSemanticsNodes().size == 1 }
    private fun awaitRate(rate: Int) = await { compose.onAllNodes(hasText("$title · $rate fps")).fetchSemanticsNodes().size == 1 }
    private fun option(rate: Int) = compose.onNodeWithTag("frame-rate-option-$rate")
    private fun open() {
        compose.onNodeWithTag("frame-rate-choice").performClick()
        await { compose.onAllNodes(hasTestTag("frame-rate-option-${rates.first()}")).fetchSemanticsNodes().size == 1 }
    }
    private fun choose(rate: Int) { open(); option(rate).performClick(); awaitRate(rate) }
    private fun cancel() { compose.onNodeWithTag("frame-rate-cancel").performClick(); awaitButton() }
    // Capture the product callback used by the real Material option. The semantics action
    // itself belongs to a Compose node and cannot be invoked after that node is detached.
    private fun oldOptionAction(rate: Int, surface: A2uiFrameRateView = control()): () -> Unit {
        option(rate).assertExists()
        val getter = A2uiFrameRateView::class.java.getDeclaredMethod("getActiveMenu").apply { isAccessible = true }
        val menu = requireNotNull(getter.invoke(surface))
        val select = menu.javaClass.getDeclaredMethod("select", Int::class.javaPrimitiveType)
        select.isAccessible = true
        return { select.invoke(menu, rate); Unit }
    }
    private fun currentBinding() = ReflectionHelpers.getField<Any?>(control(), "activeToken")
    private fun awaitReplacement(previous: Any?) = await { currentBinding()?.let { it !== previous } == true }

    @Test fun choicesSaveBeforeNotifyInEveryReceiverMode() {
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            compose.runOnIdle {
                activity.getSharedPreferences("tiplay_carplay", 0).edit().putBoolean("disabled", carDisabled).commit()
                activity.getSharedPreferences("tiplay_airplay_receiver", 0).edit().putBoolean("disabled", airDisabled).commit()
            }
            for (rate in rates) {
                val before = observed.size
                choose(rate)
                assertEquals(rate, AirPlayPersistence.loadFps(activity))
                assertEquals(before + 1, observed.size)
                assertEquals(rate, observed.last()) // callback reads the saved value
                assertEquals(carDisabled, BrowserCarPlaySettings.disabled(activity))
                assertEquals(airDisabled, AirPlayReceiverSettings.isDisabled(activity))
            }
        }
    }

    @Test fun notificationReadsSavedRateThenMaterialLabelRendersTheNewValue() {
        val next = rates.last()
        open()
        option(next).performClick()
        assertEquals("the synchronous host callback must read the saved value", listOf(next), observed)
        assertEquals(next, AirPlayPersistence.loadFps(activity))
        // Compose displays the new model on a subsequent frame; no synchronous text promise is made.
        awaitRate(next)
        compose.onNodeWithText("$title · $next fps").assertExists()
    }

    @Test fun hidingAndReshowingRetainsProcessorAndItsRequiredChoiceValue() {
        val created = AtomicInteger()
        var current = rates.first()
        val surface = A2uiFrameRateView(activity, read = { current }, choose = { value, done ->
            current = value
            done()
        }, processorFactory = { catalog ->
            created.incrementAndGet()
            A2uiMessageProcessor(catalogs = listOf(catalog))
        })
        val content = LinearLayout(activity).apply { addView(surface.view) }
        val parent = BrowserNativeSettingsUi(activity).page(content, surface::visibilityLost)
        try {
            compose.runOnIdle { activity.setContentView(parent) }
            awaitButton()
            awaitRate(current)
            assertEquals(1, created.get())
            repeat(3) {
                open()
                val stale = oldOptionAction(rates.last(), surface)
                val oldBinding = ReflectionHelpers.getField<Any?>(surface, "activeToken")
                assertNotNull(oldBinding)
                compose.runOnIdle { parent.visibility = View.GONE; parent.visibility = View.VISIBLE; stale() }
                assertEquals("an earlier menu cannot commit after reshow", rates.first(), current)
                awaitButton()
                assertSame(oldBinding, ReflectionHelpers.getField<Any?>(surface, "activeToken"))
                awaitRate(current)
                assertEquals("hidden surfaces retain the existing processor/model", 1, created.get())
            }
            choose(rates.last())
            assertEquals(rates.last(), current)
            assertEquals(1, created.get())
        } finally { compose.runOnIdle { surface.dispose() } }
    }

    @Test fun selectingSameValueNotifiesAndCancellationDoesNot() {
        val initial = AirPlayPersistence.loadFps(activity)
        choose(initial)
        assertEquals(listOf(initial), observed)
        open()
        assertTrue(option(initial).fetchSemanticsNode().config[SemanticsProperties.Selected])
        cancel()
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertEquals(listOf(initial), observed)
    }

    @Test fun actualA2uiModelUpdatesSelectionWithoutSaving() {
        val initial = AirPlayPersistence.loadFps(activity)
        @Suppress("UNCHECKED_CAST")
        val update = ReflectionHelpers.getField<(List<String>) -> Unit>(control(), "activeUpdater")
        compose.runOnIdle { update(listOf(rates.last().toString())) }
        awaitRate(rates.last())
        open()
        assertTrue(option(rates.last()).fetchSemanticsNode().config[SemanticsProperties.Selected])
        cancel()
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
    }

    @Test fun externalRefreshClosesOldMenuAndRestoresLatestValueAfterRecreation() {
        open()
        val stale = oldOptionAction(rates.last())
        val external = rates[rates.lastIndex - 1]
        compose.runOnIdle { AirPlayPersistence.saveFps(activity, external); page.refresh(); stale() }
        awaitRate(external)
        assertEquals(external, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
        compose.runOnIdle { activity.setContentView(TextView(activity)); activity.setContentView(page.view) }
        awaitButton(); awaitRate(external)
        compose.runOnIdle { page = create(); activity.setContentView(page.view) }
        awaitButton(); awaitRate(external)
        choose(rates.last())
        assertEquals(listOf(rates.last()), observed)
    }

    @Test fun sameFrameDoubleOpenIsDeduplicatedAndCancelledOptionCannotCommit() {
        val initial = AirPlayPersistence.loadFps(activity)
        val trigger = requireNotNull(compose.onNodeWithTag("frame-rate-choice").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { assertTrue(trigger()); assertTrue(trigger()) }
        await { compose.onAllNodes(hasTestTag("frame-rate-option-${rates.last()}")).fetchSemanticsNodes().size == 1 }
        val stale = oldOptionAction(rates.last())
        cancel()
        compose.runOnIdle { stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
        open()
        compose.runOnIdle { stale() } // Reopening does not revive an earlier menu session.
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        option(rates.last()).performClick()
        awaitRate(rates.last())
        assertEquals(listOf(rates.last()), observed)
    }

    @Test fun detachedAndReattachedSurfaceRejectsOldChoiceButAcceptsNewChoice() {
        val initial = AirPlayPersistence.loadFps(activity)
        open()
        val stale = oldOptionAction(rates.last())
        val oldBinding = currentBinding()
        assertNotNull(oldBinding)
        compose.runOnIdle { activity.setContentView(TextView(activity)); stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
        compose.runOnIdle { activity.setContentView(page.view) }
        awaitReplacement(oldBinding)
        awaitButton()
        compose.runOnIdle { stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        choose(rates.last())
        assertEquals(listOf(rates.last()), observed)
    }

    @Test fun hiddenAndReshownPageRejectsAnEarlierMenuChoice() {
        val initial = AirPlayPersistence.loadFps(activity)
        open()
        val stale = oldOptionAction(rates.last())
        val oldBinding = currentBinding()
        assertNotNull(oldBinding)
        compose.runOnIdle { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE; stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
        awaitButton()
        assertSame(oldBinding, currentBinding())
        choose(rates.last())
        assertEquals(listOf(rates.last()), observed)
    }

    @Test fun pausedAndResumedActivityRejectsOldMenuChoice() {
        val initial = AirPlayPersistence.loadFps(activity)
        open()
        val stale = oldOptionAction(rates.last())
        val oldBinding = currentBinding()
        assertNotNull(oldBinding)
        compose.runOnIdle { controller.pause(); stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        assertTrue(observed.isEmpty())
        compose.runOnIdle { controller.resume(); stale() }
        assertEquals(initial, AirPlayPersistence.loadFps(activity))
        awaitButton()
        assertSame(oldBinding, currentBinding())
        choose(rates.last())
        assertEquals(listOf(rates.last()), observed)
    }

    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp")
    fun chineseFrameRateLabelAndChoicesUseTheActualMaterialSurface() {
        assertEquals("帧率", title)
        compose.onNodeWithText("帧率 · ${rates.first()} fps").assertExists()
        choose(rates.last())
        compose.onNodeWithText("帧率 · ${rates.last()} fps").assertExists()
        assertEquals(listOf(rates.last()), observed)
    }

    @Test fun materialControlAndOptionsExposeRolesAndTouchHeight() {
        val node = compose.onNodeWithTag("frame-rate-choice").fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        open()
        val selected = option(rates.first()).fetchSemanticsNode()
        assertEquals(Role.RadioButton, selected.config[SemanticsProperties.Role])
        assertTrue(selected.config[SemanticsProperties.Selected])
        cancel()
    }
}
