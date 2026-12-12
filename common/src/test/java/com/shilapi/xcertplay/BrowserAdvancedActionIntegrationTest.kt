package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.Space
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performTextReplacement
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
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
import org.robolectric.annotation.LooperMode

/** Real browser settings surface; all network values and callbacks are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserAdvancedActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private lateinit var page: BrowserMainSettingsMenu
    private val activity: Activity get() = requireNotNull(controller).get()
    private val scheduler = BrowserEditTestScheduler()
    private val navigations = AtomicInteger()
    private val dispatches = AtomicInteger()
    private var valueAtNavigation: String? = null
    private var changes = 0
    private val order = CopyOnWriteArrayList<String>()
    private var loseFocusWhenChanged = false

    @Before fun setup() {
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(app, "Fixture hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "fixture-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            if (::page.isInitialized) page.dispose()
            controller?.let { current ->
                val host = current.get()
                if (!host.isDestroyed) {
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) current.pause()
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) current.stop()
                    if (host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) current.destroy()
                }
            }
        }
    }
    private fun open(setupOnly: Boolean = false,
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        val chosenFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {},
            advanced = {
                valueAtNavigation = AirPlayPersistence.loadManualHotspotSsid(activity)
                order += "advanced"
                navigations.incrementAndGet()
            }, about = {}, settingsChanged = {
                changes++
                order += "changed"
                if (loseFocusWhenChanged) requireNotNull(controller).windowFocusChanged(false)
            }, setupOnly = setupOnly,
            editScheduler = scheduler, advancedActionProcessorFactory = chosenFactory,
            advancedDispatchObserved = { dispatches.incrementAndGet() })
        compose.runOnUiThread {
            activity.setContentView(page.view)
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun click() {
        await { count("browser_advanced_action") == 1 }
        compose.onNodeWithTag("browser_advanced_action").performClick()
    }

    @Test fun actionExistsInAllCarPlayAirPlayCombinations() {
        open()
        for (car in listOf(false, true)) for (air in listOf(false, true)) {
            compose.runOnUiThread {
                BrowserCarPlaySettings.setDisabled(activity, !car)
                AirPlayReceiverSettings.setDisabled(activity, !air)
                page.refresh()
            }
            await { count("browser_advanced_action") == 1 }
            val node = compose.onNodeWithTag("browser_advanced_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            val before = navigations.get()
            click(); await { navigations.get() == before + 1 }
        }
    }

    @Test fun setupOnlyDoesNotExposeAdvancedAction() {
        open(setupOnly = true)
        compose.waitForIdle()
        compose.onNodeWithTag("browser_advanced_action").assertDoesNotExist()
        assertEquals(0, navigations.get())
    }

    @Test fun realEditIsSavedBeforeAdvancedCallback() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        // No scheduler advancement: clicking the action must flush the pending edit.
        assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        click(); await { navigations.get() == 1 }
        assertEquals("Changed hotspot", valueAtNavigation)
        assertEquals("Changed hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
        assertEquals(listOf("changed", "advanced"), order.toList())
    }

    @Test fun synchronousFocusLossDuringSaveDoesNotInterruptNavigation() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        loseFocusWhenChanged = true
        click(); await { navigations.get() == 1 }
        assertEquals("Changed hotspot", valueAtNavigation)
        assertEquals(1, changes)
        assertEquals(listOf("changed", "advanced"), order.toList())
        assertFalse(activity.window.decorView.hasWindowFocus())
    }

    @Test fun invalidEditIsNotSavedButPreservesExistingNavigationSemantics() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        click(); await { navigations.get() == 1 }
        assertEquals("Fixture hotspot", valueAtNavigation)
        assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, changes)
    }

    private class HoldFirst {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await(); handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }

    @Test fun duplicateClickDoesNotEnqueueAnotherNavigation() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            click(); assertEquals(1, dispatches.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 && navigations.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }

    private fun scrollAdvancedIntoView() {
        val scroll = page.view as ScrollView
        val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_advanced_action"))
        await { scroll.height > 0 && host.height > 0 && host.isAttachedToWindow }
        compose.runOnUiThread {
            val viewport = IntArray(2).also(scroll::getLocationInWindow)
            val target = IntArray(2).also(host::getLocationInWindow)
            scroll.scrollBy(0, target[1] + host.height - (viewport[1] + scroll.height))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("browser_advanced_action").assertIsDisplayed()
    }
    private fun realTap() = compose.onNodeWithTag("browser_advanced_action").performTouchInput { click() }

    @Test fun realDoubleTapWhilePendingNavigatesOnce() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            await { count("browser_advanced_action") == 1 }
            scrollAdvancedIntoView()
            realTap(); await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            realTap()
            assertEquals("The in-flight gate must reject a second actual tap", 1, dispatches.get())
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && navigations.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }

    @Test fun automaticLayoutClampWhilePendingDoesNotDiscardRealTap() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            val scroll = page.view as ScrollView
            val column = scroll.getChildAt(0) as ViewGroup
            val spacer = Space(activity)
            compose.runOnUiThread { column.addView(spacer, 0, ViewGroup.LayoutParams(-1, (200 * activity.resources.displayMetrics.density).toInt())) }
            await { scroll.height > 0 && column.height > scroll.height }
            compose.runOnUiThread { scroll.scrollTo(0, column.height) }
            await { count("browser_advanced_action") == 1 }
            scrollAdvancedIntoView()
            val initialMax = (column.height - scroll.height).coerceAtLeast(0)
            val gapBelowViewport = initialMax - scroll.scrollY
            val desiredSpacer = maxOf(spacer.height, gapBelowViewport + (48 * activity.resources.displayMetrics.density).toInt())
            if (desiredSpacer > spacer.height) {
                compose.runOnUiThread {
                    spacer.layoutParams = spacer.layoutParams.apply { height = desiredSpacer }
                    spacer.requestLayout()
                }
                await { spacer.height >= desiredSpacer }
                scrollAdvancedIntoView()
            }
            val before = scroll.scrollY
            val expectedMaxAfterRemoval = (column.height - spacer.height - scroll.height).coerceAtLeast(0)
            assertTrue("Fixture must guarantee removal clamps the real viewport",
                before > 0 && expectedMaxAfterRemoval < before)
            realTap(); await { gate.entered.isCompleted }
            // A true layout-only change, with no subsequent pointer/key input.
            // Removing content above the action can shrink the scroll range and
            // make ScrollView clamp automatically.
            compose.runOnUiThread { column.removeView(spacer) }
            await { scroll.scrollY < before }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && navigations.get() == 1 }
        } finally { gate.release.complete(Unit) }
    }

    @Test fun disposedPageRejectsHeldClickWithoutSavingOrNavigating() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            await { count("network-ssid") == 1 }
            compose.onNodeWithTag("network-ssid").performTextReplacement("Pending hotspot")
            assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
            click(); await { gate.entered.isCompleted }
            // Dispose the real owner with the processor event still outstanding;
            // neither that event nor a previously scheduled edit may commit.
            compose.runOnUiThread { page.dispose() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            compose.runOnUiThread { scheduler.advance(1_000) }
            assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals(0, changes)
            assertEquals(0, navigations.get())
            assertTrue(order.isEmpty())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldEventCannotCrossPageHideAndShow() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE }
            click(); await { navigations.get() == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, navigations.get())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldEventCannotCrossPauseAndResume() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread {
                requireNotNull(controller).pause().resume()
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { navigations.get() == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, navigations.get())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun semanticsClickWithoutWindowFocusCannotReviveAndNewClickWorks() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            // A semantic action can still be requested in a backgrounded window.
            // Its real intercepted event must never authorize navigation later.
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            // Old event is deliberately still blocked; a fresh focused click works.
            click(); await { navigations.get() == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, navigations.get())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldEventCannotCrossHostWindowFocusAba() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { navigations.get() == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, navigations.get())
        } finally { gate.release.complete(Unit) }
    }
}
