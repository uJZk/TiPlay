package com.shilapi.xcertplay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/** Synthetic system results exercise the actual ActivityResultRegistry; no VPN is installed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseVpnResultTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private var granted = false
    private var failPrepare = false

    @Before fun setup() {
        AppLocale.save(app, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
    }

    private fun open(configure: (FirstUseActivity) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().prepareVpn = {
                if (failPrepare) throw SecurityException("synthetic")
                if (granted) null else Intent("synthetic.vpn.CONSENT")
            }
            configure(it.get())
        }.setup()
        focusWindow()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        runCatching { compose.onAllNodes(hasText("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }

    private fun label() = activity.getString(R.string.onboarding_usb_vpn) + if (granted) " ✓" else " ✕"

    private fun focusWindow() {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.hasWindowFocus() }
    }

    private fun beginConsent(): Int {
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(label()).performClick()
        var requestCode: Int? = null
        await {
            val started = shadowOf(activity).nextStartedActivityForResult
            if (started != null) {
                assertEquals("synthetic.vpn.CONSENT", started.intent.action)
                requestCode = started.requestCode
            }
            requestCode != null
        }
        return requireNotNull(requestCode)
    }

    private fun deliver(requestCode: Int, resultCode: Int) = compose.runOnUiThread {
        assertTrue(activity.activityResultRegistry.dispatchResult(requestCode, resultCode, null))
    }

    private fun feedback(resource: Int): Boolean =
        compose.onAllNodes(hasText(activity.getString(resource))).fetchSemanticsNodes().size == 1

    private fun assertFeedbackBelowButton(resource: Int) {
        await { feedback(resource) && compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithText(label()).fetchSemanticsNode()
        val message = compose.onNodeWithTag("vpn-authorization-error").fetchSemanticsNode()
        assertTrue(message.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertEquals(LiveRegionMode.Polite, message.config[SemanticsProperties.LiveRegion])
    }

    @Test fun grantDeliveredAfterPauseUsesLiveStatusAndAppearsBelowVpnButton() {
        open()
        val requestCode = beginConsent()
        assertFalse(feedback(R.string.vpn_authorization_granted))
        requireNotNull(controller).pause()
        granted = true
        // Result is delivered through the registry while the lifecycle is paused.
        deliver(requestCode, Activity.RESULT_OK)
        requireNotNull(controller).resume()
        focusWindow()
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }

    @Test fun cancelledConsentReportsCurrentNotGrantedAndAllowsRetry() {
        open()
        val first = beginConsent()
        deliver(first, Activity.RESULT_CANCELED)
        assertFeedbackBelowButton(R.string.vpn_authorization_not_granted)
        val second = beginConsent()
        assertEquals(first, second)
        granted = true
        deliver(second, Activity.RESULT_OK)
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }

    @Test fun repeatedSdkClickWhileConsentIsInFlightDoesNotLaunchAnotherSystemRequest() {
        val entered = AtomicInteger()
        val returned = AtomicInteger()
        open { host ->
            host.vpnActionProcessorFactory = { catalog, handler ->
                val observer = object : A2uiActionInterceptor {
                    override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                        val vpnClick = action is A2uiEventAction && action.surfaceId == "onboarding-vpn" &&
                            action.componentId == "action" && action.eventName == "request_vpn_authorization" &&
                            action.context.isEmpty()
                        if (vpnClick) entered.incrementAndGet()
                        val result = handler.onInterceptAction(action)
                        if (vpnClick) returned.incrementAndGet()
                        return result
                    }
                }
                A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(observer))
            }
        }
        val requestCode = beginConsent()
        await { entered.get() == 1 && returned.get() == 1 }
        compose.onNodeWithText(label()).performClick()
        // Wait for the second real SDK event and the handler's return, not a time-based delay.
        await { entered.get() == 2 && returned.get() == 2 }
        assertNull("an in-flight VPN consent must not launch twice", shadowOf(activity).nextStartedActivityForResult)
        granted = true
        deliver(requestCode, Activity.RESULT_OK)
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
    }

    @Test fun resultCodeDoesNotOverrideActualVpnStatus() {
        open()
        val requestCode = beginConsent()
        // Synthetic disagreement checks status comes from prepareVpn(), not RESULT_OK alone.
        deliver(requestCode, Activity.RESULT_OK)
        assertFeedbackBelowButton(R.string.vpn_authorization_not_granted)
        assertFalse(feedback(R.string.vpn_authorization_granted))
    }

    @Test fun callbackUsesOneVpnSnapshotForButtonAndFeedbackWithinThatRefresh() {
        val callbackPhase = AtomicBoolean(false)
        val probes = AtomicInteger()
        var callbackProbes = -1
        open { host ->
            host.prepareVpn = {
                if (!callbackPhase.get()) Intent("synthetic.vpn.CONSENT")
                else if (probes.incrementAndGet() == 1) null
                else Intent("synthetic.vpn.CONSENT")
            }
        }
        val requestCode = beginConsent()
        compose.runOnUiThread {
            callbackPhase.set(true)
            assertTrue(activity.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, null))
            callbackProbes = probes.get()
        }
        assertEquals("one prepareVpn read in the result callback", 1, callbackProbes)
        val grantedLabel = activity.getString(R.string.onboarding_usb_vpn) + " ✓"
        await {
            feedback(R.string.vpn_authorization_granted) &&
                compose.onAllNodes(hasText(grantedLabel)).fetchSemanticsNodes().size == 1
        }
        val button = compose.onNodeWithText(grantedLabel).fetchSemanticsNode()
        val message = compose.onNodeWithTag("vpn-authorization-error").fetchSemanticsNode()
        assertTrue(message.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertFalse(feedback(R.string.vpn_authorization_not_granted))

        // A later real refresh reads the now-revoked state rather than pinning the old snapshot.
        requireNotNull(controller).pause().resume()
        focusWindow()
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        assertTrue("the later refresh must read the changed state", probes.get() >= 2)
        assertFalse(feedback(R.string.vpn_authorization_granted))
    }

    @Test fun externallyGrantedVpnRefreshDoesNotPretendUserRequestedItHere() {
        open()
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        requireNotNull(controller).pause()
        granted = true
        requireNotNull(controller).resume()
        focusWindow()
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        assertFalse(feedback(R.string.vpn_authorization_granted))
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }

    @Test fun returnedResultSurvivesLostWindowFocusUntilFocusReturns() {
        open()
        val requestCode = beginConsent()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
        granted = true
        deliver(requestCode, Activity.RESULT_OK)
        focusWindow()
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
    }

    @Test fun previouslyGrantedFeedbackDoesNotOutliveExternalRevocation() {
        open()
        val requestCode = beginConsent()
        granted = true
        deliver(requestCode, Activity.RESULT_OK)
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
        requireNotNull(controller).pause()
        granted = false
        requireNotNull(controller).resume()
        focusWindow()
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        assertFalse(feedback(R.string.vpn_authorization_granted))
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }

    @Test fun resultStatusProbeFailureReportsUnavailableRatherThanDenied() {
        open()
        val requestCode = beginConsent()
        failPrepare = true
        deliver(requestCode, Activity.RESULT_OK)
        assertFeedbackBelowButton(R.string.vpn_authorization_unavailable)
        assertFalse(feedback(R.string.vpn_authorization_granted))
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }

    @Test fun synchronousCallbackWinsWhenLauncherThrowsAfterDeliveringIt() {
        open { host ->
            val realLauncher = host.launchVpnConsent
            host.launchVpnConsent = { intent ->
                realLauncher(intent)
                val started = requireNotNull(shadowOf(host).nextStartedActivityForResult)
                granted = true
                assertTrue(host.activityResultRegistry.dispatchResult(started.requestCode, Activity.RESULT_OK, null))
                throw ActivityNotFoundException("synthetic after callback")
            }
        }
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(label()).performClick()
        assertFeedbackBelowButton(R.string.vpn_authorization_granted)
        assertFalse(feedback(R.string.vpn_authorization_unavailable))
    }

    @Test fun synchronousLaunchFailureRemainsLocalAndDoesNotCreateResult() {
        open { it.launchVpnConsent = { throw ActivityNotFoundException("synthetic") } }
        await { compose.onAllNodes(hasText(label())).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(label()).performClick()
        assertFeedbackBelowButton(R.string.vpn_authorization_unavailable)
        requireNotNull(controller).pause().resume()
        assertFalse(feedback(R.string.vpn_authorization_granted))
        assertFalse(feedback(R.string.vpn_authorization_not_granted))
    }
}
