package com.shilapi.xcertplay

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseVpnTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        ShadowVpnService.setPrepareResult(null)
    }

    private fun open(configure: (FirstUseActivity) -> Unit = {}) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            configure(it.get())
        }.setup()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        // Synchronize Compose recomposition as well as Android main-loop work.
        runCatching { compose.onAllNodes(hasText("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }

    private fun label(granted: Boolean) = activity.getString(R.string.onboarding_usb_vpn) + if (granted) " ✓" else " ✕"
    private fun awaitButton(granted: Boolean = false) = await {
        compose.onAllNodes(hasText(label(granted))).fetchSemanticsNodes().size == 1
    }
    private fun click(granted: Boolean = false) {
        awaitButton(granted)
        compose.onNodeWithText(label(granted)).performClick()
    }
    private fun errorVisible() = compose.onAllNodes(hasText(activity.getString(R.string.vpn_authorization_unavailable)))
        .fetchSemanticsNodes().size == 1

    @Test fun launcherFailureAppearsUnderItsMaterialButtonAndRetryUsesLiveGrant() {
        var granted = false
        var failLaunch = true
        var launches = 0
        open {
            it.prepareVpn = { if (granted) null else Intent("synthetic.vpn.CONSENT") }
            it.launchVpnConsent = { launches++; if (failLaunch) throw ActivityNotFoundException() }
        }
        awaitButton()
        val button = compose.onNodeWithText(label(false)).fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue(button.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        click()
        await { errorVisible() }
        val error = compose.onNodeWithTag("vpn-authorization-error").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, error.config[SemanticsProperties.LiveRegion])
        assertTrue(error.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertFalse(activity.isFinishing)
        failLaunch = false
        click()
        await { launches == 2 && !errorVisible() }
        // Starting the consent activity does not prove that it was granted.
        requireNotNull(controller).pause().resume()
        awaitButton(granted = false)
        granted = true
        requireNotNull(controller).pause().resume()
        awaitButton(granted = true)
        assertFalse(errorVisible())
    }

    @Test fun prepareFailureIsLocalAndSuccessDoesNotLaunchConsent() {
        var failPrepare = true
        var launches = 0
        open {
            it.prepareVpn = { if (failPrepare) throw SecurityException() else null }
            it.launchVpnConsent = { launches++ }
        }
        click()
        await { errorVisible() }
        assertEquals(0, launches)
        assertFalse(activity.isFinishing)
        failPrepare = false
        click()
        awaitButton(granted = true)
        assertFalse(errorVisible())
        assertEquals(0, launches)
    }

    @Test fun realSystemPrepareIntentIsForwardedWithoutTreatingLaunchAsApproval() {
        ShadowVpnService.setPrepareResult(Intent("synthetic.vpn.SYSTEM"))
        var launched: Intent? = null
        val processors = java.util.concurrent.CopyOnWriteArrayList<Processor>()
        val interceptors = java.util.concurrent.CopyOnWriteArrayList<A2uiActionInterceptor>()
        val entered = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val exited = java.util.concurrent.CopyOnWriteArrayList<Int>()
        open { host ->
            host.launchVpnConsent = { intent -> launched = intent }
            host.vpnActionProcessorFactory = { catalog, interceptor ->
                val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor))
                val generation = processors.size
                processors.add(actual)
                interceptors.add(interceptor)
                object : Processor by actual {
                    override suspend fun collectMessages() {
                        entered.add(generation)
                        try { actual.collectMessages() } finally { exited.add(generation) }
                    }
                }
            }
        }
        click()
        await { launched != null }
        assertEquals("synthetic.vpn.SYSTEM", launched?.action)
        awaitButton(granted = false)
        ShadowVpnService.setPrepareResult(null)
        requireNotNull(controller).pause().resume()
        try {
            awaitButton(granted = true)
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            // Only collect booleans/counts on timeout; never print labels or model values.
            val control = runCatching {
                FirstUseActivity::class.java.getDeclaredField("vpnButton").apply { isAccessible = true }
                    .get(activity) as? A2uiVpnAuthorizationView
            }.getOrNull()
            val labelMatches = runCatching {
                val field = requireNotNull(control)
                field.javaClass.getDeclaredMethod("getLabel").apply { isAccessible = true }.invoke(field) == label(true)
            }.getOrNull()
            val binding = runCatching {
                val field = requireNotNull(control)
                field.javaClass.getDeclaredField("binding").apply { isAccessible = true }.get(field)
            }.getOrNull()
            // Interceptor tokens are compiler-generated implementation details. If unavailable,
            // report unknown rather than assuming the latest surface belongs to the active binding.
            val boundGeneration = if (binding == null) null else interceptors.indexOfFirst { interceptor ->
                runCatching {
                    interceptor.javaClass.getDeclaredField("\$token").apply { isAccessible = true }
                        .get(interceptor) === binding
                }.getOrDefault(false)
            }.takeIf { it >= 0 }
            val content = runCatching {
                val field = requireNotNull(control)
                field.javaClass.getDeclaredField("content").apply { isAccessible = true }
                    .get(field) as androidx.compose.ui.platform.ComposeView
            }.getOrNull()
            val surfaces = processors.mapIndexedNotNull { generation, processor ->
                processor.activeSurfaces.value.singleOrNull()?.let { generation to it }
            }
            val latest = surfaces.lastOrNull()
            val modelMatches = runCatching {
                val surface = requireNotNull(latest).second
                val model = surface.javaClass.getMethod("getDataModel").invoke(surface)
                val getter = model.javaClass.methods.first { it.name == "get" && it.parameterCount == 1 }
                getter.invoke(model, androidx.a2ui.model.protocol.A2uiDataPath("/label")) == label(true)
            }.getOrNull()
            val oldNodes = runCatching { compose.onAllNodes(hasText(label(false))).fetchSemanticsNodes().size }.getOrNull()
            val currentNodes = runCatching { compose.onAllNodes(hasText(label(true))).fetchSemanticsNodes().size }.getOrNull()
            val generation = latest?.first
            val prepared = runCatching { activity.prepareVpn() == null }.getOrNull()
            throw AssertionError("VPN status did not refresh: prepareGranted=$prepared hostLabelMatches=$labelMatches " +
                "visibleOldNodes=$oldNodes visibleCurrentNodes=$currentNodes processors=${processors.size} " +
                "activeSurfaces=${surfaces.size} latestCollectorEntered=${generation?.let { it in entered }} " +
                "latestCollectorExited=${generation?.let { it in exited }} latestModelMatches=$modelMatches " +
                "hostResumed=${activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)} " +
                "bindingPresent=${binding != null} bindingIsLatest=${boundGeneration?.let { it == generation }} " +
                "controlAttached=${control?.view?.isAttachedToWindow} " +
                "controlShown=${control?.view?.isShown} contentAttached=${content?.isAttachedToWindow} " +
                "contentShown=${content?.isShown} contentHasComposition=${content?.hasComposition}", failure)
        }
    }

    private class DelayedAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val created = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            created.incrementAndGet()
            val delay = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = withContext(NonCancellable) {
                    if (!entered.isCompleted) { entered.complete(Unit); release.await() }
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delay))
        }
    }

    @Test fun queuedActionCannotCrossPauseResumeButNewClickWorks() {
        val delayed = DelayedAction()
        var launches = 0
        open {
            it.prepareVpn = { Intent("synthetic.vpn.CONSENT") }
            it.launchVpnConsent = { launches++ }
            it.vpnActionProcessorFactory = delayed::create
        }
        try {
            click()
            await { delayed.entered.isCompleted }
            requireNotNull(controller).pause().resume()
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertEquals(0, launches)
            await { delayed.created.get() >= 2 }
            click()
            await { launches == 1 }
        } finally { delayed.release.complete(Unit) }
    }

    @Test fun queuedActionCannotCrossHiddenVisiblePeriod() {
        val delayed = DelayedAction()
        var launches = 0
        open {
            it.prepareVpn = { Intent("synthetic.vpn.CONSENT") }
            it.launchVpnConsent = { launches++ }
            it.vpnActionProcessorFactory = delayed::create
        }
        try {
            click()
            await { delayed.entered.isCompleted }
            val field = FirstUseActivity::class.java.getDeclaredField("vpnButton").apply { isAccessible = true }
            val control = field.get(activity) as A2uiVpnAuthorizationView
            compose.runOnIdle { control.view.visibility = View.GONE; control.view.visibility = View.VISIBLE }
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertEquals(0, launches)
            await { delayed.created.get() >= 2 }
            click()
            await { launches == 1 }
        } finally { delayed.release.complete(Unit) }
    }
}
