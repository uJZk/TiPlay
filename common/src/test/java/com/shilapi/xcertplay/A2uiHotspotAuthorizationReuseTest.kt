package com.shilapi.xcertplay

import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsActions
import androidx.lifecycle.lifecycleScope
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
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

/** The phone authorization wrapper uses the shared local A2UI action and never reveals by scrolling. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiHotspotAuthorizationReuseTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }

    @After fun cleanup() {
        if (::controller.isInitialized && !activity.isDestroyed) controller.pause().stop().destroy()
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }
    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1

    private fun captureAction(
        captured: AtomicReference<A2uiEventAction>? = null,
        original: AtomicReference<A2uiActionInterceptor>? = null,
        events: AtomicInteger? = null,
        captureAll: Boolean = false,
    ): (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, interceptor ->
        if (captureAll) original?.set(interceptor) else original?.compareAndSet(null, interceptor)
        val capture = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                if (action is A2uiEventAction) {
                    events?.incrementAndGet()
                    if (captured != null && (captureAll || captured.compareAndSet(null, action))) {
                        if (captureAll) captured.set(action)
                        return null
                    }
                }
                return interceptor.onInterceptAction(action)
            }
        }
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(capture))
    }

    @Test fun aResultBeforeAttachmentIsReplayedAndExplicitlyDismissedUnderTheButton() {
        val dismissed = mutableListOf<Int>()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.SHIZUKU,
            R.string.settings_hotspot_shizuku_allow, canInvoke = { true }, onAction = {}, onDismiss = { message, _ -> dismissed.add(message); Unit })
        compose.runOnUiThread { control.showFeedback(R.string.settings_hotspot_shizuku_denied) }
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("replayed authorization feedback") { activity.hasWindowFocus() && has("hotspot-authorization-feedback") }
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_denied)).assertIsDisplayed()
        val button = compose.onNodeWithTag("hotspot-authorization-action").fetchSemanticsNode().boundsInRoot
        val feedback = compose.onNodeWithTag("hotspot-authorization-feedback").fetchSemanticsNode().boundsInRoot
        assertTrue(feedback.top >= button.bottom)
        compose.runOnUiThread { controller.pause(); controller.resume(); controller.windowFocusChanged(true) }
        await("feedback restored after pause") { has("hotspot-authorization-feedback") }
        compose.onNodeWithText(activity.getString(R.string.settings_hotspot_shizuku_denied)).assertIsDisplayed()
        assertTrue("restoring feedback does not dismiss it", dismissed.isEmpty())
        compose.onNodeWithTag("hotspot-authorization-feedback-dismiss").performClick()
        await("feedback dismissal") { !has("hotspot-authorization-feedback") }
        assertEquals(listOf(R.string.settings_hotspot_shizuku_denied), dismissed)
    }

    @Test fun aQueuedSdkEventFromBeforeFocusLossCannotInvokeTheAction() {
        val captured = AtomicReference<A2uiEventAction>()
        val original = AtomicReference<A2uiActionInterceptor>()
        val replayed = AtomicBoolean()
        val calls = AtomicInteger()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.SHIZUKU,
            R.string.settings_hotspot_shizuku_allow, canInvoke = { true }, onAction = { calls.incrementAndGet() },
            processorFactory = captureAction(captured, original))
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("initial authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("actual SDK event captured") { captured.get() != null }
        compose.runOnUiThread { controller.windowFocusChanged(false); controller.windowFocusChanged(true) }
        await("replacement authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.runOnUiThread {
            activity.lifecycleScope.launch {
                original.get().onInterceptAction(captured.get())
                replayed.set(true)
            }
        }
        await("old event replayed") { replayed.get() }
        assertEquals(0, calls.get())
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("new action delivered") { calls.get() == 1 }
    }

    @Test fun showingTheResultDoesNotScrollThePage() {
        val scroll = ScrollView(activity)
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.VPN,
            R.string.settings_hotspot_vpn_allow, canInvoke = { true }, onAction = {})
        container.addView(android.view.View(activity), LinearLayout.LayoutParams(1, 700))
        container.addView(control.view, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(container)
        compose.runOnUiThread { activity.setContentView(scroll); controller.windowFocusChanged(true) }
        await("authorization button laid out") { has("hotspot-authorization-action") && control.view.height > 0 }
        compose.runOnUiThread { scroll.scrollTo(0, 700) }
        val before = scroll.scrollY
        compose.runOnUiThread { control.showFeedback(R.string.vpn_authorization_granted) }
        await("authorization feedback") { has("hotspot-authorization-feedback") }
        compose.waitForIdle()
        assertEquals("feedback must not move the viewport", before, scroll.scrollY)
    }

    @Test fun pageDisposalRejectsTheQueuedEventWithoutRunningItsAction() {
        val current = AtomicBoolean(true)
        val captured = AtomicReference<A2uiEventAction>()
        val interceptor = AtomicReference<A2uiActionInterceptor>()
        val replayed = AtomicBoolean()
        val calls = AtomicInteger()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.VPN,
            R.string.settings_hotspot_vpn_allow, canInvoke = current::get,
            onAction = { calls.incrementAndGet() }, processorFactory = captureAction(captured, interceptor, captureAll = true))
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("visible authorization") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("SDK event captured") { captured.get() != null }
        current.set(false)
        compose.runOnUiThread {
            activity.lifecycleScope.launch {
                interceptor.get().onInterceptAction(captured.get())
                replayed.set(true)
            }
        }
        await("SDK event replayed") { replayed.get() }
        assertEquals(0, calls.get())
    }

    @Test fun dismissingAnOldResultCannotClearANewerOperationWithTheSameMessage() {
        val dismissed = mutableListOf<Any?>()
        val first = Any()
        val second = Any()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.VPN,
            R.string.settings_hotspot_vpn_allow, canInvoke = { true }, onAction = {},
            onDismiss = { _, lease -> dismissed.add(lease); Unit })
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.runOnUiThread { control.showFeedback(R.string.vpn_authorization_granted, first) }
        await("first result") { has("hotspot-authorization-feedback-dismiss") }
        val oldClick = requireNotNull(compose.onNodeWithTag("hotspot-authorization-feedback-dismiss")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread { control.showFeedback(R.string.vpn_authorization_granted, second); oldClick() }
        assertTrue("the old close action cannot acknowledge a newer operation", dismissed.isEmpty())
        await("new result") { has("hotspot-authorization-feedback-dismiss") }
        compose.onNodeWithTag("hotspot-authorization-feedback-dismiss").performClick()
        assertEquals(1, dismissed.size)
        assertSame(second, dismissed.single())
    }

    @Test fun invalidMethodAtClickCannotDispatchAfterItBecomesValidAgain() {
        val current = AtomicBoolean(true)
        val events = AtomicInteger()
        val calls = AtomicInteger()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.SHIZUKU,
            R.string.settings_hotspot_shizuku_allow, canInvoke = current::get, onAction = { calls.incrementAndGet() },
            processorFactory = captureAction(events = events))
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.runOnUiThread { current.set(false) }
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        compose.runOnUiThread { current.set(true) }
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the rejected click never enters the SDK", 0, events.get())
        assertEquals(0, calls.get())
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("the later valid action") { calls.get() == 1 }
    }

    @Test fun focusLostAtClickCannotEnqueueAnSdkAction() {
        val events = AtomicInteger()
        val calls = AtomicInteger()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.VPN,
            R.string.settings_hotspot_vpn_allow, canInvoke = { true }, onAction = { calls.incrementAndGet() },
            processorFactory = captureAction(events = events))
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        val oldClick = requireNotNull(compose.onNodeWithTag("hotspot-authorization-action")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread { controller.windowFocusChanged(false); oldClick() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a click without window focus must not enter the SDK", 0, events.get())
        assertEquals(0, calls.get())
    }

    @Test fun methodRoundTripRetiresAnAlreadyQueuedSdkEvent() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
        val captured = AtomicReference<A2uiEventAction>()
        val original = AtomicReference<A2uiActionInterceptor>()
        val replayed = AtomicBoolean()
        val calls = AtomicInteger()
        val control = A2uiHotspotAuthorizationView(activity, HotspotAddressMethod.SHIZUKU,
            R.string.settings_hotspot_shizuku_allow,
            canInvoke = { HotspotExtraAddressSettings.method(activity) == HotspotAddressMethod.SHIZUKU },
            onAction = { calls.incrementAndGet() }, processorFactory = captureAction(captured, original))
        compose.runOnUiThread { activity.setContentView(control.view); controller.windowFocusChanged(true) }
        await("authorization action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("accepted SDK event captured") { captured.get() != null }
        compose.runOnUiThread {
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.VPN)
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
        }
        compose.waitForIdle()
        compose.runOnUiThread {
            activity.lifecycleScope.launch {
                original.get().onInterceptAction(captured.get())
                replayed.set(true)
            }
        }
        await("old SDK event replayed") { replayed.get() }
        assertEquals("the old event cannot cross a method round trip", 0, calls.get())
        await("replacement authorization action") { has("hotspot-authorization-action") }
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("the new action works") { calls.get() == 1 }
    }
}
