package com.shilapi.xcertplay

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Looper
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressVpn
import com.shilapi.xcertplay.network.HotspotAddressVpnService
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

/** Real ActivityResultRegistry and settings rows; only Android VPN preparation is synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w390dp-h844dp", shadows = [
    VpnAuthorizationRegistryTest.PrepareVpn::class,
    HotspotExtraAddressSettingsTest.KeeperProbe::class,
    HotspotExtraAddressSettingsTest.HotspotProbe::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class VpnAuthorizationRegistryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<TestActivity>
    private val activity get() = controller.get()
    private var disposePage: (() -> Unit)? = null
    private lateinit var refresh: () -> Unit
    private val hints = mutableMapOf<String, String?>()

    class TestActivity : ComponentActivity() {
        var rejectLaunch = false
        var returnThenThrow = false
        override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
            if (rejectLaunch) throw ActivityNotFoundException("synthetic")
            if (returnThenThrow) {
                PrepareVpn.granted = true
                check(activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, null))
                throw ActivityNotFoundException("synthetic after result")
            }
            super.startActivityForResult(intent, requestCode, options)
        }
    }

    class FailingServiceApplication : Application() {
        var rejectVpnService = false
        var vpnServiceStarts = 0
        override fun startService(service: Intent): ComponentName? {
            if (service.action == HotspotAddressVpnService.ACTION_START) {
                vpnServiceStarts++
                if (rejectVpnService) throw SecurityException("synthetic service start failure")
            }
            return super.startService(service)
        }
    }

    @Implements(VpnService::class)
    class PrepareVpn {
        companion object {
            @Volatile var granted = false
            @Volatile var unavailable = false
            @Volatile var conflictDuringPrepare = false
            val calls = AtomicInteger()
            @JvmStatic @Implementation fun prepare(context: Context): Intent? {
                calls.incrementAndGet()
                if (unavailable) throw SecurityException("synthetic")
                if (conflictDuringPrepare) {
                    HotspotExtraAddressSettingsTest.VpnProbe.conflict = HotspotAddressVpn.Conflict.OTHER_VPN
                    HotspotExtraAddressSettingsTest.VpnProbe.startState = HotspotAddressVpn.State.OtherVpn
                }
                return if (granted) null else Intent("synthetic.vpn.CONSENT")
            }
        }
    }

    @Before fun setup() {
        PrepareVpn.granted = false; PrepareVpn.unavailable = false; PrepareVpn.conflictDuringPrepare = false; PrepareVpn.calls.set(0)
        HotspotExtraAddressSettingsTest.KeeperProbe.reset()
        HotspotAddressVpn.stop()
        controller = Robolectric.buildActivity(TestActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.VPN)
        publishVpn(HotspotAddressVpn.State.Revoked)
    }

    @After fun cleanup() {
        compose.runOnUiThread { disposePage?.invoke(); disposePage = null }
        if (::controller.isInitialized && !activity.isDestroyed) controller.pause().stop().destroy()
        HotspotAddressVpn.stop()
        HotspotExtraAddressSettingsTest.KeeperProbe.reset()
    }

    private fun publishVpn(state: HotspotAddressVpn.State) {
        val publish = HotspotAddressVpn::class.java.declaredMethods.single { it.name.startsWith("publish") }
        publish.isAccessible = true
        publish.invoke(HotspotAddressVpn, state)
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1

    private fun openPage() {
        val parent = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        compose.runOnUiThread {
            refresh = BrowserSettingsMenu.addHotspotAddress(parent, activity,
                newHintReporter = { { key, message -> hints[key] = message } },
                onAuthorizationCleanup = { disposePage = it })
            activity.setContentView(parent)
            controller.windowFocusChanged(true)
        }
        await("VPN action") { activity.hasWindowFocus() && has("hotspot-authorization-action") }
    }

    private fun beginConsent(): Int {
        compose.onNodeWithTag("hotspot-authorization-action").assertIsDisplayed().performClick()
        var requestCode: Int? = null
        await("system consent launched") {
            shadowOf(activity).nextStartedActivityForResult?.let {
                assertEquals("synthetic.vpn.CONSENT", it.intent.action)
                requestCode = it.requestCode
            }
            requestCode != null
        }
        return requireNotNull(requestCode)
    }

    private fun deliver(requestCode: Int, resultCode: Int) = compose.runOnUiThread {
        assertTrue(activity.activityResultRegistry.dispatchResult(requestCode, resultCode, null))
    }

    private fun assertBelow(resource: Int) {
        await("local authorization result") { has("hotspot-authorization-feedback") }
        compose.onNodeWithText(activity.getString(resource)).assertIsDisplayed()
        val button = compose.onNodeWithTag("hotspot-authorization-action").fetchSemanticsNode().boundsInRoot
        val message = compose.onNodeWithTag("hotspot-authorization-feedback").fetchSemanticsNode().boundsInRoot
        assertTrue(message.top >= button.bottom)
    }

    @Test fun actualRegistryResultSurvivesSettingsRowsRefreshAndReportsRealPermission() {
        openPage()
        val request = beginConsent()
        assertEquals("retry publishes consent-needed synchronously", HotspotAddressVpn.State.NeedsConsent, HotspotAddressVpn.state)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsNotEnabled()
        compose.runOnUiThread { refresh() }
        await("rebound authorization action") { has("hotspot-authorization-action") }
        PrepareVpn.granted = true
        deliver(request, Activity.RESULT_CANCELED) // The actual permission, not the result code, is authoritative.
        assertBelow(R.string.vpn_authorization_granted)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsNotEnabled()
        compose.runOnUiThread { publishVpn(HotspotAddressVpn.State.Failed("synthetic")) }
        await("independent VPN failure remains at page level") {
            hints["method"] == activity.getString(R.string.settings_hint_vpn_failed)
        }
        compose.onNodeWithText(activity.getString(R.string.vpn_authorization_granted)).assertIsDisplayed()
    }

    @Test fun denialUsesActualPermissionAndAllowsRetry() {
        openPage()
        val request = beginConsent()
        deliver(request, Activity.RESULT_OK) // RESULT_OK cannot manufacture permission.
        assertBelow(R.string.vpn_authorization_not_granted)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsEnabled()
    }

    @Test fun alreadyAuthorizedDoesNotLaunchSystemConsent() {
        PrepareVpn.granted = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        assertBelow(R.string.vpn_authorization_granted)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test @Config(application = FailingServiceApplication::class)
    fun grantedPermissionAndServiceStartFailureRemainIndependent() {
        PrepareVpn.granted = true
        (activity.application as FailingServiceApplication).rejectVpnService = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        assertBelow(R.string.vpn_authorization_granted)
        await("service failure remains at page level") {
            hints["method"] == activity.getString(R.string.settings_hint_vpn_failed)
        }
        assertEquals("one button tap must not retry a failed service automatically", 1,
            (activity.application as FailingServiceApplication).vpnServiceStarts)
        assertTrue(HotspotAddressVpn.state is HotspotAddressVpn.State.Failed)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test @Config(application = FailingServiceApplication::class)
    fun newlyGrantedConsentStartsTheTunnelOnce() {
        openPage()
        val request = beginConsent()
        assertEquals(0, (activity.application as FailingServiceApplication).vpnServiceStarts)
        PrepareVpn.granted = true
        deliver(request, Activity.RESULT_OK)
        assertBelow(R.string.vpn_authorization_granted)
        assertEquals(1, (activity.application as FailingServiceApplication).vpnServiceStarts)
    }

    @Test fun prepareFailureIsVisibleAndNeverClaimedAsPermissionOrDenial() {
        PrepareVpn.unavailable = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        assertBelow(R.string.settings_hotspot_vpn_permission_check_failed)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsEnabled()
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test fun permissionCheckFailureAfterSystemReturnRemainsAnError() {
        openPage()
        val request = beginConsent()
        PrepareVpn.unavailable = true
        deliver(request, Activity.RESULT_OK)
        assertBelow(R.string.settings_hotspot_vpn_permission_check_failed)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsEnabled()
    }

    @Test fun failureToLaunchSystemConsentIsReportedBelowTheButton() {
        activity.rejectLaunch = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        assertBelow(R.string.settings_hotspot_vpn_no_consent_screen)
        compose.onNodeWithTag("hotspot-authorization-action").assertIsEnabled()
    }

    @Test fun aSynchronousSystemResultIsNotOverwrittenByALaterLaunchException() {
        activity.returnThenThrow = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        assertBelow(R.string.vpn_authorization_granted)
        assertFalse(compose.onAllNodes(androidx.compose.ui.test.hasText(
            activity.getString(R.string.settings_hotspot_vpn_no_consent_screen))).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun changingMethodDoesNotDeliverAnEarlierRequestToTheNewAttempt() {
        openPage()
        val oldRequest = beginConsent()
        compose.runOnUiThread {
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.SHIZUKU)
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.VPN)
        }
        await("new action after method round trip") {
            has("hotspot-authorization-action") && !has("hotspot-authorization-feedback")
        }
        val newRequest = beginConsent()
        assertNotEquals(oldRequest, newRequest)
        deliver(oldRequest, Activity.RESULT_OK)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(has("hotspot-authorization-feedback"))
        compose.onNodeWithTag("hotspot-authorization-action").assertIsNotEnabled()
        PrepareVpn.granted = true
        deliver(newRequest, Activity.RESULT_OK)
        assertBelow(R.string.vpn_authorization_granted)
    }

    @Test fun aDisposedPageDoesNotReceiveAResultOrChangeTheNewPage() {
        openPage()
        val oldRequest = beginConsent()
        compose.runOnUiThread { disposePage?.invoke(); disposePage = null }
        publishVpn(HotspotAddressVpn.State.Revoked)
        openPage()
        val newRequest = beginConsent()
        assertNotEquals(oldRequest, newRequest)
        deliver(oldRequest, Activity.RESULT_CANCELED)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(has("hotspot-authorization-feedback"))
        PrepareVpn.granted = true
        deliver(newRequest, Activity.RESULT_OK)
        assertBelow(R.string.vpn_authorization_granted)
    }

    @Test @Config(shadows = [HotspotExtraAddressSettingsTest.VpnProbe::class])
    fun syncDetectingAnotherVpnNeverLaunchesConsent() {
        val vpn = HotspotExtraAddressSettingsTest.VpnProbe
        vpn.reset()
        vpn.state = HotspotAddressVpn.State.Revoked
        vpn.startState = HotspotAddressVpn.State.OtherVpn
        openPage()
        val checks = PrepareVpn.calls.get()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("sync detects the conflicting VPN") { vpn.starts.isNotEmpty() }
        assertEquals(HotspotAddressVpn.State.OtherVpn, vpn.state)
        assertEquals("no Android consent is requested after a conflict", checks, PrepareVpn.calls.get())
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        vpn.reset()
    }

    @Test @Config(shadows = [HotspotExtraAddressSettingsTest.VpnProbe::class])
    fun aConflictDiscoveredAfterPrepareDoesNotLaunchConsent() {
        val vpn = HotspotExtraAddressSettingsTest.VpnProbe
        vpn.reset()
        vpn.state = HotspotAddressVpn.State.Revoked
        vpn.startState = HotspotAddressVpn.State.NeedsConsent
        PrepareVpn.conflictDuringPrepare = true
        openPage()
        compose.onNodeWithTag("hotspot-authorization-action").performClick()
        await("the conflict is refreshed") { vpn.state == HotspotAddressVpn.State.OtherVpn }
        assertTrue(vpn.queries.get() > 0)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        vpn.reset()
    }
}
