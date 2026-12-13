package com.shilapi.xcertplay

import android.os.Looper
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.a2ui.model.processor.A2uiSurfaceModel
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientErrorMessage
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.ColorUtils
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiPageHintsViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: ComponentActivity
    private lateinit var container: LinearLayout
    private lateinit var hints: A2uiPageHintsView

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get().apply { setTheme(R.style.Theme_TiPlayNative) }
        controller.setup()
        container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(TiPlayNativeUi(activity).background)
        }
        hints = A2uiPageHintsView(activity)
        container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        activity.setContentView(container)
    }

    @After fun cleanup() {
        compose.runOnUiThread {
            hints.dispose()
            activity.finish()
        }
    }

    private fun awaitHint(cause: String, expected: String?) {
        val tag = "connection_hint:$cause"
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val nodes = runCatching { compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes() }
                .getOrDefault(emptyList())
            if (expected == null) nodes.isEmpty()
            else nodes.singleOrNull()?.let { node ->
                node.config.contains(SemanticsProperties.Text) &&
                    node.config[SemanticsProperties.Text].joinToString("") { it.text } == expected
            } == true
        }
        if (expected != null) {
            val node = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
            assertFalse(node.config.contains(SemanticsActions.OnClick))
        }
    }

    @Test fun hidesAndShowsOnlyTheLatestStatus() {
        compose.runOnUiThread { hints.update(listOf("network" to "Old network status")) }
        awaitHint("network", "Old network status")
        compose.runOnUiThread { hints.update(emptyList()) }
        assertEquals(View.GONE, hints.view.visibility)
        awaitHint("network", null)
        compose.runOnUiThread {
            hints.update(listOf("network" to "Intermediate"))
            hints.update(listOf("network" to "Current network status"))
        }
        assertEquals(View.VISIBLE, hints.view.visibility)
        awaitHint("network", "Current network status")
    }

    @Test fun reattachmentRendersLatestStateAndDisposeIsTerminal() {
        compose.runOnUiThread { hints.update(listOf("session" to "Before detach")) }
        awaitHint("session", "Before detach")
        compose.runOnUiThread {
            container.removeView(hints.view)
            hints.update(listOf("session" to "While detached"))
            hints.update(listOf("session" to "Latest after detach"))
            container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        }
        awaitHint("session", "Latest after detach")
        compose.runOnUiThread {
            hints.dispose()
            hints.update(listOf("session" to "Must not reappear"))
        }
        assertEquals(View.GONE, hints.view.visibility)
        awaitHint("session", null)
    }

    @Test fun realProcessorRendersLatestStatusAcrossRepeatedReattachments() {
        repeat(12) { iteration ->
            val before = "Status before detach $iteration"
            val after = "Status after reattach $iteration"
            compose.runOnUiThread { hints.update(listOf("session" to before)) }
            awaitHint("session", before)
            compose.runOnUiThread {
                container.removeView(hints.view)
                hints.update(listOf("session" to after))
                container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
            }
            awaitHint("session", after)
            assertNotRendered(before)
        }
    }

    /** Delay real SDK create/root messages without substituting a fake surface or renderer. */
    private class DelayedRootProbe {
        private data class Pending(val generation: Int, val message: A2uiServerToClientMessage)
        private val processors = CopyOnWriteArrayList<Processor>()
        private val pending = CopyOnWriteArrayList<Pending>()
        private val retired = CopyOnWriteArrayList<Int>()
        private val held = mutableSetOf<Int>()
        private val heldSurface = mutableSetOf<Int>()
        private val heldEmissions = mutableSetOf<Int>()
        private val proxyFlows = java.util.concurrent.ConcurrentHashMap<Int, MutableStateFlow<List<A2uiSurfaceModel>>>()
        private val capturedSurfaces = java.util.concurrent.ConcurrentHashMap<Int, List<A2uiSurfaceModel>>()
        private val gate = Any()
        val errors = CopyOnWriteArrayList<A2uiClientErrorMessage>()
        val created: Int get() = processors.size

        fun hold(generation: Int) = synchronized(gate) { held.add(generation) }
        fun holdSurface(generation: Int) = synchronized(gate) { heldSurface.add(generation) }
        fun holdEmissions(generation: Int) = synchronized(gate) { heldEmissions.add(generation) }
        fun outputSubscribers(generation: Int): Int? = proxyFlows[generation]?.subscriptionCount?.value
        fun hasCaptured(generation: Int): Boolean = capturedSurfaces[generation]?.singleOrNull() != null
        fun publishCaptured(generation: Int) {
            val snapshot = requireNotNull(capturedSurfaces[generation])
            require(snapshot.size == 1)
            requireNotNull(proxyFlows[generation]).value = snapshot
        }
        fun publishLiveSurfaceFrom(targetGeneration: Int, sourceGeneration: Int) {
            val source = requireNotNull(processors.getOrNull(sourceGeneration)?.activeSurfaces?.value?.singleOrNull())
            requireNotNull(proxyFlows[targetGeneration]).value = listOf(source)
        }
        // The getter creates state; inspect the already-written record under its lock instead.
        fun capturedRootIsValid(generation: Int): Boolean {
            val surface = capturedSurfaces[generation]?.singleOrNull() ?: return false
            val registry = surface.javaClass.getMethod("getComponentRegistry").invoke(surface)
            val records = registry.javaClass.getDeclaredField("records").apply { isAccessible = true }.get(registry)
            val lock = registry.javaClass.getDeclaredField("registryLock").apply { isAccessible = true }
                .get(registry) as java.util.concurrent.locks.ReentrantLock
            if (!lock.tryLock()) return false
            return try {
                records.javaClass.getMethod("get", Any::class.java).invoke(records, "root")
                    ?.javaClass?.simpleName == "Valid"
            } finally { lock.unlock() }
        }
        fun hasPendingSurface(generation: Int): Boolean = pending.any {
            it.generation == generation && it.message is A2uiCreateSurfaceMessage
        }
        fun hasPendingRoot(generation: Int): Boolean = pending.any { item ->
            item.generation == generation && (item.message as? A2uiUpdateComponentsMessage)?.components
                ?.any { it.id == "root" && it.type == "PageHints" } == true
        }
        fun hasSurface(generation: Int): Boolean = processors.getOrNull(generation)?.activeSurfaces?.value?.singleOrNull() != null
        fun hasExited(generation: Int): Boolean = generation in retired
        fun release(generation: Int) = synchronized(gate) {
            check(generation !in heldSurface)
            held.remove(generation)
            while (true) {
                val index = pending.indexOfFirst { it.generation == generation }
                if (index < 0) break
                val item = pending.removeAt(index)
                processors[item.generation].processMessage(item.message)
            }
        }

        fun releaseSurface(generation: Int) = synchronized(gate) {
            check(generation !in held)
            heldSurface.remove(generation)
            while (true) {
                val index = pending.indexOfFirst { it.generation == generation }
                if (index < 0) break
                val item = pending.removeAt(index)
                processors[item.generation].processMessage(item.message)
            }
        }

        private fun taggedCatalog(catalog: A2uiCatalog, generation: Int): A2uiCatalog {
            val components = catalog.components.map { component ->
                if (component.name != "PageHints") component else object : A2uiComponent by component {
                    @Composable override fun A2uiComponentScope.Content(
                        properties: A2uiComponentProperties, modifier: Modifier,
                    ) {
                        val scope = this
                        with(component) { scope.Content(properties, modifier.testTag("hint-generation:$generation")) }
                    }
                }
            }
            return A2uiCatalog(catalogId = catalog.id, components = components,
                functions = catalog.functions.toList(), themeSchema = catalog.themeSchema, isInline = catalog.isInline)
        }

        fun create(catalog: A2uiCatalog): Processor {
            val generation = processors.size
            val actual = A2uiMessageProcessor(catalogs = listOf(taggedCatalog(catalog, generation)))
            processors.add(actual)
            val capture = synchronized(gate) { generation in heldEmissions }
            val proxy = if (capture) MutableStateFlow<List<A2uiSurfaceModel>>(emptyList()) else null
            if (proxy != null) proxyFlows[generation] = proxy
            return object : Processor by actual {
                override val activeSurfaces: StateFlow<List<A2uiSurfaceModel>> = proxy ?: actual.activeSurfaces
                override fun processMessage(message: A2uiServerToClientMessage) {
                    synchronized(gate) {
                        if (generation in heldSurface || message is A2uiUpdateComponentsMessage && generation in held)
                            pending.add(Pending(generation, message))
                        else actual.processMessage(message)
                    }
                }
                override suspend fun collectMessages() = coroutineScope {
                    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                        actual.outboundEvents.collect { if (it is A2uiClientErrorMessage) errors.add(it) }
                    }
                    val captureJob = if (proxy != null) launch(start = CoroutineStart.UNDISPATCHED) {
                        actual.activeSurfaces.collect { surfaces ->
                            if (surfaces.isNotEmpty()) capturedSurfaces[generation] = surfaces.toList()
                        }
                    } else null
                    try { actual.collectMessages() } finally {
                        observer.cancel()
                        captureJob?.cancel()
                        retired.add(generation)
                    }
                }
            }
        }
    }

    private fun installProbe(probe: DelayedRootProbe = DelayedRootProbe()): DelayedRootProbe {
        compose.runOnUiThread {
            hints.dispose()
            container.removeView(hints.view)
            hints = A2uiPageHintsView(activity, processorFactory = probe::create)
            container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        }
        return probe
    }

    private fun awaitRoot(probe: DelayedRootProbe, generation: Int) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            probe.created > generation && probe.hasSurface(generation) && probe.hasPendingRoot(generation)
        }
    }

    private fun awaitSurfacePending(probe: DelayedRootProbe, generation: Int) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            probe.created > generation && probe.hasPendingSurface(generation) && !probe.hasSurface(generation)
        }
    }

    private fun assertNotRendered(text: String) {
        assertTrue(compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun initialAndReattachedRootShowTheLatestHostMessage() {
        val probe = DelayedRootProbe().apply { hold(0); hold(1) }
        installProbe(probe)
        compose.runOnUiThread { hints.update(listOf("session" to "Before first root")) }
        awaitRoot(probe, 0)
        compose.runOnUiThread {
            hints.update(listOf("session" to "Intermediate first root"))
            hints.update(listOf("session" to "Latest first root"))
        }
        assertEquals(View.VISIBLE, hints.view.visibility)
        assertNoHintNodes()
        assertTrue(probe.errors.isEmpty())
        probe.release(0)
        awaitHint("session", "Latest first root")
        assertNotRendered("Before first root")
        assertNotRendered("Intermediate first root")

        compose.runOnUiThread {
            container.removeView(hints.view)
            hints.update(listOf("session" to "Before reattached root"))
            container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        }
        awaitRoot(probe, 1)
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); probe.hasExited(0) }
        compose.runOnUiThread {
            hints.update(listOf("session" to "Intermediate reattached root"))
            hints.update(listOf("session" to "Latest reattached root"))
        }
        assertNoHintNodes()
        probe.release(1)
        awaitHint("session", "Latest reattached root")
        assertNotRendered("Before reattached root")
        assertNotRendered("Intermediate reattached root")
        assertTrue(probe.errors.isEmpty())
    }

    @Test fun retiredProcessorLateSurfaceCannotReplaceTheNewSurface() {
        val probe = DelayedRootProbe().apply { holdEmissions(0) }
        installProbe(probe)
        compose.runOnUiThread { hints.update(listOf("session" to "Retired surface status")) }
        // The old actor really processes its root while alive. The proxy delays only
        // publication of the real surface to the old Compose flow subscriber.
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            probe.hasCaptured(0) && probe.capturedRootIsValid(0) && !probe.hasExited(0) &&
                (probe.outputSubscribers(0) ?: 0) > 0
        }
        assertNoHintNodes()
        compose.runOnUiThread {
            container.removeView(hints.view)
            hints.update(listOf("session" to "Current after reattach"))
            container.addView(hints.view, LinearLayout.LayoutParams(-1, -2))
        }
        awaitHint("session", "Current after reattach")
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            probe.hasExited(0) && probe.outputSubscribers(0) == 0
        }
        compose.onNodeWithTag("hint-generation:1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("hint-generation:0", useUnmergedTree = true).assertDoesNotExist()
        // This delayed flow emission is test-controlled; SDK cleanup may have
        // already disposed the captured old surface by the time it is published.
        probe.publishCaptured(0)
        compose.waitForIdle()
        compose.runOnUiThread { hints.update(listOf("session" to "Current barrier")) }
        awaitHint("session", "Current barrier")
        compose.onNodeWithTag("hint-generation:1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("hint-generation:0", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("A retired surface cannot add a second notice", 1,
            compose.onAllNodes(hasTestTag("connection_hint:session"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertNotRendered("Retired surface status")
        assertTrue(probe.errors.isEmpty())
    }

    @Test fun generationMarkersRejectLiveOldSurfaceInjectedIntoCurrentFlow() {
        val probe = DelayedRootProbe().apply { holdEmissions(1) }
        installProbe(probe)
        compose.runOnUiThread { hints.update(listOf("session" to "First live surface")) }
        awaitHint("session", "First live surface")
        val second = A2uiPageHintsView(activity, processorFactory = probe::create)
        try {
            compose.runOnUiThread {
                container.addView(second.view, LinearLayout.LayoutParams(-1, -2))
                second.update(listOf("second" to "Second live surface"))
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                probe.hasCaptured(1) && probe.capturedRootIsValid(1) && !probe.hasExited(1) &&
                    (probe.outputSubscribers(1) ?: 0) > 0
            }
            probe.publishCaptured(1)
            awaitHint("second", "Second live surface")
            fun generationCount(generation: Int): Int =
                compose.onAllNodes(hasTestTag("hint-generation:$generation"), useUnmergedTree = true)
                    .fetchSemanticsNodes().size
            fun currentSurfaceOnly(): Boolean = generationCount(0) == 0 && generationCount(1) == 1
            assertEquals(1, generationCount(0))
            assertEquals(1, generationCount(1))
            assertFalse(currentSurfaceOnly())

            // Negative mutation while both actors are alive: replace the current
            // flow with the real old surface, then confirm the markers reject it.
            probe.publishLiveSurfaceFrom(targetGeneration = 1, sourceGeneration = 0)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                generationCount(0) == 2 && generationCount(1) == 0
            }
            assertFalse(currentSurfaceOnly())
            probe.publishCaptured(1)
            awaitHint("second", "Second live surface")
            assertEquals(1, generationCount(0))
            assertEquals(1, generationCount(1))
            compose.runOnUiThread { container.removeView(hints.view) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                currentSurfaceOnly()
            }
            awaitHint("second", "Second live surface")
        } finally { compose.runOnUiThread { second.dispose() } }
    }

    @Test fun clearingBeforeDelayedRootNeverRevealsRetiredText() {
        val probe = DelayedRootProbe().apply { hold(0) }
        installProbe(probe)
        compose.runOnUiThread { hints.update(listOf("session" to "Retired before root")) }
        awaitRoot(probe, 0)
        compose.runOnUiThread { hints.update(emptyList()) }
        assertEquals(View.GONE, hints.view.visibility)
        probe.release(0)
        assertNoHintNodes()
        compose.runOnUiThread { hints.update(listOf("session" to "Returned after root")) }
        awaitHint("session", "Returned after root")
        assertNotRendered("Retired before root")
        assertTrue(probe.errors.isEmpty())
    }

    @Test fun disposeWhileRootIsPendingIsTerminal() {
        val probe = DelayedRootProbe().apply { hold(0) }
        installProbe(probe)
        compose.runOnUiThread { hints.update(listOf("session" to "Pending before disposal")) }
        awaitRoot(probe, 0)
        compose.runOnUiThread { hints.dispose() }
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); probe.hasExited(0) }
        probe.release(0)
        compose.runOnUiThread { hints.update(listOf("session" to "Must not reappear")) }
        assertEquals(View.GONE, hints.view.visibility)
        assertNoHintNodes()
        assertTrue(probe.errors.isEmpty())
    }

    @Test fun latestHostMessagesRemainOrderedAndStaleTextNeverReturns() {
        compose.runOnUiThread {
            hints.update(listOf("first" to "Old first", "second" to "Old second"))
            hints.update(listOf("first" to "New first", "second" to "New second"))
        }
        awaitHint("first", "New first")
        awaitHint("second", "New second")
        val first = compose.onNodeWithTag("connection_hint:first", useUnmergedTree = true).fetchSemanticsNode()
        val second = compose.onNodeWithTag("connection_hint:second", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue("Notices preserve their host order", first.boundsInWindow.top < second.boundsInWindow.top)
        assertNotRendered("Old first")
        assertNotRendered("Old second")
        compose.runOnUiThread {
            hints.update(emptyList())
            hints.update(listOf("second" to "Returned second"))
        }
        awaitHint("second", "Returned second")
        awaitHint("first", null)
        assertNotRendered("New first")
        assertNotRendered("New second")
    }

    @Test fun simultaneousMultilineHintsDoNotOverlapEachOtherOrFollowingContent() {
        val following = android.widget.TextView(activity).apply { text = "Following settings" }
        val firstText = "A long connection status requiring attention. ".repeat(5)
        val secondText = "A separate permission notice requiring attention. ".repeat(4)
        compose.runOnUiThread {
            container.addView(following, LinearLayout.LayoutParams(-1, -2))
            hints.update(listOf("first" to firstText, "second" to secondText))
        }
        awaitHint("first", firstText)
        awaitHint("second", secondText)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnUiThread { layoutHost(container) }
            hints.view.height > 0 && following.height > 0
        }
        val first = compose.onNodeWithTag("connection_hint:first", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow
        val second = compose.onNodeWithTag("connection_hint:second", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow
        val position = IntArray(2)
        compose.runOnUiThread { following.getLocationInWindow(position) }
        assertTrue("The first notice must end before the second begins", first.bottom <= second.top)
        assertTrue("Notices must end before the following setting", second.bottom <= position[1])
    }

    private fun assertNoHintNodes() {
        val pageHint = SemanticsMatcher("page-wide hint") { node ->
            node.config.contains(SemanticsProperties.TestTag) &&
                node.config[SemanticsProperties.TestTag].startsWith("connection_hint:")
        }
        assertTrue(compose.onAllNodes(pageHint, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun sameFramePageHintUpdatePreservesMeasuredHeightAndScrollPosition() {
        val probe = DelayedRootProbe()
        compose.runOnUiThread { hints.dispose() }
        val page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            hintsFactory = { host -> A2uiPageHintsView(host, processorFactory = probe::create).also { hints = it } })
        try {
            compose.runOnUiThread { activity.setContentView(page.view) }
            val put = BrowserMainSettingsMenu::class.java.getDeclaredMethod("putHint", String::class.java, String::class.java)
                .apply { isAccessible = true }
            compose.runOnUiThread { put.invoke(page, "test-scroll", "Previous page notice") }
            awaitHint("test-scroll", "Previous page notice")
            // Let the real page's other Compose controls mount before measuring.
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("network-source-LOCAL"), useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
            val scroll = page.view as ScrollView
            fun layoutPage() {
                // Reuse the actual window viewport: an artificial shorter
                // viewport is later replaced by Android's own layout and would
                // itself clamp scrollY independently of the notice.
                val width = scroll.width
                val height = scroll.height
                assertTrue("The page must have a real viewport", width > 0 && height > 0)
                scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                scroll.layout(0, 0, width, height)
            }
            compose.runOnUiThread {
                layoutPage()
                scroll.scrollTo(0, scroll.getChildAt(0).height - scroll.height)
            }
            val originalHeight = hints.view.height
            val originalScrollY = scroll.scrollY
            assertTrue("The notice must have a measured height", originalHeight > 0)
            assertTrue("The real settings page must be scrolled", originalScrollY > 0)

            compose.runOnUiThread {
                put.invoke(page, "test-scroll", "Interim page notice")
                put.invoke(page, "test-scroll", "Latest page notice")
            }
            awaitHint("test-scroll", "Latest page notice")
            compose.runOnUiThread { layoutPage() }
            assertEquals("Same-height notice update must retain its measured height", originalHeight, hints.view.height)
            assertEquals("Updating a notice must not move the scroll viewport", originalScrollY, scroll.scrollY)
            assertNotRendered("Previous page notice")
            assertNotRendered("Interim page notice")
        } finally {
            compose.runOnUiThread { page.dispose() }
        }
    }

    @Test fun reattachedPageHintKeepsItsMeasuredHeightAndScrollUntilRootArrives() {
        val probe = DelayedRootProbe()
        compose.runOnUiThread { hints.dispose() }
        val page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            hintsFactory = { host -> A2uiPageHintsView(host, processorFactory = probe::create).also { hints = it } })
        try {
            compose.runOnUiThread { activity.setContentView(page.view) }
            val put = BrowserMainSettingsMenu::class.java.getDeclaredMethod("putHint", String::class.java, String::class.java)
                .apply { isAccessible = true }
            compose.runOnUiThread { put.invoke(page, "test-scroll", "Before page reattachment") }
            awaitHint("test-scroll", "Before page reattachment")
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("network-source-LOCAL"), useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
            val scroll = page.view as ScrollView
            fun layoutPage() {
                // Reuse the actual window viewport: an artificial shorter
                // viewport is later replaced by Android's own layout and would
                // itself clamp scrollY independently of the notice.
                val width = scroll.width
                val height = scroll.height
                assertTrue("The page must have a real viewport", width > 0 && height > 0)
                scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                scroll.layout(0, 0, width, height)
            }
            compose.runOnUiThread {
                layoutPage()
                scroll.scrollTo(0, scroll.getChildAt(0).height - scroll.height)
            }
            val originalView = hints.view
            val originalHeight = originalView.height
            val originalScrollY = scroll.scrollY
            assertTrue("The notice must have a measured height", originalHeight > 0)
            assertTrue("The real settings page must be scrolled", originalScrollY > 0)

            probe.hold(1)
            compose.runOnUiThread {
                val parent = originalView.parent as ViewGroup
                val index = parent.indexOfChild(originalView)
                val params = originalView.layoutParams
                parent.removeView(originalView)
                put.invoke(page, "test-scroll", "After page reattachment")
                parent.addView(originalView, index, params)
            }
            awaitRoot(probe, 1)
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); probe.hasExited(0) }
            awaitHint("test-scroll", null)
            compose.runOnUiThread { layoutPage() }
            assertSame("The existing notice view is reused", originalView, hints.view)
            assertEquals("Root pending after reattachment must retain height", originalHeight, originalView.height)
            assertEquals("Reattachment must not move the scroll viewport", originalScrollY, scroll.scrollY)
            assertNotRendered("Before page reattachment")

            probe.release(1)
            awaitHint("test-scroll", "After page reattachment")
            compose.runOnUiThread { layoutPage() }
            assertEquals("The completed root must not move the scroll viewport", originalScrollY, scroll.scrollY)
            assertNotRendered("Before page reattachment")

            probe.holdSurface(2)
            compose.runOnUiThread {
                val parent = originalView.parent as ViewGroup
                val index = parent.indexOfChild(originalView)
                val params = originalView.layoutParams
                parent.removeView(originalView)
                put.invoke(page, "test-scroll", "After surface returns")
                parent.addView(originalView, index, params)
            }
            awaitSurfacePending(probe, 2)
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); probe.hasExited(1) }
            awaitHint("test-scroll", null)
            compose.runOnUiThread { layoutPage() }
            assertEquals("A delayed surface must retain the measured height", originalHeight, originalView.height)
            assertEquals("A delayed surface must preserve the scroll viewport", originalScrollY, scroll.scrollY)
            assertNotRendered("After page reattachment")
            probe.releaseSurface(2)
            awaitHint("test-scroll", "After surface returns")
            compose.runOnUiThread { layoutPage() }
            assertEquals("A restored surface must not move the scroll viewport", originalScrollY, scroll.scrollY)
            assertNotRendered("After page reattachment")
        } finally {
            compose.runOnUiThread { page.dispose() }
        }
    }

    @Test fun hostUpdateThenImmediateDisposeNeverShowsRetiredOrNewText() {
        compose.runOnUiThread { hints.update(listOf("session" to "Visible before disposal")) }
        awaitHint("session", "Visible before disposal")
        compose.runOnUiThread {
            hints.update(listOf("session" to "Queued just before disposal"))
            hints.dispose()
            hints.update(listOf("session" to "Rejected after disposal"))
        }
        assertEquals(View.GONE, hints.view.visibility)
        assertNoHintNodes()
        assertNotRendered("Visible before disposal")
        assertNotRendered("Queued just before disposal")
        assertNotRendered("Rejected after disposal")
    }

    private fun hintLayout(cause: String): TextLayoutResult {
        val node = compose.onNodeWithTag("connection_hint:$cause", useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
        return layouts.single()
    }

    // Robolectric has no real window traversal. Run the same parent measure/layout
    // after the view requests it; do not force or mutate the hint's measured state.
    private fun layoutHost(host: ViewGroup) {
        val width = host.width
        val height = host.height
        check(width > 0 && height > 0)
        host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        host.layout(host.left, host.top, host.left + width, host.top + height)
    }

    private fun layoutDiagnostic(cause: String, host: ViewGroup): String {
        val text = runCatching { hintLayout(cause) }.getOrNull()
        return "hint=${hints.view.width}x${hints.view.height} measured=${hints.view.measuredWidth}x${hints.view.measuredHeight} " +
            "hintLayoutRequested=${hints.view.isLayoutRequested} host=${host.width}x${host.height} " +
            "hostLayoutRequested=${host.isLayoutRequested} text=${text?.size?.width}x${text?.size?.height} " +
            "lines=${text?.lineCount}"
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun textRemeasuresForWidthAndFontScale() {
        val original = Configuration(activity.resources.configuration)
        val narrowPx = (180 * activity.resources.displayMetrics.density).toInt()
        val widePx = (320 * activity.resources.displayMetrics.density).toInt()
        val content = "Long status text with multiple words. ".repeat(8)
        try {
            compose.runOnUiThread {
                hints.view.layoutParams = (hints.view.layoutParams as LinearLayout.LayoutParams).apply { width = narrowPx }
                hints.update(listOf("network" to content))
            }
            awaitHint("network", content)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                hints.view.width == narrowPx && hints.view.height > 0
            }
            val narrowHeight = hints.view.height
            val narrowText = hintLayout("network")
            compose.runOnUiThread {
                hints.view.layoutParams = (hints.view.layoutParams as LinearLayout.LayoutParams).apply { width = widePx }
                layoutHost(container)
            }
            try {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.runOnUiThread { layoutHost(container) }
                    hints.view.width == widePx && hints.view.height in 1 until narrowHeight
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Wide relayout failed: narrowHeight=$narrowHeight ${layoutDiagnostic("network", container)}", failure)
            }
            val wideHeight = hints.view.height
            val wideText = hintLayout("network")
            assertTrue("Wider text must use fewer lines", wideText.lineCount < narrowText.lineCount)
            assertTrue("Wider text must have a smaller layout", wideText.size.height < narrowText.size.height)
            val larger = Configuration(original).apply { fontScale = 1.5f }
            compose.runOnUiThread { refreshConfiguration(larger); layoutHost(container) }
            try {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.runOnUiThread { layoutHost(container) }
                    hints.view.height > wideHeight
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Font relayout failed: wideHeight=$wideHeight ${layoutDiagnostic("network", container)}", failure)
            }
            assertTrue("Larger text must have a larger layout", hintLayout("network").size.height > wideText.size.height)
            awaitHint("network", content)
        } finally {
            compose.runOnUiThread { refreshConfiguration(original) }
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun multilineToSingleLineUsesNaturalHeightAndValidScrollRange() {
        compose.runOnUiThread { hints.dispose() }
        val page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {},
            hintsFactory = { host -> A2uiPageHintsView(host).also { hints = it } })
        try {
            compose.runOnUiThread { activity.setContentView(page.view) }
            val put = BrowserMainSettingsMenu::class.java.getDeclaredMethod("putHint", String::class.java, String::class.java)
                .apply { isAccessible = true }
            val longNotice = "Long status text with multiple words. ".repeat(8)
            compose.runOnUiThread { put.invoke(page, "test-scroll", longNotice) }
            awaitHint("test-scroll", longNotice)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("network-source-LOCAL"), useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
            val scroll = page.view as ScrollView
            fun layoutPage() {
                val width = scroll.width
                val height = scroll.height
                assertTrue(width > 0 && height > 0)
                scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                scroll.layout(0, 0, width, height)
            }
            compose.runOnUiThread {
                layoutPage()
                scroll.scrollTo(0, (scroll.getChildAt(0).height - scroll.height).coerceAtLeast(0))
            }
            val longHeight = hints.view.height
            val longText = hintLayout("test-scroll")
            val beforeScroll = scroll.scrollY
            assertTrue("The long notice must use multiple lines", longText.lineCount > 1)
            assertTrue("The real page must be scrolled", beforeScroll > 0)
            compose.runOnUiThread { put.invoke(page, "test-scroll", "Short notice") }
            awaitHint("test-scroll", "Short notice")
            try {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.runOnUiThread { layoutPage() }
                    hints.view.height in 1 until longHeight
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Short relayout failed: longHeight=$longHeight ${layoutDiagnostic("test-scroll", scroll)}", failure)
            }
            val shortText = hintLayout("test-scroll")
            assertEquals("The short notice must occupy one line", 1, shortText.lineCount)
            assertTrue("The short text must have a smaller layout", shortText.size.height < longText.size.height)
            compose.runOnUiThread { layoutPage() }
            val maxScroll = (scroll.getChildAt(0).height - scroll.height).coerceAtLeast(0)
            assertTrue("The shorter page must have a valid scroll position", scroll.scrollY in 0..maxScroll)
            assertTrue("The shorter page must not scroll further down", scroll.scrollY <= beforeScroll)
            assertNotRendered(longNotice)
        } finally {
            compose.runOnUiThread { page.dispose() }
        }
    }

    @Test @Config(qualifiers = "en-w390dp-h844dp-notnight")
    fun textIsReadableAgainstTheActualLightPageBackground() = assertPageTextContrast()

    @Test @Config(qualifiers = "en-w390dp-h844dp-night")
    fun textIsReadableAgainstTheActualDarkPageBackground() = assertPageTextContrast()

    private fun foreground(): Int {
        val node = compose.onNodeWithTag("connection_hint:network", useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val readLayouts = requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)
        assertTrue(readLayouts(layouts))
        return layouts.single().layoutInput.style.color.toArgb()
    }

    private fun assertActualContrast() {
        val foreground = foreground()
        val background = (container.background as ColorDrawable).color
        val renderedColor = ColorUtils.compositeColors(foreground, background)
        assertTrue("Hint text must remain readable on the actual page background",
            ColorUtils.calculateContrast(renderedColor, background) >= 4.5)
    }

    private fun assertPageTextContrast() {
        compose.runOnUiThread { hints.update(listOf("network" to "Network needs attention")) }
        awaitHint("network", "Network needs attention")
        assertActualContrast()
    }

    @Test @Config(qualifiers = "en-w390dp-h844dp-notnight")
    fun sameSurfaceFollowsConfigurationAfterHostRefreshesItsBackground() {
        compose.runOnUiThread { hints.update(listOf("network" to "Network needs attention")) }
        awaitHint("network", "Network needs attention")
        val originalView = hints.view
        val lightForeground = foreground()
        val lightBackground = (container.background as ColorDrawable).color
        assertActualContrast()
        val original = Configuration(activity.resources.configuration)
        try {
            val dark = Configuration(original).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            }
            compose.runOnUiThread { refreshConfiguration(dark) }
            // Wait for an actual new text layout rather than reading the first frame.
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                runCatching { foreground() != lightForeground }.getOrDefault(false)
            }
            assertSame(originalView, hints.view)
            assertNotEquals("The host must refresh its page background", lightBackground,
                (container.background as ColorDrawable).color)
            assertActualContrast()
        } finally {
            compose.runOnUiThread { refreshConfiguration(original) }
        }
    }

    private fun refreshConfiguration(configuration: Configuration) {
        // Production rebuilds the page on configuration changes. This test keeps
        // the same view specifically to exercise its response, so explicitly apply
        // the new native theme and refresh the native host's cached background.
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(configuration, activity.resources.displayMetrics)
        activity.theme.applyStyle(R.style.Theme_TiPlayNative, true)
        activity.onConfigurationChanged(configuration)
        activity.window.decorView.dispatchConfigurationChanged(configuration)
        container.setBackgroundColor(TiPlayNativeUi(activity).background)
    }
}
