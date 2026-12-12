package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.node.RootForTest
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressBackend
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Actual phone settings entry and local SDK actions; Android services use test doubles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", shadows = [
    HotspotEndpointPhoneIntegrationTest.CountingKeeper::class,
    HotspotMethodPhoneIntegrationTest.Vpn::class,
    HotspotExtraAddressSettingsTest.HotspotProbe::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class HotspotEndpointPhoneIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var page: BrowserMainSettingsMenu
    private var localEditor: A2uiHotspotEndpointEditor? = null
    private val serverStarts = AtomicInteger()

    @Before fun setup() {
        CountingKeeper.reset()
        HotspotMethodPhoneIntegrationTest.Vpn.reset()
        HotspotExtraAddressSettingsTest.HotspotProbe.reset()
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        listOf("diplay", "xcertplay_airplay", "tiplay_hotspot_address", "tiplay_browser_link").forEach {
            activity.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        AirPlayPersistence.saveRunMode(activity, CarPlayRunMode.PHONE_BROWSER)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        TeslaBrowserLink.resetForTest()
        TeslaBrowserLink.serverFactory = TeslaBrowserLink.ServerFactory { _, _ ->
            serverStarts.incrementAndGet()
            object : TeslaBrowserLink.Server {
                override fun start(): Result<Int> = Result.success(BrowserEndpointSettings.port(activity))
                override fun stop() = Unit
            }
        }
    }

    @After fun cleanup() {
        compose.runOnUiThread { localEditor?.dispose(); localEditor = null }
        if (::page.isInitialized) compose.runOnUiThread { page.dispose() }
        TeslaBrowserLink.resetForTest()
        TeslaBrowserLink.serverFactory = TiPlayTestApplication.noSocketServers
        CarPlayBackgroundSession.clear()
        if (::controller.isInitialized && !activity.isDestroyed) controller.pause().stop().destroy()
        CountingKeeper.reset()
        HotspotMethodPhoneIntegrationTest.Vpn.reset()
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            condition()
        }
    } catch (failure: RuntimeException) {
        // Espresso is a runtime-only transitive dependency of the Compose test
        // artifacts. Match its public exception type without adding it to the
        // compile classpath or changing the treatment of any other exception.
        if (failure.javaClass.name != "androidx.test.espresso.AppNotIdleException") throw failure
        val snapshot = runCatching { windowRootsAfterIdleFailure() }
            .getOrElse { "snapshotUnavailable=${it.javaClass.simpleName}" }
        throw AssertionError("$stage: $snapshot", failure)
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }

    /** Best-effort view state only; never ask Compose to wait for idle again. */
    private fun windowRootsAfterIdleFailure(): String {
        val roots = listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().asSequence()
            .filter { it.isShowing }.mapNotNull { it.window?.decorView }.take(4).toList()
        return roots.mapIndexed { index, view ->
            "window=$index layoutRequested=${view.isLayoutRequested} attached=${view.isAttachedToWindow} " +
                "shown=${view.isShown} width=${view.width} height=${view.height}"
        }.joinToString("; ")
    }

    // Compose's global idler can spin forever on a Robolectric dialog containing a
    // TextField. Read the actual visible windows' semantics after driving frames;
    // keep focus, text and click actions on their real nodes and on the UI thread.
    private fun nodes(matcher: SemanticsMatcher): List<SemanticsNode> {
        var found: List<SemanticsNode> = emptyList()
        compose.runOnUiThread {
            fun views(view: View): Sequence<View> = sequence {
                yield(view)
                if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
            }
            fun descendants(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
                yield(node)
                node.children.forEach { yieldAll(descendants(it)) }
            }
            val windows = listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().asSequence()
                .filter { it.isShowing }.mapNotNull { it.window?.decorView }.toList()
            found = windows.asSequence().flatMap(::views).filter { it.isShown }.filterIsInstance<RootForTest>()
                .flatMap { root ->
                    root.measureAndLayoutForTest()
                    descendants(root.semanticsOwner.rootSemanticsNode)
                }.filter { matcher.matches(it) }.toList()
        }
        return found
    }

    private inner class TestNode(private val matcher: SemanticsMatcher) {
        fun fetchSemanticsNode(): SemanticsNode = nodes(matcher).single()
        fun assertIsDisplayed(): TestNode {
            val node = fetchSemanticsNode()
            val bounds = node.boundsInWindow
            assertTrue("node is attached, placed and has visible bounds", (node.root as View).isShown &&
                node.layoutInfo.isPlaced && bounds.width > 0 && bounds.height > 0)
            return this
        }
        fun performClick() {
            compose.runOnUiThread {
                val action = requireNotNull(fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.action)
                assertTrue("click must be accepted", action())
            }
        }
        fun performTextReplacement(value: String) {
            compose.runOnUiThread {
                val node = fetchSemanticsNode()
                assertTrue("input must accept focus", requireNotNull(node.config.getOrNull(SemanticsActions.RequestFocus)?.action)())
                assertTrue("input must accept text", requireNotNull(node.config.getOrNull(SemanticsActions.SetText)?.action)(AnnotatedString(value)))
            }
        }
    }
    private fun nodeTag(tag: String) = TestNode(hasTestTag(tag))
    private fun nodeText(value: String) = TestNode(hasText(value))
    private fun has(tag: String) = nodes(hasTestTag(tag)).size == 1
    private fun text(value: String) = nodes(hasText(value)).size

    private fun open(method: HotspotAddressMethod) {
        HotspotExtraAddressSettings.saveMethod(activity, method)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
        await("phone entry") { activity.window.decorView.hasWindowFocus() && has("hotspot-endpoint-entry") }
        val row = requireNotNull(activity.window.decorView.findViewWithTag<View>("hotspot_endpoint_entry"))
        val scroll = page.view as ScrollView
        await("address entry attached") { row.isAttachedToWindow && row.height > 0 }
        await("address entry visible") {
            compose.runOnUiThread {
                val target = Rect(0, 0, row.width, row.height)
                scroll.offsetDescendantRectToMyCoords(row, target)
                scroll.scrollTo(0, (target.bottom - scroll.height + scroll.paddingBottom).coerceAtLeast(0))
            }
            val bounds = Rect(); val viewport = Rect()
            row.getGlobalVisibleRect(bounds) && scroll.getGlobalVisibleRect(viewport) && Rect.intersects(bounds, viewport)
        }
        val previous = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        nodeTag("hotspot-endpoint-entry").assertIsDisplayed().performClick()
        await("address editor opens") {
            has("hotspot-endpoint-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing && it !in previous } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previous }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("editor focus and save") { decor.hasWindowFocus() && has("hotspot-endpoint-input") && has("hotspot-endpoint-save") }
    }

    private fun enter(value: String) {
        nodeTag("hotspot-endpoint-input").performTextReplacement(value)
        await("input change is rendered and retires previous feedback") {
            val input = nodes(hasTestTag("hotspot-endpoint-input")).singleOrNull()
            input?.config?.getOrNull(SemanticsProperties.EditableText)?.text == value && !has("hotspot-endpoint-feedback")
        }
    }
    private fun save() = nodeTag("hotspot-endpoint-save").performClick()

    private fun retainedSaveAction(): () -> Unit {
        // The Compose click wrapper itself becomes invalid after detachment.
        // Hold the editor's actual operation to check its stale-session guard.
        val editor = requireNotNull(ReflectionHelpers.getField<A2uiHotspotEndpointEditor?>(page, "endpointControl"))
        val session = requireNotNull(ReflectionHelpers.getField<Any?>(editor, "session"))
        val dialog = requireNotNull(ReflectionHelpers.getField<Any?>(editor, "dialog"))
        val save = editor.javaClass.declaredMethods.single { it.name == "save" && it.parameterCount == 2 }
        save.isAccessible = true
        return { save.invoke(editor, session, dialog); Unit }
    }

    private fun expectUnder(message: Int) {
        try {
            await("inline save result") {
                nodes(hasTestTag("hotspot-endpoint-feedback")).singleOrNull()?.config
                    ?.getOrNull(SemanticsProperties.Text)?.any { it.text == activity.getString(message) } == true
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val feedback = nodes(hasTestTag("hotspot-endpoint-feedback"))
                .map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { text -> text.text } }
            throw AssertionError("expected=${activity.getString(message)} actual=$feedback server=${TeslaBrowserLink.state}", failure)
        }
        nodeTag("hotspot-endpoint-feedback").assertIsDisplayed()
        val button = nodeTag("hotspot-endpoint-save").fetchSemanticsNode()
        val feedback = nodeTag("hotspot-endpoint-feedback").fetchSemanticsNode()
        assertTrue("result follows its Save button", feedback.positionInWindow.y >=
            button.positionInWindow.y + button.size.height - 1f)
    }

    private fun failPortReadAfterAddressWrite() {
        val savedPort = BrowserEndpointSettings.port(activity)
        enter("169.254.16.17:8181")
        val action = requireNotNull(nodeTag("hotspot-endpoint-save")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        // Synthetic wrong type fails the second preference read after the address
        // write. Restore the test preference before the next UI turn.
        compose.runOnUiThread {
            val prefs = activity.getSharedPreferences("tiplay_browser_link", Context.MODE_PRIVATE)
            prefs.edit().putString("listen_port", "invalid-test-type").commit()
            try { action() } finally { prefs.edit().putInt("listen_port", savedPort).commit() }
        }
        expectUnder(R.string.settings_hotspot_endpoint_partial_failure)
        assertEquals("169.254.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals(savedPort, BrowserEndpointSettings.port(activity))
    }

    @Test fun browserLinkHeadingUsesComposeHeadingSemanticsAfterRefresh() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {}, {},
            editScheduler = BrowserEditTestScheduler())
        compose.runOnUiThread { activity.setContentView(page.view); controller.windowFocusChanged(true) }
        val title = activity.getString(R.string.settings_tesla_browser)
        await("browser heading appears") { text(title) == 1 }
        assertTrue(nodeText(title).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        compose.runOnUiThread { page.refresh() }
        await("browser heading remains after refresh") { text(title) == 1 }
        assertTrue(nodeText(title).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }

    @Test fun partialWriteReportsFailureAndExplicitRetryCompletesPendingChanges() {
        open(HotspotAddressMethod.ROOT)
        CountingKeeper.starts.set(0)
        failPortReadAfterAddressWrite()
        assertEquals("169.254.16.17:8181",
            nodeTag("hotspot-endpoint-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("169.254.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals("explicit retry applies the pending address", 1, CountingKeeper.starts.get())
    }

    @Test fun partialWriteWarningAndPendingWorkSurviveCloseAndReopenUntilSave() {
        open(HotspotAddressMethod.ROOT)
        CountingKeeper.starts.set(0)
        failPortReadAfterAddressWrite()
        nodeText(activity.getString(R.string.close)).performClick()
        await("partial save remains visible at the original entry") { has("hotspot-endpoint-entry-feedback") }
        assertEquals(1, text(activity.getString(R.string.settings_hotspot_endpoint_partial_failure)))
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        val previous = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        nodeTag("hotspot-endpoint-entry").performClick()
        await("editor reopens") {
            has("hotspot-endpoint-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing && it !in previous } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previous }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("reopened editor keeps its warning") { has("hotspot-endpoint-feedback") }
        assertTrue(text(activity.getString(R.string.settings_hotspot_endpoint_partial_failure)) >= 1)
        assertEquals("opening must not retry pending work", 0, CountingKeeper.starts.get())
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("only explicit Save retries the pending address", 1, CountingKeeper.starts.get())
        nodeText(activity.getString(R.string.cancel)).performClick()
        await("editor closes after successful retry") { !has("hotspot-endpoint-dialog") }
        assertFalse(has("hotspot-endpoint-entry-feedback"))
    }

    @Test fun portNotificationFailureSurvivesCloseAndRequiresExplicitSaveToRetry() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var notifications = 0
        val editor = A2uiHotspotEndpointEditor(activity, host, notifyPortChanged = {
            notifications += 1
            if (notifications == 1) throw IllegalStateException("synthetic notification failure")
            TeslaBrowserLink.onPortChanged()
        }) { }
        localEditor = editor
        compose.runOnUiThread {
            host.addView(editor.row("Edit address"))
            activity.setContentView(host)
            controller.windowFocusChanged(true)
        }
        await("local endpoint entry") { has("hotspot-endpoint-entry") }
        fun openLocalEditor() {
            val previous = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
            nodeTag("hotspot-endpoint-entry").performClick()
            await("local editor opens") {
                has("hotspot-endpoint-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing && it !in previous } == 1
            }
            val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previous }.window).decorView
            compose.runOnUiThread {
                controller.windowFocusChanged(false)
                val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
            await("local editor is focused") { decor.hasWindowFocus() && has("hotspot-endpoint-input") }
        }
        TeslaBrowserLink.start(activity)
        assertTrue("fake server starts", TeslaBrowserLink.awaitIdle())
        val address = HotspotExtraAddressSettings.address(activity)
        openLocalEditor()
        enter("${address.hostAddress}:8181")
        save(); expectUnder(R.string.settings_hotspot_endpoint_partial_failure)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals(address, HotspotExtraAddressSettings.address(activity))
        assertEquals(1, notifications)
        nodeText(activity.getString(R.string.close)).performClick()
        await("entry retains partial warning") { has("hotspot-endpoint-entry-feedback") }
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        openLocalEditor()
        await("reopened editor retains partial warning") { has("hotspot-endpoint-feedback") }
        assertEquals("reopening does not retry", 1, notifications)
        save()
        await("retry dispatches the port notification") { notifications == 2 }
        expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("only explicit Save retries the port notification", 2, notifications)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals(address, HotspotExtraAddressSettings.address(activity))
        assertTrue("fake server settles", TeslaBrowserLink.awaitIdle())
        assertEquals(8181, (TeslaBrowserLink.state as TeslaBrowserLink.State.Listening).port)
    }

    @Test fun savedPortDifferentFromLiveListenerWarnsAndOnlySaveRequestsRebind() {
        TeslaBrowserLink.start(activity)
        assertTrue("fake server starts", TeslaBrowserLink.awaitIdle())
        val originalPort = (TeslaBrowserLink.state as TeslaBrowserLink.State.Listening).port
        assertTrue(BrowserEndpointSettings.savePort(activity, 8181))
        assertNotEquals(8181, originalPort)
        val starts = serverStarts.get()
        open(HotspotAddressMethod.ROOT)
        expectUnder(R.string.settings_hotspot_endpoint_port_mismatch)
        assertEquals("opening must not restart the listener", starts, serverStarts.get())
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertTrue("fake server settles", TeslaBrowserLink.awaitIdle())
        assertEquals(8181, (TeslaBrowserLink.state as TeslaBrowserLink.State.Listening).port)
        assertEquals("only explicit Save requests a restart", starts + 1, serverStarts.get())
    }

    @Test fun saveValidatesBeforeChangingAddressOrPortThenAppliesExactlyOnce() {
        open(HotspotAddressMethod.ROOT)
        TeslaBrowserLink.start(activity)
        assertTrue("fake server starts", TeslaBrowserLink.awaitIdle())
        val starts = serverStarts.get()
        val initialAddress = HotspotExtraAddressSettings.address(activity)
        val initialPort = BrowserEndpointSettings.port(activity)
        CountingKeeper.starts.set(0)

        for (invalid in listOf("10.0.0.1:8080", "169.254.16.17:1023", "169.254.16.17:65536",
            "169.254.16.17:8080;reboot")) {
            enter(invalid); save(); expectUnder(R.string.settings_browser_endpoint_invalid)
            assertEquals(initialAddress, HotspotExtraAddressSettings.address(activity))
            assertEquals(initialPort, BrowserEndpointSettings.port(activity))
            assertEquals(0, CountingKeeper.starts.get())
            assertEquals(starts, serverStarts.get())
        }

        enter("169.254.16.17:8181"); save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertTrue("changed listener settles", TeslaBrowserLink.awaitIdle())
        assertEquals("169.254.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals("address change syncs once", 1, CountingKeeper.starts.get())
        assertEquals("port change restarts fake server once", starts + 1, serverStarts.get())
        assertTrue("successful Save retains its dialog", has("hotspot-endpoint-dialog"))

        // Retire the previous feedback before retry so a stale success cannot satisfy the wait.
        enter("169.254.16.17:8182")
        enter("169.254.16.17:8181")
        await("previous result is retired before repeat Save") { !has("hotspot-endpoint-feedback") }
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertTrue(TeslaBrowserLink.awaitIdle())
        assertEquals("unchanged retry does not sync again", 1, CountingKeeper.starts.get())
        assertEquals("unchanged retry does not restart listener", starts + 1, serverStarts.get())
    }

    @Test fun saveRevalidatesCurrentMethodAndKeepsTheEditorAcrossCardRebuild() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        val port = BrowserEndpointSettings.port(activity)
        enter("100.64.16.17:8181")
        compose.runOnUiThread { HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.VPN) }
        save(); expectUnder(R.string.settings_browser_vpn_endpoint_invalid)
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
        assertEquals(port, BrowserEndpointSettings.port(activity))

        compose.runOnUiThread { page.refresh() }
        await("editor survives card rebuild") { has("hotspot-endpoint-dialog") && has("hotspot-endpoint-input") }
        enter("169.254.16.17:8181"); save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("169.254.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertTrue("feedback remains after the real card rebuild", has("hotspot-endpoint-dialog"))
    }

    @Test fun cancelDoesNotSaveTypedInput() {
        open(HotspotAddressMethod.SHIZUKU)
        val before = HotspotExtraAddressSettings.address(activity)
        val port = BrowserEndpointSettings.port(activity)
        CountingKeeper.starts.set(0)
        enter("169.254.16.17:8181")
        nodeText(activity.getString(R.string.cancel)).performClick()
        await("editor closes") { !has("hotspot-endpoint-dialog") }
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
        assertEquals(port, BrowserEndpointSettings.port(activity))
        assertEquals(0, CountingKeeper.starts.get())
    }

    @Test fun pauseAndResumeKeepsTheUncommittedDraft() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        enter("169.254.16.17:8181")
        compose.runOnUiThread { controller.pause().resume() }
        await("editor remains after pause") { has("hotspot-endpoint-dialog") && has("hotspot-endpoint-input") }
        assertEquals("169.254.16.17:8181",
            nodeTag("hotspot-endpoint-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
    }

    @Test fun temporaryAncestorVisibilityChangeKeepsTheUncommittedDraft() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        enter("169.254.16.17:8181")
        val ancestor = page.view.parent as View
        compose.runOnUiThread {
            ancestor.visibility = View.INVISIBLE
            ancestor.viewTreeObserver.dispatchOnGlobalLayout()
            ancestor.visibility = View.VISIBLE
            ancestor.viewTreeObserver.dispatchOnGlobalLayout()
        }
        await("temporary ancestor visibility retains the editor") { has("hotspot-endpoint-dialog") }
        assertEquals("169.254.16.17:8181",
            nodeTag("hotspot-endpoint-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
    }

    @Test fun detachingPageWhilePausedRetiresTheOldSaveAction() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        val port = BrowserEndpointSettings.port(activity)
        enter("169.254.16.17:8181")
        val staleSave = retainedSaveAction()
        compose.runOnUiThread {
            controller.pause()
            (page.view.parent as ViewGroup).removeView(page.view)
            controller.resume()
            staleSave()
        }
        await("detached page closes the editor") { !has("hotspot-endpoint-dialog") }
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
        assertEquals(port, BrowserEndpointSettings.port(activity))
    }

    @Test fun leavingThePageClosesTheDraftWithoutSaving() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        val port = BrowserEndpointSettings.port(activity)
        enter("169.254.16.17:8181")
        compose.runOnUiThread {
            page.view.visibility = View.GONE
            page.view.viewTreeObserver.dispatchOnGlobalLayout()
        }
        await("hidden page closes editor") { !has("hotspot-endpoint-dialog") }
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
        assertEquals(port, BrowserEndpointSettings.port(activity))
    }

    @Test fun leavingWhilePausedRetiresTheOldSaveActionAfterResume() {
        open(HotspotAddressMethod.ROOT)
        val before = HotspotExtraAddressSettings.address(activity)
        val port = BrowserEndpointSettings.port(activity)
        enter("169.254.16.17:8181")
        val staleSave = retainedSaveAction()
        compose.runOnUiThread {
            controller.pause()
            page.view.visibility = View.GONE
            controller.resume()
            page.view.visibility = View.VISIBLE
            staleSave()
        }
        await("old editor stays closed after leaving") { !has("hotspot-endpoint-dialog") }
        assertEquals(before, HotspotExtraAddressSettings.address(activity))
        assertEquals(port, BrowserEndpointSettings.port(activity))
    }

    @Test fun openEditorSavesUsingCurrentNormalMethodAfterItsEntryIsRemoved() {
        open(HotspotAddressMethod.ROOT)
        enter("100.64.16.17:8181")
        CountingKeeper.starts.set(0)
        compose.runOnUiThread {
            HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.NORMAL)
            page.refresh()
        }
        await("dialog remains while the normal method removes the edit entry") {
            has("hotspot-endpoint-dialog") && !has("hotspot-endpoint-entry")
        }
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals(HotspotAddressMethod.NORMAL, HotspotExtraAddressSettings.method(activity))
        assertEquals("100.64.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals("normal method must not start the address keeper", 0, CountingKeeper.starts.get())
    }

    @Test fun addressOnlyAndPortOnlyApplyOnlyTheirOwnSideEffects() {
        open(HotspotAddressMethod.ROOT)
        TeslaBrowserLink.start(activity)
        assertTrue("fake server starts", TeslaBrowserLink.awaitIdle())
        val starts = serverStarts.get()
        val port = BrowserEndpointSettings.port(activity)
        CountingKeeper.starts.set(0)

        enter("169.254.16.17"); save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertTrue(TeslaBrowserLink.awaitIdle())
        assertEquals("address-only input keeps the prior port", port, BrowserEndpointSettings.port(activity))
        assertEquals(1, CountingKeeper.starts.get())
        assertEquals("address-only edit does not restart listener", starts, serverStarts.get())

        enter("169.254.16.17:8181"); save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertTrue(TeslaBrowserLink.awaitIdle())
        assertEquals(8181, BrowserEndpointSettings.port(activity))
        assertEquals("port-only edit does not sync address", 1, CountingKeeper.starts.get())
        assertEquals(starts + 1, serverStarts.get())
    }

    @Test fun unchangedOpenValueDoesNotOverwriteAnExternalAddressChange() {
        open(HotspotAddressMethod.ROOT)
        val port = BrowserEndpointSettings.port(activity)
        val externallySaved = java.net.InetAddress.getByName("169.254.16.18") as Inet4Address
        CountingKeeper.starts.set(0)
        compose.runOnUiThread { HotspotExtraAddressSettings.saveAddress(activity, externallySaved) }

        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("unchanged open value must not overwrite external save", externallySaved,
            HotspotExtraAddressSettings.address(activity))
        assertEquals("unchanged open value must not sync", 0, CountingKeeper.starts.get())
        assertEquals("editor rebases to the actual saved value", "169.254.16.18:$port",
            nodeTag("hotspot-endpoint-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)

        enter("169.254.16.18:8182")
        enter("169.254.16.18:$port")
        await("previous result is retired before repeat Save") { !has("hotspot-endpoint-feedback") }
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals(externallySaved, HotspotExtraAddressSettings.address(activity))
        assertEquals("repeat Save must not sync an unchanged address", 0, CountingKeeper.starts.get())
    }

    @Test fun addressEditDoesNotOverwriteAnExternallyChangedUneditedPort() {
        open(HotspotAddressMethod.ROOT)
        val originalPort = BrowserEndpointSettings.port(activity)
        enter("169.254.16.17:$originalPort")
        compose.runOnUiThread { BrowserEndpointSettings.savePort(activity, 8182) }
        save(); expectUnder(R.string.settings_hotspot_endpoint_saved)
        assertEquals("169.254.16.17", HotspotExtraAddressSettings.address(activity).hostAddress)
        assertEquals("an unedited port must retain the external update", 8182, BrowserEndpointSettings.port(activity))
        assertEquals("169.254.16.17:8182",
            nodeTag("hotspot-endpoint-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Implements(HotspotExtraAddressKeeper::class, isInAndroidSdk = false)
    class CountingKeeper {
        @Implementation fun start(context: Context, address: Inet4Address, eligible: () -> Boolean,
            retryRootDenied: Boolean, backend: HotspotAddressBackend?) { starts.incrementAndGet(); running = true }
        @Implementation fun stop(removeAddress: Boolean) { running = false }
        @Implementation fun checkNow() = Unit
        @Implementation fun getRunning() = running
        @Implementation fun getState(): HotspotExtraAddressKeeper.State = HotspotExtraAddressKeeper.State.Off
        @Implementation fun getBackendId(): String? = null
        @Implementation fun addListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.add(listener) }
        @Implementation fun removeListener(listener: (HotspotExtraAddressKeeper.State) -> Unit) { listeners.remove(listener) }
        companion object {
            val starts = AtomicInteger()
            @Volatile var running = false
            private val listeners = CopyOnWriteArrayList<(HotspotExtraAddressKeeper.State) -> Unit>()
            fun reset() { starts.set(0); running = false; listeners.clear() }
        }
    }
}
