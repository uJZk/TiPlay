package com.shilapi.xcertplay

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiDataPath
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.shilapi.xcertplay.host.R
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiPermissionSummaryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: ActivityController<FirstUseActivity>
    private val activity get() = controller.get()
    private val ready get() = activity.getString(R.string.onboarding_permissions_ready)
    private val missingOne get() = activity.getString(R.string.onboarding_permissions_missing, 1)
    private val observedHosts = CopyOnWriteArrayList<Activity>()
    private val observedProcessors = CopyOnWriteArrayList<Processor>()
    private val observedStandaloneSummaries = CopyOnWriteArrayList<A2uiPermissionSummaryView>()
    private val sentSummaries = CopyOnWriteArrayList<Pair<Processor, Any?>>()
    private val sentTypes = CopyOnWriteArrayList<String>()
    private val created = AtomicInteger()
    private val entered = AtomicInteger()
    private val exited = AtomicInteger()

    private fun observedProcessor(catalog: A2uiCatalog, onCreate: (Processor) -> Unit = {},
                                  onEnter: () -> Unit = {}, onExit: () -> Unit = {}): Processor {
        val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
        created.incrementAndGet()
        observedProcessors.add(actual)
        onCreate(actual)
        return object : Processor by actual {
            override fun processMessage(message: A2uiServerToClientMessage) {
                sentTypes.add(message.javaClass.simpleName)
                if (message is A2uiUpdateDataModelMessage && message.path == "/summary")
                    sentSummaries.add(actual to message.value)
                actual.processMessage(message)
            }
            override suspend fun collectMessages() {
                entered.incrementAndGet()
                onEnter()
                try { actual.collectMessages() } finally { exited.incrementAndGet(); onExit() }
            }
        }
    }

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver")) {
            context.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
        val all = BrowserPermissionStatus.runtimeGroups(context).flatMap { it.permissions }.distinct()
        shadowOf(context).grantPermissions(*all.toTypedArray())
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        controller = newController().setup()
    }

    @After fun cleanup() {
        ShadowVpnService.setPrepareResult(null)
        controller.pause().stop().destroy()
    }

    private fun newController(reviewing: Boolean = false): ActivityController<FirstUseActivity> =
        Robolectric.buildActivity(FirstUseActivity::class.java,
            Intent(context, FirstUseActivity::class.java).putExtra(FirstUseActivity.REVIEW, reviewing)).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().permissionSummaryProcessorFactory = { catalog -> observedProcessor(catalog) }
            observedHosts.add(it.get())
        }

    private fun awaitText(text: String) {
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
            }
        } catch (failure: ComposeTimeoutException) {
            val matches = runCatching { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size }.getOrDefault(-1)
            val roots = runCatching { compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().size }.getOrDefault(-1)
            val hostStates = observedHosts.map { host ->
                runCatching {
                    val views = descendants(host.window.decorView).filterIsInstance<ComposeView>().map {
                        "attached=${it.isAttachedToWindow}/composition=${it.hasComposition}/visibility=${it.visibility}"
                    }.toList()
                    "${host.javaClass.simpleName}:finishing=${host.isFinishing}/destroyed=${host.isDestroyed}/views=$views"
                }.getOrDefault("unavailable")
            }
            val firstUseMatches = observedHosts.filterIsInstance<FirstUseActivity>().map { host ->
                runCatching {
                    val field = FirstUseActivity::class.java.getDeclaredField("permissionStatus").apply { isAccessible = true }
                    (field.get(host) as? A2uiPermissionSummaryView)?.text == text
                }.getOrNull()
            }
            val standaloneMatches = observedStandaloneSummaries.map { it.text == text }
            val processorStates = observedProcessors.map { processor ->
                val values = sentSummaries.filter { it.first === processor }
                // The alpha02 implementation exposes these getters at the JVM level;
                // reflection keeps this diagnostic independent of Kotlin internal visibility.
                val modelMatches = processor.activeSurfaces.value.map { surface ->
                    runCatching {
                        val model = surface.javaClass.getMethod("getDataModel").invoke(surface)
                        model.javaClass.getMethod("get", A2uiDataPath::class.java)
                            .invoke(model, A2uiDataPath("/summary")) == text
                    }.getOrNull()
                }
                "summarySent=${values.size}/lastMatches=${values.lastOrNull()?.second?.let { it == text }}" +
                    "/modelMatches=$modelMatches"
            }
            throw AssertionError("summary timeout: matches=$matches roots=$roots hosts=$hostStates " +
                "firstUseMatches=$firstUseMatches standaloneMatches=$standaloneMatches " +
                "created=${created.get()} entered=${entered.get()} exited=${exited.get()} " +
                "activeSurfaceCounts=${observedProcessors.map { it.activeSurfaces.value.size }} " +
                "processorStates=$processorStates messageTypes=$sentTypes", failure)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun assertPrimary(id: Int) {
        val label = activity.getString(id)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("onboarding-primary-action") and hasText(label)).fetchSemanticsNodes().size == 1
        }
    }

    private fun clickPrimary(id: Int) {
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); activity.window.decorView.hasWindowFocus() }
        assertPrimary(id)
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (id == R.string.onboarding_finish)
                activity.isFinishing || compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1
            else shadowOf(activity).lastRequestedPermission != null || shadowOf(activity).peekNextStartedActivity() != null
        }
    }

    private fun refresh() = FirstUseActivity::class.java.getDeclaredMethod("refresh")
        .apply { isAccessible = true }.invoke(activity)

    private fun assertSummaryAtPageTop(expected: String = missingOne) {
        awaitText(expected)
        val field = FirstUseActivity::class.java.getDeclaredField("permissionStatus").apply { isAccessible = true }
        val summary = (field.get(activity) as A2uiPermissionSummaryView).view
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
        val content = scroll.getChildAt(0) as LinearLayout
        val headingText = activity.getString(R.string.onboarding_help)
        val explanationText = activity.getString(R.string.onboarding_permissions_body)
        awaitText(headingText)
        awaitText(explanationText)
        val heading = compose.onNodeWithText(headingText).fetchSemanticsNode()
        val explanation = compose.onNodeWithText(explanationText).fetchSemanticsNode()
        assertSame("The actual summary view is the first page content", summary, content.getChildAt(0))
        assertEquals(0, scroll.scrollY)
        assertTrue(heading.config.contains(SemanticsProperties.Heading))
        val summaryPosition = IntArray(2).also(summary::getLocationInWindow)
        val scrollPosition = IntArray(2).also(scroll::getLocationInWindow)
        assertTrue(summary.height > 0)
        assertTrue(summaryPosition[1] >= scrollPosition[1])
        assertTrue(summaryPosition[1] + summary.height <= heading.boundsInWindow.top)
        assertTrue(heading.boundsInWindow.bottom <= explanation.boundsInWindow.top)
        assertTrue(summaryPosition[1] + summary.height <= scrollPosition[1] + scroll.height)
        assertFalse(activity.isFinishing)
    }

    @Test fun pageSummaryIsFirstInInitialAndReviewFlows() {
        assertSummaryAtPageTop()
        controller.pause().stop().destroy()
        context.getSharedPreferences("tiplay_first_use", 0).edit().putBoolean("setup_completed", true).commit()
        controller = newController(reviewing = true).setup()
        assertSummaryAtPageTop()
        assertTrue(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
    }

    @Test fun actualPermissionResultRefreshesSummaryFromSystemGrant() {
        awaitText(missingOne)
        clickPrimary(R.string.onboarding_grant_missing)
        val request = shadowOf(activity).lastRequestedPermission
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), request.requestedPermissions)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        awaitText(ready)
        assertSummaryAtPageTop(ready)
        compose.onNodeWithText(missingOne).assertDoesNotExist()
        assertPrimary(R.string.onboarding_finish)
        assertFalse(activity.isFinishing)
    }

    @Test fun settingsReturnRefreshesTheSummaryAndKeepsTheNativeFlow() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        context.getSharedPreferences("tiplay_permission_requests", 0).edit()
            .putBoolean(Manifest.permission.BLUETOOTH_CONNECT, true).commit()
        compose.runOnIdle { refresh() }
        awaitText(missingOne)
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("nearby_permission_row"))
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.hasWindowFocus() && row.isAttachedToWindow && row.isShown && row.width > 0 && row.height > 0 &&
                compose.onAllNodes(hasTestTag("onboarding-nearby-action")).fetchSemanticsNodes().size == 1
        }
        compose.runOnUiThread { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
        compose.onNodeWithTag("onboarding-nearby-action").assertIsDisplayed().performClick()
        var launchedIntent: Intent? = null
        var requestCode: Int? = null
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(activity).nextStartedActivityForResult?.let {
                launchedIntent = it.intent
                requestCode = it.requestCode
            }
            launchedIntent != null
        }
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, requireNotNull(launchedIntent).action)
        controller.pause().stop()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        controller.restart().start().resume().visible()
        compose.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(requireNotNull(requestCode), Activity.RESULT_CANCELED, null))
        }
        awaitText(ready)
        assertPrimary(R.string.onboarding_finish)
        assertFalse(activity.isFinishing)
    }

    @Test fun rapidRefreshAndActivityRecreationDisplayLatestSystemState() {
        awaitText(missingOne)
        compose.runOnIdle {
            repeat(20) {
                if (it % 2 == 0) shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
                else shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
                refresh()
            }
            shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
            refresh()
        }
        awaitText(ready)
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        controller = newController().create(saved).start().resume().visible()
        awaitText(ready)
        compose.onNodeWithText(missingOne).assertDoesNotExist()
        assertFalse(activity.isFinishing)
    }

    @Test fun summaryIsPlainTextAndDoesNotReplaceVpnCompletionCheck() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        ShadowVpnService.setPrepareResult(Intent("test.VPN_CONSENT"))
        compose.runOnIdle { refresh() }
        awaitText(ready)
        val config = compose.onNodeWithText(ready).fetchSemanticsNode().config
        assertFalse(config.contains(SemanticsProperties.Heading))
        assertFalse(config.contains(SemanticsProperties.LiveRegion))
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.hasWindowFocus()
        }
        clickPrimary(R.string.onboarding_finish)
        assertFalse(activity.isFinishing)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1 &&
                ShadowDialog.getShownDialogs().any { it.isShowing }
        }
        val dialog = ShadowDialog.getShownDialogs().last { it.isShowing }
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            if (!decor.hasWindowFocus()) {
                val root = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = compose.onAllNodes(hasTestTag("onboarding-missing-confirm")).fetchSemanticsNodes()
            decor.hasWindowFocus() && nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
        compose.onNodeWithTag("onboarding-missing-cancel").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().isEmpty()
        }
        assertFalse(activity.isFinishing)
        assertFalse(context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false))
    }

    @Test fun actualA2uiModelDrivesTextAndNextHostValueWins() {
        val hostController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = hostController.get()
        observedHosts.add(host)
        try {
            lateinit var processor: Processor
            val consumerThread = AtomicReference<Thread>()
            val surface = A2uiPermissionSummaryView(host, processorFactory = { catalog ->
                observedProcessor(catalog, onCreate = { processor = it },
                    onEnter = { consumerThread.set(Thread.currentThread()) })
            })
            observedStandaloneSummaries.add(surface)
            surface.text = "Host state one"
            compose.runOnIdle { host.setContentView(surface.view) }
            awaitText("Host state one")
            assertNotNull("the real A2UI consumer must have started", consumerThread.get())
            assertNotSame("production consumer stays on Dispatchers.Default", Looper.getMainLooper().thread, consumerThread.get())
            val layouts = AtomicInteger()
            val wrongThreadLayouts = AtomicInteger()
            val observer = surface.view.viewTreeObserver
            val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                layouts.incrementAndGet()
                if (Looper.myLooper() !== Looper.getMainLooper()) wrongThreadLayouts.incrementAndGet()
            }
            compose.runOnIdle { observer.addOnGlobalLayoutListener(layoutListener) }
            try {
                processor.processMessage(A2uiUpdateDataModelMessage("permission-summary", "/summary", "Model state"))
                awaitText("Model state") // Positive barrier: the real actor consumed the message and rendered it.
                assertEquals("Host state one", surface.text)
                val beforeLayout = layouts.get()
                compose.runOnIdle { surface.view.requestLayout() }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    layouts.get() > beforeLayout
                }
                assertEquals("Android view layout must run on the main looper", 0, wrongThreadLayouts.get())
                compose.runOnIdle { surface.text = "Host state two" }
                awaitText("Host state two")
                compose.onNodeWithText("Model state").assertDoesNotExist()
            } finally {
                compose.runOnIdle { if (observer.isAlive) observer.removeOnGlobalLayoutListener(layoutListener) }
            }
        } finally {
            compose.runOnIdle {
                try {
                    // Detach the old composition before destroying its Activity.
                    host.setContentView(TextView(host))
                } finally {
                    try { host.finish() }
                    finally { hostController.pause().stop().destroy() }
                }
            }
        }
    }

    @Test fun processorStopsOnDetachAndRestartsOnlyOnceOnReattachment() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        observedHosts.add(host)
        val created = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        try {
            val surface = A2uiPermissionSummaryView(host, processorFactory = { catalog ->
                observedProcessor(catalog, onCreate = { created.incrementAndGet() },
                    onEnter = { entered.incrementAndGet() }, onExit = { exited.incrementAndGet() })
            })
            observedStandaloneSummaries.add(surface)
            surface.text = "Lifecycle summary"
            host.setContentView(surface.view)
            awaitText("Lifecycle summary")
            compose.waitUntil(5_000) { entered.get() == 1 }
            compose.runOnIdle { host.setContentView(TextView(host)) }
            compose.waitUntil(5_000) { exited.get() == 1 }
            compose.runOnIdle { host.setContentView(surface.view) }
            awaitText("Lifecycle summary")
            compose.waitUntil(5_000) { entered.get() == 2 }
            assertEquals(2, created.get())
            compose.runOnIdle { host.setContentView(TextView(host)) }
            compose.waitUntil(5_000) { exited.get() == 2 }
        } finally {
            host.finish()
        }
    }
}
