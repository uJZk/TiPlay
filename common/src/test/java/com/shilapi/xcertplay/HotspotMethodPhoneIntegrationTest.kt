package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressBackend
import com.shilapi.xcertplay.network.HotspotAddressVpn
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.network.RootShell
import com.shilapi.xcertplay.network.ShizukuSystem
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Phone main-page integration; service/system boundaries are synthetic Robolectric shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", instrumentedPackages = ["com.shilapi.xcertplay.network"], shadows = [
    HotspotMethodPhoneIntegrationTest.Keeper::class,
    HotspotMethodPhoneIntegrationTest.Vpn::class,
    HotspotMethodPhoneIntegrationTest.HeldRoot::class,
    HotspotExtraAddressSettingsTest.HotspotProbe::class,
    HotspotMethodPhoneIntegrationTest.GatedShizuku::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class HotspotMethodPhoneIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var page: BrowserMainSettingsMenu

    @Before fun setup() {
        Keeper.reset(); Vpn.reset(); HeldRoot.reset(); GatedShizuku.reset()
        HotspotExtraAddressSettingsTest.HotspotProbe.reset()
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        listOf("diplay", "xcertplay_airplay", "tiplay_hotspot_address").forEach {
            activity.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
    }

    @After fun cleanup() {
        HeldRoot.release.countDown()
        GatedShizuku.release.countDown()
        HeldRoot.worker?.join(5_000)
        GatedShizuku.worker?.join(5_000)
        val rootWorkerStillAlive = HeldRoot.worker?.isAlive == true
        val shizukuWorkerStillAlive = GatedShizuku.worker?.isAlive == true
        if (::page.isInitialized) compose.runOnUiThread { page.dispose() }
        if (::controller.isInitialized && !activity.isDestroyed) controller.pause().stop().destroy()
        HotspotExtraAddressCard.rootCheckInProgress.set(false)
        Keeper.reset(); Vpn.reset(); HeldRoot.reset(); GatedShizuku.reset()
        assertFalse("the test root worker must finish before cleanup", rootWorkerStillAlive)
        assertFalse("the test Shizuku worker must finish before cleanup", shizukuWorkerStillAlive)
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }

    private fun boundaryEntered(latch: CountDownLatch): Boolean = try {
        compose.waitUntil(3_000) { shadowOf(Looper.getMainLooper()).idle(); latch.count == 0L }
        true
    } catch (_: androidx.compose.ui.test.ComposeTimeoutException) {
        false
    }

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1
    private fun option(method: HotspotAddressMethod) = "hotspot-method-option:${method.name}"
    private fun feedback(method: HotspotAddressMethod) = "hotspot-method-feedback:${method.name}"

    private fun open(initial: HotspotAddressMethod) {
        HotspotExtraAddressSettings.saveMethod(activity, initial)
        Keeper.running = initial == HotspotAddressMethod.SHIZUKU
        Keeper.state = if (Keeper.running) HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded else HotspotExtraAddressKeeper.State.Off
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
        await("phone settings host and A2UI method entry") {
            activity.window.decorView.hasWindowFocus() && has("hotspot-method-entry")
        }
        val previous = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        // The Compose entry is hosted inside an Android ScrollView, so the
        // Compose semantics tree has no scrollable ancestor for performScrollTo.
        val picker = ReflectionHelpers.getField<A2uiHotspotMethodView>(page, "hotspotMethodControl")
        val scroll = page.view as ScrollView
        await("native method entry is laid out") { picker.view.isAttachedToWindow && picker.view.height > 0 }
        compose.runOnUiThread {
            picker.view.requestRectangleOnScreen(Rect(0, 0, picker.view.width, picker.view.height), true)
        }
        await("native method entry is visible within the page") {
            val entry = Rect()
            val viewport = Rect()
            picker.view.getGlobalVisibleRect(entry) && scroll.getGlobalVisibleRect(viewport) &&
                Rect.intersects(entry, viewport) && entry.width() > 0 && entry.height() > 0
        }
        compose.onNodeWithTag("hotspot-method-entry").assertIsDisplayed().performClick()
        await("actual method dialog") {
            has("hotspot-method-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing && it !in previous } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previous }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("dialog focus and methods") { decor.hasWindowFocus() && HotspotAddressMethod.entries.all { has(option(it)) } }
    }

    private fun tap(method: HotspotAddressMethod) {
        compose.onNodeWithTag(option(method)).performScrollTo().performClick()
    }

    /** Simulates returning to the same Activity; no real system UI or process restart. */
    private fun returnFromSystemWindow(method: HotspotAddressMethod) {
        val sameActivity = activity
        compose.runOnUiThread { controller.pause() }
        assertEquals("host must leave RESUMED for this control", Lifecycle.State.STARTED, sameActivity.lifecycle.currentState)
        compose.runOnUiThread { controller.resume(); controller.windowFocusChanged(true) }
        assertSame("the control must resume the same Activity instance", sameActivity, activity)
        refocusRestoredDialog(method)
    }

    private fun refocusRestoredDialog(method: HotspotAddressMethod) {
        await("restored actual dialog") {
            has("hotspot-method-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("restored dialog window focus and originating method") {
            decor.hasWindowFocus() && has(option(method)) && has(feedback(method))
        }
    }

    private fun expectUnder(method: HotspotAddressMethod, message: Int) {
        await("method result") { has(feedback(method)) }
        compose.onNodeWithTag(feedback(method)).performScrollTo()
        val action = compose.onNodeWithTag(option(method)).fetchSemanticsNode()
        val result = compose.onNodeWithTag(feedback(method)).fetchSemanticsNode()
        assertTrue("result must follow its initiating method", result.positionInWindow.y >=
            action.positionInWindow.y + action.size.height - 1f)
        assertEquals("expected result text", 1, compose.onAllNodes(hasText(activity.getString(message))).fetchSemanticsNodes().size)
    }

    @Test fun leavingShizukuForNormalKeepsWarningBelowTheSelectedMethodAcrossStateUpdates() {
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.NORMAL)
        await("normal method persisted") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.NORMAL }
        expectUnder(HotspotAddressMethod.NORMAL, R.string.settings_hotspot_shizuku_left)
        compose.runOnUiThread { Keeper.publish(HotspotExtraAddressKeeper.State.NoHotspot); Vpn.publish(HotspotAddressVpn.State.Starting) }
        assertTrue("real registered keeper listener must receive state change", Keeper.dispatches.get() > 0)
        assertTrue("real registered VPN listener must receive state change", Vpn.dispatches.get() > 0)
        expectUnder(HotspotAddressMethod.NORMAL, R.string.settings_hotspot_shizuku_left)
        tap(HotspotAddressMethod.SHIZUKU)
        await("later selection retires old result") {
            HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.SHIZUKU &&
                !has(feedback(HotspotAddressMethod.NORMAL))
        }
        assertTrue("a later action must retire the earlier Shizuku warning",
            compose.onAllNodes(hasText(activity.getString(R.string.settings_hotspot_shizuku_left))).fetchSemanticsNodes().isEmpty())
    }

    @Test fun leavingShizukuForVpnPreservesWarningAndKeepsSystemConsentBoundary() {
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.VPN)
        await("vpn method persisted") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.VPN }
        expectUnder(HotspotAddressMethod.VPN, R.string.settings_hotspot_shizuku_left)
        assertTrue("the real method sync must request a VPN start", Vpn.starts.get() > 0)
        compose.runOnUiThread { Keeper.publish(HotspotExtraAddressKeeper.State.NoHotspot); Vpn.publish(HotspotAddressVpn.State.Starting) }
        assertTrue("real registered keeper listener must receive state change", Keeper.dispatches.get() > 0)
        assertTrue("real registered VPN listener must receive state change", Vpn.dispatches.get() > 0)
        expectUnder(HotspotAddressMethod.VPN, R.string.settings_hotspot_shizuku_left)
    }

    @Test fun selectingVpnRequestsSystemConsentOnlyAfterTheChoice() {
        Vpn.state = HotspotAddressVpn.State.NeedsConsent
        Vpn.consent = Intent("test.synthetic.VPN_CONSENT")
        open(HotspotAddressMethod.NORMAL)
        assertNull("opening the chooser must not launch consent", shadowOf(activity).nextStartedActivityForResult)
        tap(HotspotAddressMethod.VPN)
        await("vpn selection persisted") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.VPN }
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("the system consent flow must be requested", started)
        assertEquals("test.synthetic.VPN_CONSENT", started.intent.action)
        assertTrue("VPN service sync must still run", Vpn.starts.get() > 0)
    }

    @Test fun shizukuToVpnWarningSurvivesReturningFromSystemConsent() {
        Vpn.state = HotspotAddressVpn.State.NeedsConsent
        Vpn.consent = Intent("test.synthetic.VPN_CONSENT")
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.VPN)
        await("vpn selection persisted") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.VPN }
        expectUnder(HotspotAddressMethod.VPN, R.string.settings_hotspot_shizuku_left)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("the selected option must launch the system consent flow", started)
        assertEquals("test.synthetic.VPN_CONSENT", started.intent.action)
        returnFromSystemWindow(HotspotAddressMethod.VPN)
        expectUnder(HotspotAddressMethod.VPN, R.string.settings_hotspot_shizuku_left)
        assertEquals(HotspotAddressMethod.VPN, HotspotExtraAddressSettings.method(activity))
    }

    @Test fun shizukuChoiceResultSurvivesReturningFromSystemPermissionPrompt() {
        val probe = GatedShizuku
        probe.running = true
        probe.granted = false
        probe.deniedForGood = false
        open(HotspotAddressMethod.NORMAL)
        assertEquals("opening the chooser must not request Shizuku permission", 0, probe.requests.get())
        tap(HotspotAddressMethod.SHIZUKU)
        await("Shizuku method and real fake-boundary request") {
            HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.SHIZUKU && probe.requests.get() == 1
        }
        expectUnder(HotspotAddressMethod.SHIZUKU, R.string.settings_hotspot_method_selected)
        returnFromSystemWindow(HotspotAddressMethod.SHIZUKU)
        expectUnder(HotspotAddressMethod.SHIZUKU, R.string.settings_hotspot_method_selected)
        assertEquals("resume must not replay the system permission request", 1, probe.requests.get())
    }

    @Test fun pendingRootCanFinishDuringSystemPauseAndReportAfterResume() {
        HeldRoot.answer = RootShell.Result.Done(0, "0")
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.ROOT)
        assertTrue("root request must enter the test boundary", boundaryEntered(HeldRoot.entered))
        assertTrue("root must still be pending before the system pause", HeldRoot.worker?.isAlive == true &&
            HotspotExtraAddressCard.rootCheckInProgress.get())
        compose.runOnUiThread { controller.pause() }
        assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
        assertEquals("the pending choice must not be saved early", HotspotAddressMethod.SHIZUKU,
            HotspotExtraAddressSettings.method(activity))
        HeldRoot.release.countDown()
        HeldRoot.worker?.join(5_000)
        assertFalse("root worker must exit while host is paused", HeldRoot.worker?.isAlive == true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("an accepted root operation must still save while paused", HotspotAddressMethod.ROOT,
            HotspotExtraAddressSettings.method(activity))
        compose.runOnUiThread { controller.resume(); controller.windowFocusChanged(true) }
        refocusRestoredDialog(HotspotAddressMethod.ROOT)
        expectUnder(HotspotAddressMethod.ROOT, R.string.settings_hotspot_method_selected)
    }

    @Test fun obsoleteShizukuCheckDoesNotPromptAfterAnotherMethodIsSelected() {
        GatedShizuku.running = true
        GatedShizuku.granted = false
        GatedShizuku.deniedForGood = false
        GatedShizuku.gateFirstCheck = true
        open(HotspotAddressMethod.NORMAL)
        tap(HotspotAddressMethod.SHIZUKU)
        assertTrue("the old Shizuku check must actually enter its held boundary", boundaryEntered(GatedShizuku.entered))
        assertTrue("the old check must still be held", GatedShizuku.worker?.isAlive == true)
        assertEquals(HotspotAddressMethod.SHIZUKU, HotspotExtraAddressSettings.method(activity))
        assertEquals("a held check must not have requested permission", 0, GatedShizuku.requests.get())
        tap(HotspotAddressMethod.NORMAL)
        await("new method choice persists") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.NORMAL }
        GatedShizuku.release.countDown()
        GatedShizuku.worker?.join(5_000)
        assertFalse("old check must actually complete", GatedShizuku.worker?.isAlive == true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("obsolete check must not request system permission", 0, GatedShizuku.requests.get())
        assertEquals(HotspotAddressMethod.NORMAL, HotspotExtraAddressSettings.method(activity))
        tap(HotspotAddressMethod.SHIZUKU)
        await("new Shizuku choice may request permission") {
            HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.SHIZUKU && GatedShizuku.requests.get() == 1
        }
        expectUnder(HotspotAddressMethod.SHIZUKU, R.string.settings_hotspot_method_selected)
    }

    @Test fun refusedRootLeavesSavedMethodAndReportsUnderRootOption() {
        HeldRoot.answer = RootShell.Result.Unavailable
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.ROOT)
        assertTrue("root request must enter the test system boundary", boundaryEntered(HeldRoot.entered))
        assertEquals(HotspotAddressMethod.SHIZUKU, HotspotExtraAddressSettings.method(activity))
        HeldRoot.release.countDown()
        await("root worker exits") { HeldRoot.worker?.isAlive == false }
        expectUnder(HotspotAddressMethod.ROOT, R.string.settings_hotspot_extra_address_root_refused)
        assertEquals(HotspotAddressMethod.SHIZUKU, HotspotExtraAddressSettings.method(activity))
    }

    @Test fun switchingFromShizukuToRootReportsSuccessButNotTheResidualAddressWarning() {
        HeldRoot.answer = RootShell.Result.Done(0, "0")
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.ROOT)
        assertTrue("root request must enter the test system boundary", boundaryEntered(HeldRoot.entered))
        assertTrue("root request must remain pending before release", HeldRoot.worker?.isAlive == true)
        HeldRoot.release.countDown()
        await("root method persisted") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.ROOT }
        expectUnder(HotspotAddressMethod.ROOT, R.string.settings_hotspot_method_selected)
        assertTrue("root takes over the address and must not show the residual warning",
            compose.onAllNodes(hasText(activity.getString(R.string.settings_hotspot_shizuku_left))).fetchSemanticsNodes().isEmpty())
    }

    @Test fun disposingAttachedPageClosesDialogWithoutCancellingAcceptedRootOperation() {
        HeldRoot.answer = RootShell.Result.Done(0, "0")
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.ROOT)
        assertTrue("root request must enter the test system boundary", boundaryEntered(HeldRoot.entered))
        assertTrue("page must still be attached when it is explicitly disposed", page.view.isAttachedToWindow)
        assertTrue("the accepted root operation must still be pending", HeldRoot.worker?.isAlive == true)
        val oldDialog = ShadowDialog.getShownDialogs().single { it.isShowing }
        compose.runOnUiThread { page.dispose() }
        assertTrue("this verifies disposal without detaching the page", page.view.isAttachedToWindow)
        await("explicit page disposal closes the actual dialog") { !oldDialog.isShowing }
        assertTrue("disposal must not cancel an accepted backend operation", HeldRoot.worker?.isAlive == true)
        val generation = page.javaClass.getDeclaredField("fieldsGeneration").apply { isAccessible = true }
        val afterDispose = generation.getLong(page)
        HeldRoot.release.countDown()
        await("accepted root completes after disposal") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.ROOT }
        assertFalse("disposed page must not resurrect its dialog", oldDialog.isShowing)
        assertEquals("completion must not rebuild a disposed page", afterDispose, generation.getLong(page))
    }

    @Test fun closingDialogDoesNotCancelAcceptedRootOperation() {
        HeldRoot.answer = RootShell.Result.Done(0, "0")
        open(HotspotAddressMethod.SHIZUKU)
        tap(HotspotAddressMethod.ROOT)
        assertTrue("root request must enter the test system boundary", boundaryEntered(HeldRoot.entered))
        assertTrue("root request must still be pending", HeldRoot.worker?.isAlive == true && HotspotExtraAddressCard.rootCheckInProgress.get())
        compose.onNodeWithTag("hotspot-method-close").performClick()
        await("actual dialog closed") { !has("hotspot-method-dialog") }
        assertEquals(HotspotAddressMethod.SHIZUKU, HotspotExtraAddressSettings.method(activity))
        assertTrue("root worker remains pending after close", HeldRoot.worker?.isAlive == true)
        HeldRoot.release.countDown()
        await("accepted root completes") { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.ROOT }
        assertFalse("root owns the address, so leaving-Shizuku warning must not appear", has(feedback(HotspotAddressMethod.ROOT)))
    }

    @Implements(HotspotExtraAddressKeeper::class, isInAndroidSdk = false)
    class Keeper {
        @Implementation fun start(context: Context, address: Inet4Address, eligible: () -> Boolean,
            retryRootDenied: Boolean, backend: HotspotAddressBackend?) { running = true }
        @Implementation fun stop(removeAddress: Boolean) { running = false }
        @Implementation fun checkNow() = Unit
        @Implementation fun getRunning() = running
        @Implementation fun getState() = state
        @Implementation fun getBackendId(): String? = null
        @Implementation fun addListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.add(listener) }
        @Implementation fun removeListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.remove(listener) }
        companion object {
            @Volatile var running = false
            @Volatile var state: HotspotExtraAddressKeeper.State = HotspotExtraAddressKeeper.State.Off
            val dispatches = AtomicInteger()
            private val listeners = CopyOnWriteArrayList<(HotspotExtraAddressKeeper.State) -> Unit>()
            fun publish(next: HotspotExtraAddressKeeper.State) { state = next; listeners.forEach { dispatches.incrementAndGet(); it(next) } }
            fun reset() { running = false; state = HotspotExtraAddressKeeper.State.Off; dispatches.set(0); listeners.clear() }
        }
    }

    @Implements(HotspotAddressVpn::class, isInAndroidSdk = false)
    class Vpn {
        @Implementation fun start(context: Context, address: Inet4Address, retry: Boolean) { starts.incrementAndGet() }
        @Implementation fun stop() = Unit
        @Implementation fun getState() = state
        @Implementation fun getActive() = false
        @Implementation fun getRequested(): Inet4Address? = null
        @Implementation fun consentIntent(context: Context): Intent? = consent
        @Implementation fun conflict(context: Context) = HotspotAddressVpn.Conflict.NONE
        @Implementation fun addListener(listener: (HotspotAddressVpn.State) -> Unit) { listeners.add(listener) }
        @Implementation fun removeListener(listener: (HotspotAddressVpn.State) -> Unit) { listeners.remove(listener) }
        companion object {
            val starts = AtomicInteger()
            val dispatches = AtomicInteger()
            @Volatile var state: HotspotAddressVpn.State = HotspotAddressVpn.State.Off
            @Volatile var consent: Intent? = null
            private val listeners = CopyOnWriteArrayList<(HotspotAddressVpn.State) -> Unit>()
            fun publish(next: HotspotAddressVpn.State) { state = next; listeners.forEach { dispatches.incrementAndGet(); it(next) } }
            fun reset() { starts.set(0); dispatches.set(0); state = HotspotAddressVpn.State.Off; consent = null; listeners.clear() }
        }
    }

    @Implements(RootShell::class, isInAndroidSdk = false)
    class HeldRoot {
        @Implementation fun run(script: String, timeoutMillis: Long): RootShell.Result {
            worker = Thread.currentThread()
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS)) { "root fixture gate timed out" }
            return answer
        }
        companion object {
            var entered = CountDownLatch(1)
            var release = CountDownLatch(1)
            @Volatile var worker: Thread? = null
            @Volatile var answer: RootShell.Result = RootShell.Result.Unavailable
            fun reset() { entered = CountDownLatch(1); release = CountDownLatch(1); worker = null; answer = RootShell.Result.Unavailable }
        }
    }

    @Implements(ShizukuSystem::class, isInAndroidSdk = false)
    class GatedShizuku {
        @Implementation fun running(): Boolean {
            if (gateFirstCheck && Thread.currentThread().name == "tiplay-shizuku-permission" &&
                held.compareAndSet(false, true)) {
                worker = Thread.currentThread()
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "Shizuku fixture gate timed out" }
            }
            return running
        }
        @Implementation fun permissionGranted() = granted
        @Implementation fun permissionDeniedForGood() = deniedForGood
        @Implementation fun requestPermission(): Boolean { requests.incrementAndGet(); return true }
        companion object {
            @Volatile var running = false
            @Volatile var granted = false
            @Volatile var deniedForGood = false
            @Volatile var gateFirstCheck = false
            @Volatile var worker: Thread? = null
            val requests = AtomicInteger()
            private val held = AtomicBoolean()
            var entered = CountDownLatch(1)
            var release = CountDownLatch(1)
            fun reset() {
                running = false; granted = false; deniedForGood = false; gateFirstCheck = false
                worker = null; requests.set(0); held.set(false); entered = CountDownLatch(1); release = CountDownLatch(1)
            }
        }
    }
}
