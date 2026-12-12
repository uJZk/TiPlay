package com.shilapi.xcertplay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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

/** Real main-page A2UI actions with a synthetic system-settings launcher. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserWifiSettingsActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<ComponentActivity>? = null
    private lateinit var page: BrowserMainSettingsMenu
    private val activity: Activity get() = requireNotNull(controller).get()
    private val launched = CopyOnWriteArrayList<Intent>()
    private val dispatches = AtomicInteger()
    private val editScheduler = BrowserEditTestScheduler()
    private var changes = 0

    @Before fun setup() {
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio", "tiplay_car_bluetooth"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.EXISTING_WIFI)
        AirPlayPersistence.saveManualHotspotSsid(app, "Fixture local")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "local-fixture-password")
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotSecurity.WPA2)
        AirPlayPersistence.saveExistingWifiCredentials(app, "Fixture LAN", "fixture-password")
        BrowserExistingWifiSettings.saveSecurity(app, ManualHotspotSecurity.WPA2)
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
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        launcher: ((Intent) -> Unit)? = null,
        fieldsFactory: ((Activity, ComposeNetworkFieldsState, (Boolean) -> Unit) -> A2uiComposeNetworkFields)? = null,
        waitForWifi: Boolean = true) {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        requireNotNull(controller).setup().visible()
        val chosenFactory = factory ?: { catalog: A2uiCatalog, interceptor: A2uiActionInterceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
        }
        val chosenFields = fieldsFactory ?: { host: Activity, state: ComposeNetworkFieldsState, ready: (Boolean) -> Unit ->
            A2uiComposeNetworkFields(host, NetworkFieldsRole.LAN_FIELDS, state, onReadyChanged = ready)
        }
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, advanced = {}, about = {},
            settingsChanged = { changes++ }, setupOnly = setupOnly, editScheduler = editScheduler,
            lanFieldsFactory = chosenFields,
            wifiSettingsProcessorFactory = chosenFactory, wifiSettingsDispatchObserved = { dispatches.incrementAndGet() },
            openWifiSettings = launcher ?: { launched += it })
        compose.runOnUiThread {
            activity.setContentView(page.view)
            requireNotNull(controller).windowFocusChanged(true)
        }
        await { activity.window.decorView.hasWindowFocus() }
        if (waitForWifi) awaitWifi()
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun awaitWifi() = await {
        count("browser_wifi_settings_action") == 1 && count("network-ssid") == 1 &&
            activity.window.decorView.findViewWithTag<View>("browser_wifi_settings_action")?.isShown == true
    }
    private fun clickWifi() { awaitWifi(); compose.onNodeWithTag("browser_wifi_settings_action").performClick() }
    private fun select(source: BrowserConnectionDraft.Source) {
        val tag = "network-source-${source.name}"
        await { count(tag) == 1 }
        compose.onNodeWithTag(tag).performClick()
        await { page.draft.source == source }
    }

    @Test fun wifiIsUnavailableUntilRealLanFieldsAreReady() {
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        open(waitForWifi = false, fieldsFactory = { host, state, ready ->
            A2uiComposeNetworkFields(host, NetworkFieldsRole.LAN_FIELDS, state, onReadyChanged = ready,
                processorFactory = { catalog ->
                    val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                    object : Processor by actual {
                        override suspend fun collectMessages() {
                            entered.complete(Unit)
                            release.await()
                            actual.collectMessages()
                        }
                    }
                })
        })
        try {
            await { entered.isCompleted }
            val hiddenHost = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_wifi_settings_action"))
            assertFalse("Wi-Fi action must be hidden while LAN fields are not ready", hiddenHost.isShown)
            // A GONE ComposeView may retain a zero-sized semantic node. Try
            // its real, still-attached semantic callback and verify it cannot
            // pass the dispatch gate or open Android settings.
            await {
                val nodes = compose.onAllNodes(hasTestTag("browser_wifi_settings_action")).fetchSemanticsNodes()
                nodes.size == 1 && nodes.single().config.contains(SemanticsActions.OnClick) &&
                    nodes.single().config[SemanticsActions.OnClick].action != null
            }
            val hiddenClick = requireNotNull(compose.onNodeWithTag("browser_wifi_settings_action")
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnUiThread { hiddenClick() }
            assertEquals(0, dispatches.get())
            assertTrue(launched.isEmpty())
            release.complete(Unit)
            awaitWifi(); clickWifi(); await { launched.size == 1 }
            assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
        } finally { release.complete(Unit) }
    }

    @Test fun staleOldReadyFalseCannotHideReplacementLanButton() {
        val callbacks = CopyOnWriteArrayList<(Boolean) -> Unit>()
        open(fieldsFactory = { host, state, ready ->
            callbacks += ready
            A2uiComposeNetworkFields(host, NetworkFieldsRole.LAN_FIELDS, state, onReadyChanged = ready)
        })
        val old = callbacks.single()
        select(BrowserConnectionDraft.Source.LOCAL)
        select(BrowserConnectionDraft.Source.LAN)
        awaitWifi()
        assertTrue(callbacks.size >= 2)
        // Deliver a stale readiness callback captured from the real retired
        // surface after the new surface is ready.
        compose.runOnUiThread { old(false) }
        awaitWifi(); clickWifi(); await { launched.size == 1 }
    }

    @Test fun sameLanSecurityChangeRetiresOldClickButNewClickWorks() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            await { count("network-security") == 1 }
            compose.onNodeWithTag("network-security").performClick()
            await { count("network-security-OPEN") == 1 }
            compose.onNodeWithTag("network-security-OPEN").performClick()
            awaitWifi()
            clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals("Retired generation must not launch again", 1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun realActionOpensSystemWifiInAllFeatureCombinationsWithoutChangingCredentials() {
        open()
        for (car in listOf(false, true)) for (air in listOf(false, true)) {
            compose.runOnUiThread {
                BrowserCarPlaySettings.setDisabled(activity, !car)
                AirPlayReceiverSettings.setDisabled(activity, !air)
                page.refresh()
            }
            awaitWifi()
            val node = compose.onNodeWithTag("browser_wifi_settings_action").fetchSemanticsNode()
            assertEquals(Role.Button, node.config[SemanticsProperties.Role])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            val before = launched.size
            clickWifi(); await { launched.size == before + 1 }
            assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.last().action)
            assertEquals("Fixture LAN", AirPlayPersistence.loadExistingWifiSsid(activity))
            assertEquals("fixture-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
            assertEquals(0, changes)
        }
    }

    @Test fun setupOnlyLanKeepsWifiActionAvailable() {
        open(setupOnly = true)
        clickWifi(); await { launched.size == 1 }
        assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
    }

    private fun failure(denied: Boolean) {
        val attempts = AtomicInteger()
        open(launcher = {
            if (attempts.incrementAndGet() == 1) {
                if (denied) throw SecurityException("synthetic") else throw ActivityNotFoundException("synthetic")
            }
            launched += it
        })
        val original = compose.onNodeWithTag("browser_wifi_settings_action").fetchSemanticsNode().id
        clickWifi(); await { attempts.get() == 1 && count("browser-wifi-settings-feedback") == 1 }
        val button = compose.onNodeWithTag("browser_wifi_settings_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("browser-wifi-settings-feedback").fetchSemanticsNode()
        assertEquals(original, button.id)
        assertTrue("Failure belongs below the actual Wi-Fi action", feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
        await { compose.onAllNodes(hasText(activity.getString(R.string.settings_system_settings_unavailable))).fetchSemanticsNodes().size == 1 }
        assertTrue(launched.isEmpty())
        clickWifi(); await { launched.size == 1 }
        await { count("browser-wifi-settings-feedback") == 0 }
        compose.onNodeWithTag("browser-wifi-settings-feedback").assertDoesNotExist()
        assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
        assertEquals("Fixture LAN", AirPlayPersistence.loadExistingWifiSsid(activity))
        assertEquals("fixture-password", AirPlayPersistence.loadExistingWifiPassphrase(activity))
        assertEquals(0, changes)
    }
    @Test fun missingSystemActivityShowsInlineErrorAndCanRetry() = failure(false)
    @Test fun deniedSystemActivityShowsInlineErrorAndCanRetry() = failure(true)

    @Test fun unexpectedLauncherExceptionPropagatesInsteadOfBeingReportedAsSettingsUnavailable() {
        val failure = IllegalStateException("synthetic unexpected failure")
        val observed = AtomicReference<Throwable?>()
        open(launcher = { throw failure }, factory = { catalog, handler ->
            val catchingBoundary = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = try {
                    handler.onInterceptAction(action)
                } catch (error: Throwable) {
                    observed.set(error)
                    null
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(catchingBoundary))
        })
        clickWifi()
        await { observed.get() != null }
        val thrown = requireNotNull(observed.get())
        assertTrue("Unexpected failure must retain its type", thrown is IllegalStateException)
        assertEquals(failure.message, thrown.message)
        assertTrue("Coroutine recovery may wrap, but must retain the original failure in its cause chain",
            generateSequence(thrown as Throwable?) { it.cause }.any { it === failure })
        compose.onNodeWithTag("browser-wifi-settings-feedback").assertDoesNotExist()
        assertTrue(launched.isEmpty())
    }

    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(all(view.getChildAt(index)))
    }

    @Test @Config(qualifiers = "en-w320dp-h240dp")
    fun failureWithoutUserMovementRevealsFullFeedbackUnderWifiAction() {
        open(launcher = { throw ActivityNotFoundException("synthetic") })
        val viewport = all(activity.window.decorView).filterIsInstance<ScrollView>().single()
        val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("browser_wifi_settings_action"))
        await { viewport.height > 0 && host.height > 0 && viewport.childCount == 1 && viewport.getChildAt(0).height > viewport.height }
        val viewportLocation = IntArray(2)
        val hostLocation = IntArray(2)
        compose.runOnUiThread {
            viewport.getLocationInWindow(viewportLocation)
            host.getLocationInWindow(hostLocation)
            viewport.scrollBy(0, hostLocation[1] + host.height - (viewportLocation[1] + viewport.height - 4))
        }
        viewport.getLocationInWindow(viewportLocation)
        val action = compose.onNodeWithTag("browser_wifi_settings_action").fetchSemanticsNode().boundsInWindow
        assertTrue("Fixture must place the Wi-Fi button near the viewport bottom",
            action.bottom <= viewportLocation[1] + viewport.height && action.bottom >= viewportLocation[1] + viewport.height - 16)
        val before = viewport.scrollY
        clickWifi(); await { count("browser-wifi-settings-feedback") == 1 }
        await {
            viewport.getLocationInWindow(viewportLocation)
            val result = compose.onNodeWithTag("browser-wifi-settings-feedback").fetchSemanticsNode()
            val bounds = result.boundsInWindow
            bounds.height >= result.size.height && bounds.width >= result.size.width &&
                bounds.top >= viewportLocation[1] && bounds.bottom <= viewportLocation[1] + viewport.height
        }
        assertTrue("The unchanged viewport must reveal the feedback", viewport.scrollY > before)
    }

    @Test fun laterRealScrollIsNotUndoneByDelayedFailure() {
        val gate = HoldFirst()
        open(factory = gate::create, launcher = { throw ActivityNotFoundException("synthetic") })
        try {
            clickWifi(); await { gate.entered.isCompleted }
            val viewport = all(activity.window.decorView).filterIsInstance<ScrollView>().single()
            await { viewport.height > 0 && viewport.childCount == 1 && viewport.getChildAt(0).height > viewport.height }
            val before = viewport.scrollY
            val towardTop = before > 0
            compose.runOnUiThread {
                val pos = IntArray(2).also(viewport::getLocationInWindow)
                val x = pos[0] + viewport.width / 2f
                val startY = pos[1] + viewport.height * (if (towardTop) 0.2f else 0.8f)
                val endY = pos[1] + viewport.height * (if (towardTop) 0.8f else 0.2f)
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, elapsed: Long, y: Float) {
                    val event = MotionEvent.obtain(down, down + elapsed, action, x, y, 0)
                    try { activity.window.decorView.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0, startY)
                send(MotionEvent.ACTION_MOVE, 200, startY + (endY - startY) * 0.35f)
                send(MotionEvent.ACTION_MOVE, 400, endY)
                send(MotionEvent.ACTION_MOVE, 1_000, endY)
                send(MotionEvent.ACTION_UP, 1_100, endY)
            }
            await { viewport.scrollY != before }
            val userY = viewport.scrollY
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 && count("browser-wifi-settings-feedback") == 1 }
            compose.waitForIdle()
            assertEquals("Delayed feedback must preserve subsequent user scrolling", userY, viewport.scrollY)
        } finally { gate.release.complete(Unit) }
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

    private data class SavedCredentials(
        val lanName: String, val lanPassword: String, val lanSecurity: ManualHotspotSecurity,
        val localName: String, val localPassword: String, val localSecurity: ManualHotspotSecurity,
    )
    private fun savedCredentials() = SavedCredentials(
        AirPlayPersistence.loadExistingWifiSsid(activity), AirPlayPersistence.loadExistingWifiPassphrase(activity),
        BrowserExistingWifiSettings.loadSecurity(activity), AirPlayPersistence.loadManualHotspotSsid(activity),
        AirPlayPersistence.loadManualHotspotPassphrase(activity), AirPlayPersistence.loadManualHotspotSecurity(activity),
    )
    private fun assertCredentialsUnchanged(before: SavedCredentials) {
        // Do not pass credentials to a JUnit equality formatter on failure.
        assertTrue("LAN and local credential snapshots must remain unchanged", before == savedCredentials())
    }
    private fun editFieldAba(tag: String) {
        val gate = HoldFirst()
        open(factory = gate::create)
        val before = savedCredentials()
        val original = if (tag == "network-ssid") page.draft.externalSsid else page.draft.externalPassword
        try {
            clickWifi(); await { gate.entered.isCompleted }
            await { count(tag) == 1 }
            val intermediate = if (tag == "network-ssid") "Temporary LAN" else "temporary-password"
            compose.onNodeWithTag(tag).performTextReplacement(intermediate)
            await {
                if (tag == "network-ssid") page.draft.externalSsid == intermediate
                else page.draft.externalPassword == intermediate
            }
            compose.onNodeWithTag(tag).performTextReplacement(original)
            await {
                if (tag == "network-ssid") page.draft.externalSsid == original
                else page.draft.externalPassword == original
            }
            // The initial event is still held; a fresh click must not wait for it.
            clickWifi(); await { launched.size == 1 }
            assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals("Retired edit ABA event must not open another screen", 1, launched.size)
            assertCredentialsUnchanged(before)
            compose.runOnUiThread { editScheduler.advance(401) }
            assertCredentialsUnchanged(before)
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
    @Test fun heldClickCannotCrossSsidEditAba() = editFieldAba("network-ssid")
    @Test fun heldClickCannotCrossPasswordEditAba() = editFieldAba("network-password")

    @Test fun pendingValidEditSavesOnItsOwnScheduleRatherThanWifiClick() {
        open()
        val before = savedCredentials()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("Pending valid LAN")
        clickWifi(); await { launched.size == 1 }
        assertCredentialsUnchanged(before)
        assertEquals(0, changes)
        compose.runOnUiThread { editScheduler.advance(401) }
        val after = savedCredentials()
        assertTrue("The scheduled edit must save exactly its intended LAN change",
            after.lanName == "Pending valid LAN" && after.lanPassword == before.lanPassword &&
                after.lanSecurity == before.lanSecurity && after.localName == before.localName &&
                after.localPassword == before.localPassword && after.localSecurity == before.localSecurity)
        assertEquals(1, changes)
    }

    @Test fun invalidPendingEditAndWifiClickDoNotSaveEitherCredentialSet() {
        open()
        val before = savedCredentials()
        await { count("network-ssid") == 1 }
        compose.onNodeWithTag("network-ssid").performTextReplacement("")
        await { page.draft.externalSsid.isEmpty() && page.draft.validationError() != null }
        clickWifi(); await { launched.size == 1 }
        assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
        assertCredentialsUnchanged(before)
        assertEquals(0, changes)
        compose.runOnUiThread { editScheduler.advance(401) }
        assertCredentialsUnchanged(before)
        assertEquals(0, changes)
        assertTrue("Invalid edit must remain in the draft", page.draft.validationError() != null)
    }

    @Test fun programmaticSelectionOnlyDoesNotRetireHeldClick() {
        val gate = HoldFirst()
        open(factory = gate::create)
        val before = savedCredentials()
        try {
            clickWifi(); await { gate.entered.isCompleted }
            await { count("network-ssid") == 1 }
            // This models only programmatic selection, not subsequent user input.
            compose.onNodeWithTag("network-ssid").performSemanticsAction(SemanticsActions.SetSelection) {
                assertTrue(it(0, 1, false))
            }
            await {
                compose.onNodeWithTag("network-ssid").fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange] == TextRange(0, 1)
            }
            assertCredentialsUnchanged(before)
            assertEquals(0, changes)
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launched.size == 1 }
            assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
            compose.runOnUiThread { editScheduler.advance(401) }
            assertCredentialsUnchanged(before)
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun heldClickCannotCrossSecurityModeAba() {
        val gate = HoldFirst()
        open(factory = gate::create)
        val before = savedCredentials()
        try {
            clickWifi(); await { gate.entered.isCompleted }
            for (security in listOf(ManualHotspotSecurity.OPEN, ManualHotspotSecurity.WPA2)) {
                await { count("network-security") == 1 }
                compose.onNodeWithTag("network-security").performClick()
                val option = "network-security-${security.name}"
                await { count(option) == 1 }
                compose.onNodeWithTag(option).performClick()
                await { page.draft.externalSecurity == security }
                awaitWifi()
            }
            // Security selections have their own existing save behavior. Once
            // restored, Wi-Fi navigation must not mutate either credential set.
            assertCredentialsUnchanged(before)
            clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
            assertCredentialsUnchanged(before)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun repeatedClickDispatchesOnlyOnce() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            clickWifi(); assertEquals(1, dispatches.get())
            gate.release.complete(Unit); await { gate.processed.get() == 1 && launched.size == 1 }
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldClickCannotCrossLanSourceAbaButNewClickWorks() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            select(BrowserConnectionDraft.Source.LOCAL)
            select(BrowserConnectionDraft.Source.LAN)
            awaitWifi(); clickWifi()
            try {
                await { launched.size == 1 }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                // Best-effort status only: do not read credentials or query Compose semantics here.
                val state = runCatching {
                    val action = activity.window.decorView.findViewWithTag<View>("browser_wifi_settings_action")
                    "dispatches=${dispatches.get()} processed=${gate.processed.get()} launched=${launched.size} " +
                        "entered=${gate.entered.isCompleted} released=${gate.release.isCompleted} " +
                        "source=${page.draft.source} focus=${activity.window.decorView.hasWindowFocus()} " +
                        "pageAttached=${page.view.isAttachedToWindow} pageShown=${page.view.isShown} " +
                        "actionAttached=${action?.isAttachedToWindow} actionShown=${action?.isShown}"
                }.getOrDefault("unavailable")
                throw AssertionError("Wi-Fi action did not launch after source change: $state", failure)
            }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
            assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun heldClickCannotCrossRealDetachAndFieldsReadyAgain() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            // Detaching the actual host retires the real LAN fields' readiness;
            // reattaching must build a fresh action when the fields become ready.
            compose.runOnUiThread { activity.setContentView(View(activity)) }
            assertFalse("The old page must actually be detached", page.view.isAttachedToWindow)
            assertTrue("No old click may open settings while detached", launched.isEmpty())
            compose.runOnUiThread {
                activity.setContentView(page.view)
                requireNotNull(controller).windowFocusChanged(true)
            }
            await { activity.window.decorView.hasWindowFocus() }
            awaitWifi(); clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldClickCannotCrossHideAndShowButNewClickWorks() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            compose.runOnUiThread { page.view.visibility = View.GONE; page.view.visibility = View.VISIBLE }
            awaitWifi(); clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldClickCannotCrossPauseAndResume() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().resume(); requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun successfulLaunchMaySynchronouslyTransferWindowFocus() {
        open(launcher = { intent ->
            launched += intent
            requireNotNull(controller).windowFocusChanged(false)
        })
        clickWifi(); await { launched.size == 1 }
        assertEquals(Settings.ACTION_WIFI_SETTINGS, launched.single().action)
        await { !activity.window.decorView.hasWindowFocus() }
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
        clickWifi(); await { launched.size == 2 }
        assertEquals(2, launched.count { it.action == Settings.ACTION_WIFI_SETTINGS })
    }

    @Test fun clickAcceptedWithoutWindowFocusCannotReviveAfterFocusReturns() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            clickWifi(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            // The old event remains held while a new focused click is processed.
            clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun oldClickCannotCrossWindowFocusLossAndReturn() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() }
            clickWifi(); await { launched.size == 1 }
            gate.release.complete(Unit); await { gate.processed.get() >= 2 }
            assertEquals(1, launched.size)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun disposedPageAndDestroyedHostRejectHeldClick() {
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickWifi(); await { gate.entered.isCompleted }
            compose.runOnUiThread { page.dispose(); requireNotNull(controller).pause().stop().destroy() }
            controller = null
            gate.release.complete(Unit); await { gate.processed.get() >= 1 }
            assertTrue(launched.isEmpty())
            assertEquals(0, changes)
        } finally { gate.release.complete(Unit) }
    }
}
