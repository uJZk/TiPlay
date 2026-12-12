package com.shilapi.xcertplay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers
import org.mockito.Mockito

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserHelpActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private val activity: Activity get() = requireNotNull(controller).get()
    private lateinit var page: BrowserMainSettingsMenu
    private val scheduler = BrowserEditTestScheduler()
    private val launches = CopyOnWriteArrayList<Intent>()
    private val dispatches = AtomicInteger()
    private val order = CopyOnWriteArrayList<String>()
    private var changes = 0
    private var loseFocusWhenChanged = false
    private var savedAtLaunch: Credentials? = null

    @Before fun setup() {
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(app, "Fixture hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "fixture-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(app, "Fixture LAN", "other-fixture-password")
        BrowserExistingWifiSettings.saveSecurity(app, ManualHotspotSecurity.WPA2)
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            if (::page.isInitialized) page.dispose()
            controller?.let { c -> if (!c.get().isDestroyed) {
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) c.pause()
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) c.stop()
                if (c.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) c.destroy()
            } }
        }
    }
    private data class Credentials(val localName: String, val localPassword: String, val localSecurity: ManualHotspotSecurity,
        val lanName: String, val lanPassword: String, val lanSecurity: ManualHotspotSecurity)
    private fun credentials() = Credentials(AirPlayPersistence.loadManualHotspotSsid(app),
        AirPlayPersistence.loadManualHotspotPassphrase(app), AirPlayPersistence.loadManualHotspotSecurity(app),
        AirPlayPersistence.loadExistingWifiSsid(app), AirPlayPersistence.loadExistingWifiPassphrase(app),
        BrowserExistingWifiSettings.loadSecurity(app))
    private fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle(); predicate()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun open(setupOnly: Boolean = false,
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        launcher: ((Intent) -> Unit)? = null) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        val chosenFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, advanced = {}, about = {},
            setupOnly = setupOnly, editScheduler = scheduler, settingsChanged = {
                changes++; order += "changed"
                if (loseFocusWhenChanged) requireNotNull(controller).windowFocusChanged(false)
            }, helpActionProcessorFactory = chosenFactory, helpDispatchObserved = { dispatches.incrementAndGet() },
            openHelp = launcher ?: { intent ->
                savedAtLaunch = credentials(); order += "launch"; launches += intent
            })
        compose.runOnUiThread {
            activity.setContentView(page.view)
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
    }
    private fun click() {
        await { count("browser_help_action") == 1 }
        compose.onNodeWithTag("browser_help_action").performClick()
    }
    private val iphoneOption = SemanticsMatcher("one ephemeral iPhone option") { node ->
        node.config.contains(SemanticsProperties.TestTag) &&
            node.config[SemanticsProperties.TestTag].startsWith("iphone-picker-option:")
    }
    private fun openIphonePicker() {
        await { count("iphone_choose_action") == 1 }
        compose.onNodeWithTag("iphone_choose_action").performClick()
        await { count("iphone-picker-dialog") == 1 }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            requireNotNull(controller).windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { decor.hasWindowFocus() && compose.onAllNodes(iphoneOption).fetchSemanticsNodes().size == 1 }
    }
    private fun selectIphone() {
        compose.onNode(iphoneOption).performClick()
        await { count("iphone-picker-dialog") == 0 }
    }
    private fun assertReviewIntent(intent: Intent) {
        assertEquals(FirstUseActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(FirstUseActivity.REVIEW, false))
    }
    @Test fun helpIsAvailableInAllTransportCombinations() {
        open()
        for (car in listOf(false, true)) for (air in listOf(false, true)) {
            compose.runOnUiThread {
                BrowserCarPlaySettings.setDisabled(activity, !car)
                AirPlayReceiverSettings.setDisabled(activity, !air)
                page.refresh()
            }
            await { count("browser_help_action") == 1 }
            val node = compose.onNodeWithTag("browser_help_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            val before = launches.size
            click(); await { launches.size == before + 1 }
            assertReviewIntent(launches.last())
        }
    }
    @Test fun setupOnlyDoesNotExposeHelp() {
        open(setupOnly = true)
        compose.waitForIdle()
        compose.onNodeWithTag("browser_help_action").assertDoesNotExist()
        assertTrue(launches.isEmpty())
    }
    private fun validEditThenLaunch(losesFocus: Boolean) {
        open()
        val before = credentials()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Changed hotspot")
        await { page.draft.localSsid == "Changed hotspot" && page.draft.validationError() == null }
        assertTrue("Pending edit must not be saved before the help click", credentials() == before)
        loseFocusWhenChanged = losesFocus
        click(); await { launches.size == 1 }
        assertReviewIntent(launches.single())
        assertEquals(listOf("changed", "launch"), order.toList())
        val saved = requireNotNull(savedAtLaunch)
        assertTrue("Only the valid local name is committed before launch", saved.localName == "Changed hotspot" &&
            saved.localPassword == before.localPassword && saved.localSecurity == before.localSecurity &&
            saved.lanName == before.lanName && saved.lanPassword == before.lanPassword && saved.lanSecurity == before.lanSecurity)
        assertTrue("Launch must not modify credentials", credentials() == saved)
        assertEquals(1, changes)
        if (losesFocus) assertFalse(activity.window.decorView.hasWindowFocus())
    }
    @Test fun validDraftIsSavedBeforeReviewIntent() = validEditThenLaunch(false)
    @Test fun synchronousFocusLossDuringSaveDoesNotInterruptReviewIntent() = validEditThenLaunch(true)
    @Test fun invalidDraftIsNotSavedButStillOpensReview() {
        open()
        val before = credentials()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        await { page.draft.localSsid.isEmpty() && page.draft.validationError() != null }
        click(); await { launches.size == 1 }
        assertReviewIntent(launches.single())
        assertTrue("Invalid edit must not alter either saved credential set", credentials() == before)
        assertTrue("The launch sees the original credential sets", savedAtLaunch == before)
        assertEquals(0, changes)
        assertEquals(listOf("launch"), order.toList())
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
    @Test fun duplicateClickWhilePendingStartsOnlyOnce() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            click(); assertEquals(1, dispatches.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launches.size == 1 }
            assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun realDoubleTapWhileFirstEventIsHeldOpensReviewOnce() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            await { count("browser_help_action") == 1 }
            val viewport = page.view as ScrollView
            val action = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_help_action"))
            await { viewport.height > 0 && action.height > 0 && action.isAttachedToWindow }
            compose.runOnUiThread {
                val viewportPos = IntArray(2).also(viewport::getLocationInWindow)
                val actionPos = IntArray(2).also(action::getLocationInWindow)
                viewport.scrollBy(0, actionPos[1] + action.height - (viewportPos[1] + viewport.height))
            }
            compose.onNodeWithTag("browser_help_action").assertIsDisplayed()
            compose.onNodeWithTag("browser_help_action").performTouchInput { click() }
            await { gate.entered.isCompleted }
            compose.onNodeWithTag("browser_help_action").performTouchInput { click() }
            assertEquals(1, dispatches.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launches.size == 1 }
            assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun hiddenThenReshownPageRejectsOldClickAndAcceptsNewClick() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun pausedThenResumedPageRejectsOldClickAndAcceptsNewClick() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().resume(); requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun windowFocusLossRejectsOldClickAndAcceptsNewClick() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false); requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun unchangedTransportRebuildDoesNotRetirePendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val beforeDraft = page.draft.copy()
            val before = credentials()
            assertTrue(beforeDraft.wireless)
            click(); await { gate.entered.isCompleted }
            // Product host may report the already-selected transport again.
            compose.runOnUiThread { page.transportSelected(true) }
            assertTrue("A same-value transport callback must leave the draft unchanged", page.draft == beforeDraft)
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launches.size == 1 }
            assertReviewIntent(launches.single())
            assertTrue("Help navigation must leave both credential sets unchanged", before == credentials())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun reselectingSameSecurityRebuildsFieldsWithoutRetiringPendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val beforeDraft = page.draft.copy()
            val before = credentials()
            await { count("network-ssid") == 1 }
            val oldField = compose.onNodeWithTag("network-ssid").fetchSemanticsNode().id
            click(); await { gate.entered.isCompleted }
            compose.onNodeWithTag("network-security").performClick()
            await { count("network-security-WPA2") == 1 }
            compose.onNodeWithTag("network-security-WPA2").performClick()
            await { count("network-ssid") == 1 && compose.onNodeWithTag("network-ssid").fetchSemanticsNode().id != oldField }
            assertTrue("The same-security fixture must retain host window focus", activity.window.decorView.hasWindowFocus())
            assertTrue("The draft must remain identical", beforeDraft == page.draft)
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launches.size == 1 }
            assertReviewIntent(launches.single())
            assertTrue("Help navigation must leave saved credentials unchanged", before == credentials())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun programmaticSelectionOnlyDoesNotRetirePendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val beforeDraft = page.draft.copy()
            click(); await { gate.entered.isCompleted }
            await { count("network-ssid") == 1 }
            // Selection-only semantic update; this does not model user touch.
            compose.onNodeWithTag("network-ssid").performSemanticsAction(SemanticsActions.SetSelection) {
                assertTrue(it(0, 1, false))
            }
            await { compose.onNodeWithTag("network-ssid").fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange] == TextRange(0, 1) }
            assertTrue("Programmatic selection must leave the draft unchanged", page.draft == beforeDraft)
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launches.size == 1 }
            assertReviewIntent(launches.single())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    private fun changedDraftRejectsOldClick(valid: Boolean) {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val before = credentials()
            click(); await { gate.entered.isCompleted }
            await { count("network-ssid") == 1 }
            val input = if (valid) "Changed hotspot" else ""
            compose.onNodeWithTag("network-ssid").performTextReplacement(input)
            await { page.draft.localSsid == input && (page.draft.validationError() == null) == valid }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertTrue("Old help click must not start after a draft edit", launches.isEmpty())
            assertTrue("Old help click must not save either credential set", before == credentials())
            assertEquals(0, changes)
            click(); await { launches.size == 1 }
            assertReviewIntent(launches.single())
            if (valid) {
                assertTrue("New click commits its valid current draft", credentials().localName == input)
                assertEquals(1, changes)
            } else {
                assertTrue("New click must not save an invalid draft", before == credentials())
                assertEquals(0, changes)
            }
        } finally { gate.release.complete(Unit) }
    }
    @Test fun pendingHelpDoesNotCommitLaterValidEdit() = changedDraftRejectsOldClick(true)
    @Test fun pendingHelpDoesNotCommitLaterInvalidEdit() = changedDraftRejectsOldClick(false)
    private fun selectSource(source: BrowserConnectionDraft.Source) {
        val tag = "network-source-${source.name}"
        await { count(tag) == 1 }
        compose.onNodeWithTag(tag).performClick()
        await { page.draft.source == source && count("network-ssid") == 1 }
    }
    private fun fieldAbaRetiresOldClick(source: BrowserConnectionDraft.Source, password: Boolean) {
        val gate = HoldFirst(); open(factory = gate::create)
        if (source != page.draft.source) selectSource(source)
        val before = credentials()
        val tag = if (password) "network-password" else "network-ssid"
        fun draftText() = when {
            source == BrowserConnectionDraft.Source.LOCAL && password -> page.draft.localPassword
            source == BrowserConnectionDraft.Source.LOCAL -> page.draft.localSsid
            password -> page.draft.externalPassword
            else -> page.draft.externalSsid
        }
        val original = draftText()
        val replacement = if (password) "temporary-password" else "Temporary network"
        try {
            click(); await { gate.entered.isCompleted }
            await { count(tag) == 1 }
            compose.onNodeWithTag(tag).performTextReplacement(replacement)
            await { draftText() == replacement }
            compose.onNodeWithTag(tag).performTextReplacement(original)
            await { draftText() == original }
            assertTrue("Editing must not yet save either credential set", before == credentials())
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("Returning the edit to its original value must not change saved credentials", before == credentials())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun localNameEditAbaRetiresPendingHelp() = fieldAbaRetiresOldClick(BrowserConnectionDraft.Source.LOCAL, false)
    @Test fun localPasswordEditAbaRetiresPendingHelp() = fieldAbaRetiresOldClick(BrowserConnectionDraft.Source.LOCAL, true)
    @Test fun lanNameEditAbaRetiresPendingHelp() = fieldAbaRetiresOldClick(BrowserConnectionDraft.Source.LAN, false)
    @Test fun lanPasswordEditAbaRetiresPendingHelp() = fieldAbaRetiresOldClick(BrowserConnectionDraft.Source.LAN, true)
    @Test fun sourceAbaRetiresPendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            selectSource(BrowserConnectionDraft.Source.LAN)
            selectSource(BrowserConnectionDraft.Source.LOCAL)
            val beforeNewClick = credentials()
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("Help navigation must not modify credentials", beforeNewClick == credentials())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun securityAbaRetiresPendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            for (security in listOf(ManualHotspotSecurity.OPEN, ManualHotspotSecurity.WPA2)) {
                await { count("network-security") == 1 }
                compose.onNodeWithTag("network-security").performClick()
                val tag = "network-security-${security.name}"
                await { count(tag) == 1 }
                compose.onNodeWithTag(tag).performClick()
                await { page.draft.localSecurity == security && count("network-ssid") == 1 }
            }
            val beforeNewClick = credentials()
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("Help navigation must not modify credentials", beforeNewClick == credentials())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun changedCarPlayModeRetiresPendingHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            click(); await { gate.entered.isCompleted }
            await { count("carplay-mode-button") == 1 }
            compose.onNodeWithTag("carplay-mode-button").performClick()
            val tag = "carplay-mode-option-USB"
            await { count(tag) == 1 }
            compose.onNodeWithTag(tag).performClick()
            await { BrowserCarPlaySettings.mode(activity) == BrowserCarPlaySettings.Mode.USB }
            // Dialog focus transfer itself retires the old binding; this covers the real path.
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
        } finally { gate.release.complete(Unit) }
    }
    @Test fun semanticsClickWithoutWindowFocusCannotReviveAndNewClickWorks() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val before = credentials()
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            // A semantics action may still arrive while its window lacks focus.
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            // The blocked stale event must not prevent a new focused action.
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("Neither click may change saved credentials", before == credentials())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun destroyedActivityRejectsHeldHelpWithoutSavingOrStarting() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val before = credentials()
            await { count("network-ssid") == 1 }
            compose.onNodeWithTag("network-ssid").performTextReplacement("Pending valid hotspot")
            await { page.draft.localSsid == "Pending valid hotspot" && page.draft.validationError() == null }
            assertTrue("Pending edit must remain unsaved", before == credentials())
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().stop().destroy() }
            assertTrue(activity.isDestroyed)
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertTrue("A destroyed host must not start help", launches.isEmpty())
            assertTrue("A destroyed synthetic host must not commit a stale action", before == credentials())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun reattachedPageRejectsOldClickAndAcceptsNewClickInSameUiTurn() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val before = credentials()
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread {
                val parent = page.view.parent as ViewGroup
                val index = parent.indexOfChild(page.view)
                val params = page.view.layoutParams
                parent.removeView(page.view)
                parent.addView(page.view, index, params)
            }
            await { page.view.isAttachedToWindow }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("Page reattachment and help must not alter saved credentials", before == credentials())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun selectingIphoneReadsAddressOnceInCallbackAndRetiresHeldHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val wasEnabled = adapter.isEnabled
        val previousDevices = adapter.bondedDevices.toSet()
        val device = Mockito.mock(BluetoothDevice::class.java)
        val syntheticAddress = "02:00:00:00:00:71"
        Mockito.`when`(device.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        // The label reads once; the callback may read once. A third read fails,
        // modeling permission revocation after the authorized callback read.
        Mockito.`when`(device.address).thenReturn(syntheticAddress).thenReturn(syntheticAddress).thenThrow(SecurityException())
        Mockito.`when`(device.name).thenReturn("Synthetic phone")
        try {
            shadowOf(adapter).setEnabled(true)
            shadowOf(adapter).setBondedDevices(setOf(device))
            val before = credentials()
            click(); await { gate.entered.isCompleted }
            openIphonePicker(); selectIphone()
            assertTrue("The selected synthetic phone must enter the draft", page.draft.phoneAddress == syntheticAddress)
            assertTrue("The selected synthetic phone must be persisted", DiPlayPreferences.phoneAddress(activity) == syntheticAddress)
            Mockito.verify(device, Mockito.times(2)).address
            assertTrue("Selecting a phone must not alter network credentials", before == credentials())
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { launches.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launches.size); assertReviewIntent(launches.single())
            assertTrue("The old help event must not change the selected phone", DiPlayPreferences.phoneAddress(activity) == syntheticAddress)
            assertTrue("Neither help event may alter network credentials", before == credentials())
        } finally {
            gate.release.complete(Unit)
            shadowOf(adapter).setBondedDevices(previousDevices)
            shadowOf(adapter).setEnabled(wasEnabled)
        }
    }
    @Test fun iphoneNameReadFailureDoesNotCommitPartialChoiceAndRetiresHeldHelp() {
        val gate = HoldFirst(); open(factory = gate::create)
        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        val wasEnabled = adapter.isEnabled
        val previousDevices = adapter.bondedDevices.toSet()
        val device = Mockito.mock(BluetoothDevice::class.java)
        val trust = AirPlayDeviceTrustStore(app)
        val fingerprint = "a".repeat(64)
        trust.remember(fingerprint)
        val syntheticAddress = "02:00:00:00:00:72"
        Mockito.`when`(device.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        Mockito.`when`(device.address).thenReturn(syntheticAddress).thenReturn(syntheticAddress).thenThrow(SecurityException())
        // Label construction succeeds; the callback name read loses permission.
        Mockito.`when`(device.name).thenReturn("Synthetic phone").thenThrow(SecurityException())
        try {
            shadowOf(adapter).setEnabled(true)
            shadowOf(adapter).setBondedDevices(setOf(device))
            val before = credentials()
            val oldPersisted = DiPlayPreferences.phoneAddress(activity)
            val oldDraft = page.draft.copy()
            click(); await { gate.entered.isCompleted }
            openIphonePicker()
            val rowTag = compose.onNode(iphoneOption).fetchSemanticsNode().config[SemanticsProperties.TestTag]
            val id = rowTag.removePrefix("iphone-picker-option:")
            compose.onNodeWithTag(rowTag).performClick()
            val feedbackTag = "iphone-picker-option-feedback:$id"
            await { count(feedbackTag) == 1 }
            assertEquals(1, count("iphone-picker-dialog"))
            val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInWindow
            val feedback = compose.onNodeWithTag(feedbackTag).fetchSemanticsNode().boundsInWindow
            assertTrue("Failure must be below its triggering device", feedback.top >= row.bottom)
            assertEquals(1, compose.onAllNodes(hasText(activity.getString(R.string.settings_iphone_bluetooth_access_unavailable))).fetchSemanticsNodes().size)
            assertTrue("A failed validation must not assign a partial selection", page.draft == oldDraft)
            assertTrue("The failed validation must not persist a partial selection", DiPlayPreferences.phoneAddress(activity) == oldPersisted)
            Mockito.verify(device, Mockito.times(2)).address
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertTrue("The changed draft must retire the old help event", launches.isEmpty())
            assertTrue("The failed picker must not alter network credentials", before == credentials())
            assertTrue("The failed picker must retain existing trust", trust.contains(fingerprint))
            assertEquals(0, changes)
            compose.onNodeWithTag("iphone-picker-cancel").performClick()
            await { count("iphone-picker-dialog") == 0 }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            click(); await { launches.size == 1 }
            assertReviewIntent(launches.single())
            assertTrue("New help action must not alter network credentials", before == credentials())
            assertTrue("New help action must retain existing trust", trust.contains(fingerprint))
            assertEquals(0, changes)
        } finally {
            trust.forgetAll()
            gate.release.complete(Unit)
            shadowOf(adapter).setBondedDevices(previousDevices)
            shadowOf(adapter).setEnabled(wasEnabled)
        }
    }
    @Test fun disposedPageRejectsOldClick() {
        val gate = HoldFirst(); open(factory = gate::create)
        try {
            val before = credentials()
            click(); await { gate.entered.isCompleted }
            compose.runOnUiThread { page.dispose() }
            gate.release.complete(Unit); await { gate.processed.get() == 1 }
            assertTrue(launches.isEmpty()); assertTrue(credentials() == before); assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    private fun expectedFailure(denied: Boolean) {
        val attempts = AtomicInteger()
        open(launcher = { intent ->
            if (attempts.incrementAndGet() == 1) {
                if (denied) throw SecurityException("synthetic") else throw ActivityNotFoundException("synthetic")
            }
            launches += intent
        })
        click(); await { attempts.get() == 1 && count("browser-help-feedback") == 1 }
        val button = compose.onNodeWithTag("browser_help_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("browser-help-feedback").fetchSemanticsNode()
        assertTrue("Feedback must follow its initiating action", feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_help_open_failed))).fetchSemanticsNodes().size == 1 }
        assertTrue(launches.isEmpty())
        click(); await { launches.size == 1 && count("browser-help-feedback") == 0 }
        assertReviewIntent(launches.single())
        compose.onNodeWithTag("browser-help-feedback").assertDoesNotExist()
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun failureRevealsCompleteFeedbackBelowActionWhenViewportUnchanged() {
        open(launcher = { throw ActivityNotFoundException("synthetic") })
        val viewport = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
        val actionHost = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_help_action"))
        await { viewport.height > 0 && actionHost.height > 0 && viewport.childCount == 1 && viewport.getChildAt(0).height > viewport.height }
        val location = IntArray(2)
        val beforeScroll = AtomicReference("unavailable")
        val afterScroll = AtomicReference("unavailable")
        fun snapshot(stage: String, requestedDelta: Int): String {
            val viewportPosition = IntArray(2).also(viewport::getLocationInWindow)
            val hostPosition = IntArray(2).also(actionHost::getLocationInWindow)
            val child = viewport.getChildAt(0)
            val margin = child.layoutParams as? ViewGroup.MarginLayoutParams
            val estimatedRange = (child.height + (margin?.topMargin ?: 0) + (margin?.bottomMargin ?: 0) -
                (viewport.height - viewport.paddingTop - viewport.paddingBottom)).coerceAtLeast(0)
            val visible = android.graphics.Rect()
            val visiblePresent = actionHost.getLocalVisibleRect(visible)
            return "stage=$stage requestedDelta=$requestedDelta scrollX=${viewport.scrollX} scrollY=${viewport.scrollY}" +
                " estimatedRange=$estimatedRange canScrollUp=${viewport.canScrollVertically(-1)}" +
                " canScrollDown=${viewport.canScrollVertically(1)} viewportX=${viewportPosition[0]} viewportY=${viewportPosition[1]}" +
                " viewportWidth=${viewport.width} viewportHeight=${viewport.height} viewportPadTop=${viewport.paddingTop}" +
                " viewportPadBottom=${viewport.paddingBottom} childHeight=${child.height}" +
                " childMarginTop=${margin?.topMargin ?: 0} childMarginBottom=${margin?.bottomMargin ?: 0}" +
                " hostX=${hostPosition[0]} hostY=${hostPosition[1]} hostWidth=${actionHost.width} hostHeight=${actionHost.height}" +
                " hostVisible=$visiblePresent hostVisibleLeft=${visible.left} hostVisibleTop=${visible.top}" +
                " hostVisibleRight=${visible.right} hostVisibleBottom=${visible.bottom}" +
                " viewportAttached=${viewport.isAttachedToWindow} hostAttached=${actionHost.isAttachedToWindow}" +
                " viewportShown=${viewport.isShown} hostShown=${actionHost.isShown}" +
                " viewportWindowFocused=${viewport.hasWindowFocus()} hostWindowFocused=${actionHost.hasWindowFocus()}" +
                " activityWindowFocused=${activity.hasWindowFocus()} viewportFocused=${viewport.hasFocus()} hostFocused=${actionHost.hasFocus()}" +
                " viewportSameWindow=${viewport.windowToken != null && viewport.windowToken == activity.window.decorView.windowToken}" +
                " hostSameWindow=${actionHost.windowToken != null && actionHost.windowToken == viewport.windowToken}" +
                " viewportLayoutRequested=${viewport.isLayoutRequested} childLayoutRequested=${child.isLayoutRequested}" +
                " hostLayoutRequested=${actionHost.isLayoutRequested}"
        }
        compose.runOnUiThread {
            val actionLocation = IntArray(2)
            viewport.getLocationInWindow(location); actionHost.getLocationInWindow(actionLocation)
            val requestedDelta = actionLocation[1] + actionHost.height - (location[1] + viewport.height - 4)
            beforeScroll.set(runCatching { snapshot("before-scrollBy", requestedDelta) }
                .getOrElse { "sampleError=${it.javaClass.simpleName}" })
            viewport.scrollBy(0, requestedDelta)
            afterScroll.set(runCatching { snapshot("after-scrollBy", requestedDelta) }
                .getOrElse { "sampleError=${it.javaClass.simpleName}" })
        }
        viewport.getLocationInWindow(location)
        val actionNode = compose.onNodeWithTag("browser_help_action").fetchSemanticsNode()
        val action = actionNode.boundsInWindow
        try {
            assertTrue("Fixture must place help near the viewport bottom",
                action.bottom <= location[1] + viewport.height && action.bottom >= location[1] + viewport.height - 16)
        } catch (failure: AssertionError) {
            val hostPosition = IntArray(2).also(actionHost::getLocationInWindow)
            val child = viewport.getChildAt(0)
            val summary = "viewportTop=${location[1]}, viewportHeight=${viewport.height}, scrollY=${viewport.scrollY}, " +
                "childHeight=${child.height}, hostTop=${hostPosition[1]}, hostHeight=${actionHost.height}, " +
                "actionTop=${action.top}, actionBottom=${action.bottom}"
            val afterFailure = AtomicReference("unavailable")
            val sampled = runCatching {
                compose.runOnUiThread {
                    afterFailure.set(runCatching {
                        val currentBounds = actionNode.boundsInWindow
                        val position = actionNode.positionInWindow
                        "${snapshot("failure", 0)} nodeAttached=${actionNode.layoutInfo.isAttached}" +
                            " nodeX=${position.x} nodeY=${position.y} nodeWidth=${actionNode.size.width}" +
                            " nodeHeight=${actionNode.size.height} nodeClipLeft=${currentBounds.left}" +
                            " nodeClipTop=${currentBounds.top} nodeClipRight=${currentBounds.right}" +
                            " nodeClipBottom=${currentBounds.bottom}"
                    }.getOrElse { "sampleError=${it.javaClass.simpleName}" })
                }
            }
            if (sampled.isFailure) afterFailure.set("sampleError=${sampled.exceptionOrNull()?.javaClass?.simpleName}")
            throw AssertionError("Viewport fixture diagnostics: $summary [${beforeScroll.get()}] [${afterScroll.get()}] [${afterFailure.get()}]", failure)
        }
        val before = viewport.scrollY
        click(); await { count("browser-help-feedback") == 1 }
        await {
            viewport.getLocationInWindow(location)
            val node = compose.onNodeWithTag("browser-help-feedback").fetchSemanticsNode()
            val bounds = node.boundsInWindow
            bounds.height >= node.size.height && bounds.width >= node.size.width &&
                bounds.top >= location[1] && bounds.bottom <= location[1] + viewport.height
        }
        assertTrue("Unchanged viewport must reveal the feedback", viewport.scrollY > before)
    }
    @Test fun userScrollAfterClickIsNotOverwrittenByLateFailure() {
        val gate = HoldFirst()
        open(factory = gate::create, launcher = { throw ActivityNotFoundException("synthetic") })
        try {
            click(); await { gate.entered.isCompleted }
            val viewport = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
            await { viewport.height > 0 && viewport.childCount == 1 && viewport.getChildAt(0).height > viewport.height }
            val before = viewport.scrollY
            val towardTop = before > 0
            compose.runOnUiThread {
                val pos = IntArray(2).also(viewport::getLocationInWindow)
                val x = pos[0] + viewport.width / 2f
                val start = pos[1] + viewport.height * (if (towardTop) 0.2f else 0.8f)
                val end = pos[1] + viewport.height * (if (towardTop) 0.8f else 0.2f)
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, elapsed: Long, y: Float) {
                    val event = MotionEvent.obtain(down, down + elapsed, action, x, y, 0)
                    try { activity.window.decorView.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0, start)
                send(MotionEvent.ACTION_MOVE, 200, start + (end - start) * 0.35f)
                send(MotionEvent.ACTION_MOVE, 400, end)
                send(MotionEvent.ACTION_MOVE, 1000, end)
                send(MotionEvent.ACTION_UP, 1100, end)
            }
            await { viewport.scrollY != before }
            val userY = viewport.scrollY
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && count("browser-help-feedback") == 1 }
            compose.waitForIdle()
            assertEquals("Late feedback must preserve later user scrolling", userY, viewport.scrollY)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun missingHelpActivityShowsLocalFailureAndAllowsRetry() = expectedFailure(false)
    @Test fun securityFailureShowsLocalFailureAndAllowsRetry() = expectedFailure(true)
}
