package com.shilapi.xcertplay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import android.graphics.Rect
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import java.util.concurrent.TimeUnit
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
import org.robolectric.annotation.GraphicsMode

/** Real browser settings surface; all network values and callbacks are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserAboutActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private lateinit var page: BrowserMainSettingsMenu
    private val activity: Activity get() = requireNotNull(controller).get()
    private val scheduler = BrowserEditTestScheduler()
    private val navigations = AtomicInteger()
    private val aboutAttempts = AtomicInteger()
    private val dispatches = AtomicInteger()
    private var valueAtNavigation: String? = null
    private var changes = 0
    private val order = CopyOnWriteArrayList<String>()
    private var loseFocusWhenChanged = false
    private var aboutFailure: RuntimeException? = null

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
            about = {
                aboutAttempts.incrementAndGet()
                aboutFailure?.let { throw it }
                valueAtNavigation = AirPlayPersistence.loadManualHotspotSsid(activity)
                order += "about"
                navigations.incrementAndGet()
            }, advanced = {}, settingsChanged = {
                changes++
                order += "changed"
                if (loseFocusWhenChanged) requireNotNull(controller).windowFocusChanged(false)
            }, setupOnly = setupOnly,
            editScheduler = scheduler, aboutActionProcessorFactory = chosenFactory,
            aboutDispatchObserved = { dispatches.incrementAndGet() })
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
        await { count("browser_about_action") == 1 }
        compose.onNodeWithTag("browser_about_action").performClick()
    }

    @Test fun actionExistsInAllCarPlayAirPlayCombinations() {
        open()
        for (car in listOf(false, true)) for (air in listOf(false, true)) {
            compose.runOnUiThread {
                BrowserCarPlaySettings.setDisabled(activity, !car)
                AirPlayReceiverSettings.setDisabled(activity, !air)
                page.refresh()
            }
            await { count("browser_about_action") == 1 }
            val node = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            val before = navigations.get()
            click(); await { navigations.get() == before + 1 }
        }
    }

    @Test fun setupOnlyDoesNotExposeAboutAction() {
        open(setupOnly = true)
        compose.waitForIdle()
        compose.onNodeWithTag("browser_about_action").assertDoesNotExist()
        assertEquals(0, navigations.get())
    }

    @Test fun realEditIsSavedBeforeAboutCallback() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        // No scheduler advancement: clicking the action must flush the pending edit.
        assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        click(); await { navigations.get() == 1 }
        assertEquals("Changed hotspot", valueAtNavigation)
        assertEquals("Changed hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(1, changes)
        assertEquals(listOf("changed", "about"), order.toList())
    }

    @Test fun synchronousFocusLossDuringSaveDoesNotInterruptNavigation() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        loseFocusWhenChanged = true
        click(); await { navigations.get() == 1 }
        assertEquals("Changed hotspot", valueAtNavigation)
        assertEquals(1, changes)
        assertEquals(listOf("changed", "about"), order.toList())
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

    private fun scrollAboutIntoView() {
        val scroll = page.view as ScrollView
        val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_about_action"))
        await { scroll.height > 0 && host.height > 0 && host.isAttachedToWindow }
        compose.runOnUiThread {
            val viewport = IntArray(2).also(scroll::getLocationInWindow)
            val target = IntArray(2).also(host::getLocationInWindow)
            scroll.scrollBy(0, target[1] + host.height - (viewport[1] + scroll.height))
        }
        compose.waitForIdle()
        try {
            compose.onNodeWithTag("browser_about_action").assertIsDisplayed()
        } catch (failure: AssertionError) {
            // Capture geometry only after the original assertion fails. Reading
            // diagnostics must not turn a missing or detached node into a pass.
            var viewGeometry = "unavailable"
            runCatching {
                compose.runOnUiThread {
                    val viewport = IntArray(2).also(scroll::getLocationInWindow)
                    val target = IntArray(2).also(host::getLocationInWindow)
                    val visible = Rect()
                    val hasVisibleRect = host.getGlobalVisibleRect(visible)
                    viewGeometry = "scrollY=${scroll.scrollY} viewportWindow=${viewport.toList()} " +
                        "viewportSize=${scroll.width}x${scroll.height} padding=${scroll.paddingTop},${scroll.paddingBottom} " +
                        "hostWindow=${target.toList()} hostSize=${host.width}x${host.height} " +
                        "hostAttached=${host.isAttachedToWindow} hostShown=${host.isShown} " +
                        "hostGlobalVisible=${if (hasVisibleRect) visible.toShortString() else "none"}"
                }
            }.onFailure { viewGeometry = "unavailable:${it.javaClass.simpleName}" }
            val nodeGeometry = runCatching {
                val node = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode()
                "boundsWindow=${node.boundsInWindow} attached=${node.layoutInfo.isAttached}"
            }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
            throw AssertionError("About action was not displayed; $viewGeometry node=$nodeGeometry", failure)
        }
    }
    private fun realTap() = compose.onNodeWithTag("browser_about_action").performTouchInput { click() }

    @Test fun realDoubleTapWhilePendingNavigatesOnce() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            await { count("browser_about_action") == 1 }
            scrollAboutIntoView()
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
            await { count("browser_about_action") == 1 }
            scrollAboutIntoView()
            val initialMax = (column.height - scroll.height).coerceAtLeast(0)
            val gapBelowViewport = initialMax - scroll.scrollY
            val desiredSpacer = maxOf(spacer.height, gapBelowViewport + (48 * activity.resources.displayMetrics.density).toInt())
            if (desiredSpacer > spacer.height) {
                compose.runOnUiThread {
                    spacer.layoutParams = spacer.layoutParams.apply { height = desiredSpacer }
                    spacer.requestLayout()
                }
                await { spacer.height >= desiredSpacer }
                scrollAboutIntoView()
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

    @Test fun pendingAboutDoesNotCommitALaterDraftEditOrAba() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            await { count("network-ssid") == 1 }
            click(); await { gate.entered.isCompleted }
            compose.onNodeWithTag("network-ssid").performTextReplacement("Temporary hotspot")
            await { page.draft.localSsid == "Temporary hotspot" }
            compose.onNodeWithTag("network-ssid").performTextReplacement("Fixture hotspot")
            await { page.draft.localSsid == "Fixture hotspot" }
            assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
            click(); await { navigations.get() == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, navigations.get())
            assertEquals("Fixture hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        } finally { gate.release.complete(Unit) }
    }

    private fun failedAboutIsReportedBelowItsActionAndCanRetry(failure: RuntimeException) {
        open()
        scrollAboutIntoView()
        aboutFailure = failure
        click()
        await { count("browser-about-feedback") == 1 &&
            compose.onAllNodes(hasText(activity.getString(R.string.settings_about_open_failed))).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("browser-about-feedback").fetchSemanticsNode()
        assertTrue("Failure feedback must be below the initiating About action", feedback.boundsInWindow.top >= button.bottom - 1f)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        assertEquals(0, navigations.get())
        aboutFailure = null
        click(); await { navigations.get() == 1 && count("browser-about-feedback") == 0 }
    }

    @Test fun missingAboutActivityIsReportedAndRetryWorks() =
        failedAboutIsReportedBelowItsActionAndCanRetry(ActivityNotFoundException())

    @Test fun deniedAboutActivityIsReportedAndRetryWorks() =
        failedAboutIsReportedBelowItsActionAndCanRetry(SecurityException())

    /** Actual save callback removes window focus, then About throws a recoverable launch failure. */
    private fun failureAfterSaveLosesWindowFocus() {
        open()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        await { page.draft.localSsid == "Changed hotspot" }
        scrollAboutIntoView()
        aboutFailure = ActivityNotFoundException()
        loseFocusWhenChanged = true
        click()
        await { aboutAttempts.get() == 1 && !activity.window.decorView.hasWindowFocus() }
        assertEquals(1, changes)
        assertEquals("Changed hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        assertEquals(0, navigations.get())
        assertEquals(0, count("browser-about-feedback"))
    }

    private fun drainPostedFeedback() {
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        compose.waitForIdle()
    }

    @Test fun launchFailureAfterSynchronousFocusLossAppearsBelowAboutAfterReturnWithoutMovingViewport() {
        failureAfterSaveLosesWindowFocus()
        val scroll = page.view as ScrollView
        // Changing the viewport while the window is unfocused models a later viewport owner;
        // it must not be overwritten by the deferred result.
        compose.runOnUiThread { scroll.scrollBy(0, -80) }
        val expectedScroll = scroll.scrollY
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() && count("browser-about-feedback") == 1 }
        val button = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("browser-about-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.bottom - 1f)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        assertEquals(expectedScroll, scroll.scrollY)
        assertEquals(0, navigations.get())
    }

    @Test fun deferredFailureCannotCrossPageHideAndShow() {
        failureAfterSaveLosesWindowFocus()
        compose.runOnUiThread {
            page.view.visibility = View.GONE
            page.view.visibility = View.VISIBLE
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        aboutFailure = null; loseFocusWhenChanged = false
        click(); await { navigations.get() == 1 }
    }

    @Test fun deferredFailureCannotCrossPauseAndResume() {
        failureAfterSaveLosesWindowFocus()
        compose.runOnUiThread {
            requireNotNull(controller).pause().resume()
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        aboutFailure = null; loseFocusWhenChanged = false
        click(); await { navigations.get() == 1 }
    }

    @Test fun deferredFailureCannotCrossUnfocusedDraftAba() {
        failureAfterSaveLosesWindowFocus()
        await { count("network-ssid") == 1 }
        // Synthetic semantics changes exercise a newer draft even while the old window is unfocused.
        compose.onNodeWithTag("network-ssid").performTextReplacement("Transient hotspot")
        await { page.draft.localSsid == "Transient hotspot" }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        await { page.draft.localSsid == "Changed hotspot" }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        assertEquals("Changed hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
        aboutFailure = null; loseFocusWhenChanged = false
        click(); await { navigations.get() == 1 }
    }

    @Test fun deferredFailureCannotCrossUnfocusedNewAboutAction() {
        failureAfterSaveLosesWindowFocus()
        click(); await { dispatches.get() >= 2 }
        assertEquals(1, aboutAttempts.get())
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        aboutFailure = null; loseFocusWhenChanged = false
        click(); await { navigations.get() == 1 }
    }

    @Test fun deferredFailureCannotCrossDestroyedHost() {
        failureAfterSaveLosesWindowFocus()
        compose.runOnUiThread { requireNotNull(controller).pause().stop().destroy() }
        // New host/page must not inherit a prior activity's unshown launch failure.
        open()
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        assertEquals(1, aboutAttempts.get())
    }

    /** Uses the real SDK processor, with a test-controlled callback before a replacement factory returns. */
    private class RefocusBeforeBindingFactory {
        val gate = HoldFirst()
        val creations = AtomicInteger()
        val refocusStarted = AtomicInteger()
        val refocusCompleted = AtomicInteger()
        var beforeReplacementReturns: (() -> Unit)? = null
        fun create(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor {
            val processor = gate.create(catalog, interceptor)
            creations.incrementAndGet()
            val callback = beforeReplacementReturns
            beforeReplacementReturns = null
            if (callback != null) {
                refocusStarted.incrementAndGet()
                callback()
                refocusCompleted.incrementAndGet()
            }
            return processor
        }
    }

    private fun heldFailureAfterSynchronousFocusLoss(factory: RefocusBeforeBindingFactory) {
        open(factory = factory::create)
        try {
            await { count("network-ssid") == 1 }
            compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
            await { page.draft.localSsid == "Changed hotspot" }
            scrollAboutIntoView()
            aboutFailure = ActivityNotFoundException()
            loseFocusWhenChanged = true
            click(); await { factory.gate.entered.isCompleted }
            assertEquals(0, aboutAttempts.get())
            factory.gate.release.complete(Unit)
            await { factory.gate.processed.get() == 1 && aboutAttempts.get() == 1 &&
                !activity.window.decorView.hasWindowFocus() }
            assertEquals(1, changes)
            assertEquals("Changed hotspot", AirPlayPersistence.loadManualHotspotSsid(activity))
            assertEquals(0, count("browser-about-feedback"))
        } finally { factory.gate.release.complete(Unit) }
    }

    /**
     * Actual detach retires the old composition. Refocus is delivered from the
     * replacement processorFactory before it returns; DisposableEffect(binding)
     * is registered later in the real composable. This is a deliberately injected
     * reentrant event boundary, not a claim that Android reattaches this way.
     */
    private fun reattachAboutAndRefocusInsideReplacementFactory(factory: RefocusBeforeBindingFactory,
        retireVisit: Boolean): Int {
        val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_about_action"))
        val parent = host.parent as ViewGroup
        val index = parent.indexOfChild(host)
        val params = host.layoutParams
        val oldCreations = factory.creations.get()
        assertTrue("Fixture needs a real initial A2UI processor", oldCreations > 0)
        compose.runOnUiThread {
            parent.removeView(host)
            assertFalse(host.isAttachedToWindow)
            if (retireVisit) {
                page.view.visibility = View.GONE
                page.view.visibility = View.VISIBLE
            }
            factory.beforeReplacementReturns = {
                assertTrue("Replacement host must actually be attached", host.isAttachedToWindow)
                assertFalse("Fixture must still be unfocused before the injected refocus", activity.window.decorView.hasWindowFocus())
                requireNotNull(controller).windowFocusChanged(true)
                assertTrue("Refocus must happen before the replacement factory returns", activity.window.decorView.hasWindowFocus())
            }
            parent.addView(host, index, params)
        }
        return oldCreations
    }

    @Test fun refocusBeforeReattachedAboutBindingRetainsFailureAndDoesNotMoveViewport() {
        val factory = RefocusBeforeBindingFactory()
        heldFailureAfterSynchronousFocusLoss(factory)
        val scroll = page.view as ScrollView
        compose.runOnUiThread { scroll.scrollBy(0, -80) }
        val before = scroll.scrollY
        val oldCreations = reattachAboutAndRefocusInsideReplacementFactory(factory, retireVisit = false)
        await { factory.creations.get() > oldCreations && factory.refocusCompleted.get() == 1 &&
            activity.window.decorView.hasWindowFocus() && count("browser-about-feedback") == 1 }
        assertEquals(1, factory.refocusStarted.get())
        val button = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode().boundsInWindow
        val feedback = compose.onNodeWithTag("browser-about-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.bottom - 1f)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        assertEquals("Deferred result may not pull back the changed viewport", before, scroll.scrollY)
        assertEquals(0, navigations.get())
    }

    @Test fun refocusBeforeNewBindingCannotRestoreFailureFromRetiredVisit() {
        val factory = RefocusBeforeBindingFactory()
        heldFailureAfterSynchronousFocusLoss(factory)
        val oldCreations = reattachAboutAndRefocusInsideReplacementFactory(factory, retireVisit = true)
        await { factory.creations.get() > oldCreations && factory.refocusCompleted.get() == 1 &&
            activity.window.decorView.hasWindowFocus() && count("browser_about_action") == 1 }
        assertEquals(1, factory.refocusStarted.get())
        drainPostedFeedback()
        assertEquals(0, count("browser-about-feedback"))
        aboutFailure = null; loseFocusWhenChanged = false
        click(); await { navigations.get() == 1 }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun compactArabicLargeTextKeepsAboutActionAccessibleAndClickable() {
        val resources = app.resources
        val before = Configuration(resources.configuration)
        @Suppress("DEPRECATION")
        resources.updateConfiguration(Configuration(before).apply { fontScale = 1.5f }, resources.displayMetrics)
        try {
            open()
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            scrollAboutIntoView()
            val node = compose.onNodeWithTag("browser_about_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            compose.onNodeWithTag("browser_about_action").assertIsDisplayed()
            click(); await { navigations.get() == 1 }
        } finally {
            @Suppress("DEPRECATION")
            resources.updateConfiguration(before, resources.displayMetrics)
        }
    }

}
