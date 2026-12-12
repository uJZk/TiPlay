package com.shilapi.xcertplay

import android.os.Looper
import android.os.LocaleList
import android.app.LocaleManager
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiUpdateStatusViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private val surfaces = mutableListOf<A2uiUpdateStatusView>()

    private class Probe(private val gate: CompletableDeferred<Unit>? = null) {
        val created = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val messages = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        val processors = CopyOnWriteArrayList<Processor>()
        fun create(catalog: A2uiCatalog): Processor {
            created.incrementAndGet()
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
            processors.add(actual)
            return object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    messages.add(message)
                    actual.processMessage(message)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try {
                        gate?.await()
                        actual.collectMessages()
                    } finally { exited.incrementAndGet() }
                }
            }
        }
    }

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
    }

    @After fun cleanup() {
        compose.runOnIdle {
            try { surfaces.forEach { it.dispose() } }
            finally { controller.pause().stop().destroy() }
        }
    }

    private fun make(status: UpdateStaticStatus, probe: Probe = Probe(), onReady: (() -> Unit)? = null): A2uiUpdateStatusView =
        A2uiUpdateStatusView(activity, status, processorFactory = probe::create, onReady = onReady).also { surfaces.add(it) }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun shownText(text: String): List<SemanticsNode> {
        // No Compose root is expected when the host was detached. Avoid asking
        // the rule for a root in that lifecycle state.
        val hasHost = compose.runOnIdle {
            descendants(activity.window.decorView).filterIsInstance<ComposeView>()
                .any { it.isAttachedToWindow && it.hasComposition }
        }
        if (!hasHost) return emptyList()
        return compose.onAllNodes(hasTestTag("about-update-status") and hasText(text), useUnmergedTree = true)
            .fetchSemanticsNodes()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun mount(surface: A2uiUpdateStatusView) = compose.runOnIdle { activity.setContentView(surface.view) }
    private fun awaitText(text: String) = await { shownText(text).size == 1 }

    @Test fun bothFixedStatusesUseRealDataModelAndNoAdditionalHostValues() {
        assertEquals(setOf("CHECKING", "VERIFYING"), UpdateStaticStatus.entries.map { it.name }.toSet())
        for ((status, stringId) in listOf(
            UpdateStaticStatus.CHECKING to R.string.update_checking,
            UpdateStaticStatus.VERIFYING to R.string.update_verifying,
        )) {
            val probe = Probe()
            val surface = make(status, probe)
            mount(surface)
            val expected = activity.getString(stringId)
            awaitText(expected)
            val create = probe.messages.filterIsInstance<A2uiCreateSurfaceMessage>().single()
            assertEquals("about-update-status", create.surfaceId)
            assertFalse(create.shouldSendDataModel)
            val data = probe.messages.filterIsInstance<A2uiUpdateDataModelMessage>().single()
            assertEquals("about-update-status", data.surfaceId)
            assertEquals("/status", data.path)
            assertEquals(expected, data.value)
            val component = probe.messages.filterIsInstance<A2uiUpdateComponentsMessage>().single().components.single()
            assertEquals("Text", component.type)
            assertEquals(mapOf("path" to "/status"), component.properties["text"])
            compose.runOnIdle { surface.dispose() }
        }
    }

    @Test fun savedPathIsDisplayedOnlyByALocalNonActionSurfaceAndRetires() {
        val syntheticPath = "/synthetic-private/update-test.apk"
        val expected = activity.getString(R.string.update_saved_to, syntheticPath)
        val probe = Probe()
        org.robolectric.shadows.ShadowLog.clear()
        val surface = A2uiUpdateStatusView.savedPath(activity, syntheticPath, probe::create)
            .also { surfaces.add(it) }
        mount(surface)
        val matcher = hasTestTag("about-update-saved-path") and hasText(expected)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val node = compose.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode()
        assertFalse(node.config.contains(SemanticsActions.OnClick))
        assertTrue(descendants(surface.view).filterIsInstance<TextView>().none { it.text.toString() == expected })
        val create = probe.messages.filterIsInstance<A2uiCreateSurfaceMessage>().single()
        assertEquals("about-update-saved-path", create.surfaceId)
        assertFalse(create.shouldSendDataModel)
        assertFalse(create.surfaceId.contains(syntheticPath))
        val data = probe.messages.filterIsInstance<A2uiUpdateDataModelMessage>().single()
        assertEquals("/status", data.path)
        assertEquals(expected, data.value)
        val component = probe.messages.filterIsInstance<A2uiUpdateComponentsMessage>().single().components.single()
        assertEquals("Text", component.type)
        assertEquals(mapOf("path" to "/status"), component.properties["text"])
        assertFalse(org.robolectric.shadows.ShadowLog.getLogs().any {
            it.msg.orEmpty().contains(syntheticPath) || it.throwable?.message.orEmpty().contains(syntheticPath)
        })
        await { probe.entered.get() == 1 }
        compose.runOnIdle { surface.dispose() }
        await { probe.exited.get() == 1 }
        assertEquals(View.GONE, surface.view.visibility)
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun savedPathWrapsAndKeepsItsFullTextOnANarrowScreen() {
        val syntheticPath = "/synthetic/" + (0 until 20).joinToString("/") { "part$it" } + "/update.apk"
        val expected = activity.getString(R.string.update_saved_to, syntheticPath)
        val surface = A2uiUpdateStatusView.savedPath(activity, syntheticPath).also { surfaces.add(it) }
        mount(surface)
        val matcher = hasTestTag("about-update-saved-path") and hasText(expected)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val node = compose.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val action = requireNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
        compose.runOnIdle { assertTrue(action(layouts)) }
        val layout = layouts.single()
        assertTrue("the synthetic path must wrap in the narrow viewport", layout.lineCount > 1)
        assertTrue((0 until layout.lineCount).none(layout::isLineEllipsized))
        assertEquals(expected.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
    }

    @Test fun changingActualProcessorModelChangesRenderedText() {
        val probe = Probe()
        val surface = make(UpdateStaticStatus.CHECKING, probe)
        mount(surface)
        val checking = activity.getString(R.string.update_checking)
        val injected = "Synthetic A2UI model value"
        awaitText(checking)
        // This explicit processor reference exists only through the test factory;
        // production hosts can select only the two enum values.
        compose.runOnIdle {
            probe.processors.single().processMessage(A2uiUpdateDataModelMessage("about-update-status", "/status", injected))
        }
        awaitText(injected)
        assertTrue(shownText(checking).isEmpty())
    }

    @Test fun oldSlowProcessorCannotReplaceNewerSurfaceStatus() {
        val gate = CompletableDeferred<Unit>()
        val oldProbe = Probe(gate)
        val old = make(UpdateStaticStatus.CHECKING, oldProbe)
        val newProbe = Probe()
        val current = make(UpdateStaticStatus.VERIFYING, newProbe)
        try {
            mount(old)
            await { oldProbe.entered.get() == 1 && oldProbe.messages.size == 3 }
            assertTrue(shownText(activity.getString(R.string.update_checking)).isEmpty())
            compose.runOnIdle { old.dispose(); activity.setContentView(current.view) }
            awaitText(activity.getString(R.string.update_verifying))
            gate.complete(Unit)
            await { oldProbe.exited.get() == 1 }
            compose.waitForIdle()
            assertEquals(1, shownText(activity.getString(R.string.update_verifying)).size)
            assertTrue(shownText(activity.getString(R.string.update_checking)).isEmpty())
        } finally { gate.complete(Unit) }
    }

    @Test fun statusUsesPlainMaterialBodySemanticsAndSignalsReadyAfterLayout() {
        val ready = AtomicInteger()
        val surface = make(UpdateStaticStatus.CHECKING, onReady = { ready.incrementAndGet() })
        mount(surface)
        val expected = activity.getString(R.string.update_checking)
        awaitText(expected)
        await { ready.get() > 0 }
        compose.onNode(hasTestTag("about-update-status") and hasText(expected), useUnmergedTree = true).assertIsDisplayed()
        val node = shownText(expected).single()
        assertEquals(expected, node.config[SemanticsProperties.Text].joinToString("") { it.text })
        assertFalse(node.config.contains(SemanticsProperties.Heading))
        assertFalse(node.config.contains(SemanticsProperties.LiveRegion))
        assertFalse(node.config.contains(SemanticsActions.OnClick))
        assertTrue("readiness must follow a real layout", ready.get() > 0)
        assertTrue("the A2UI status must not render as a native TextView",
            descendants(surface.view).filterIsInstance<TextView>().none { it.text.toString() == expected })
    }

    @Suppress("DEPRECATION")
    @Test @Config(sdk = [33], qualifiers = "ar-w320dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothStatusesRemainReadableAtTwoTimesTextInRtl() {
        val app = RuntimeEnvironment.getApplication()
        val resources = app.resources
        val oldConfiguration = Configuration(resources.configuration)
        val oldScaledDensity = resources.displayMetrics.scaledDensity
        val oldFlags = app.applicationInfo.flags
        val locales = app.getSystemService(LocaleManager::class.java)
        val oldLocales = locales.applicationLocales
        compose.runOnIdle { controller.pause().stop().destroy() }
        try {
            app.applicationInfo.flags = oldFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
            locales.applicationLocales = LocaleList.getEmptyLocaleList()
            val locale = Locale.forLanguageTag("ar")
            resources.updateConfiguration(Configuration(resources.configuration).apply {
                setLocale(locale)
                setLayoutDirection(locale)
                fontScale = 2f
            }, resources.displayMetrics)
            resources.displayMetrics.scaledDensity = resources.displayMetrics.density * 2f
            controller = Robolectric.buildActivity(ComponentActivity::class.java)
            activity = controller.get().apply { setTheme(R.style.Theme_TiPlayNative) }
            controller.setup()
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            assertEquals(2f, activity.resources.configuration.fontScale, 0.01f)
            for ((status, id) in listOf(UpdateStaticStatus.CHECKING to R.string.update_checking,
                UpdateStaticStatus.VERIFYING to R.string.update_verifying)) {
                val surface = make(status)
                mount(surface)
                val expected = activity.getString(id)
                awaitText(expected)
                val matcher = hasTestTag("about-update-status") and hasText(expected)
                compose.onNode(matcher, useUnmergedTree = true).assertIsDisplayed()
                val node = shownText(expected).single()
                val visible = Rect()
                val decor = activity.window.decorView
                assertTrue(decor.getGlobalVisibleRect(visible))
                val screen = IntArray(2)
                val window = IntArray(2)
                decor.getLocationOnScreen(screen)
                decor.getLocationInWindow(window)
                visible.offset(window[0] - screen[0], window[1] - screen[1])
                val bounds = node.boundsInWindow
                assertTrue(bounds.width + 1f >= node.size.width && bounds.height + 1f >= node.size.height)
                assertTrue(bounds.left >= visible.left && bounds.top >= visible.top &&
                    bounds.right <= visible.right && bounds.bottom <= visible.bottom)
                val layouts = mutableListOf<TextLayoutResult>()
                val action = requireNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
                compose.runOnIdle { assertTrue(action(layouts)) }
                val layout = layouts.single()
                assertEquals(LayoutDirection.Rtl, layout.layoutInput.layoutDirection)
                assertEquals(2f, layout.layoutInput.density.fontScale, 0.01f)
                assertFalse("status must not overflow", layout.hasVisualOverflow)
                assertTrue(layout.lineCount > 0 && (0 until layout.lineCount).none(layout::isLineEllipsized))
                assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
                assertFalse(node.config.contains(SemanticsActions.OnClick))
                compose.runOnIdle { surface.dispose() }
            }
        } finally {
            resources.updateConfiguration(oldConfiguration, resources.displayMetrics)
            resources.displayMetrics.scaledDensity = oldScaledDensity
            app.applicationInfo.flags = oldFlags
            locales.applicationLocales = oldLocales
        }
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun checkingUsesSimplifiedChineseResource() {
        val surface = make(UpdateStaticStatus.CHECKING)
        mount(surface)
        assertEquals("正在检查…", activity.getString(R.string.update_checking))
        awaitText(activity.getString(R.string.update_checking))
    }

    @Test @Config(qualifiers = "ja")
    fun verifyingUsesJapaneseResource() {
        val surface = make(UpdateStaticStatus.VERIFYING)
        mount(surface)
        assertEquals("検証しています…", activity.getString(R.string.update_verifying))
        awaitText(activity.getString(R.string.update_verifying))
    }

    private fun assertVisibleInTheme(expectedNight: Boolean) {
        val isNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        assertEquals(expectedNight, isNight)
        val surface = make(UpdateStaticStatus.CHECKING)
        mount(surface)
        val text = activity.getString(R.string.update_checking)
        awaitText(text)
        compose.onNode(hasTestTag("about-update-status") and hasText(text), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp-notnight")
    fun statusIsVisibleInLightTheme() = assertVisibleInTheme(false)

    @Test @Config(qualifiers = "en-w320dp-h480dp-night")
    fun statusIsVisibleInDarkTheme() = assertVisibleInTheme(true)

    @Test fun terminalDisposeBeforeAttachCannotCreateProcessorOrConsumeMessages() {
        val probe = Probe()
        val cold = make(UpdateStaticStatus.CHECKING, probe)
        compose.runOnIdle {
            cold.dispose()
            cold.view.visibility = View.VISIBLE
            activity.setContentView(cold.view)
            cold.view.createComposition()
        }
        compose.waitForIdle()
        assertTrue(cold.view.hasComposition)
        assertEquals(0, probe.created.get())
        assertEquals(0, probe.entered.get())
        assertTrue(probe.messages.isEmpty())
        assertTrue(shownText(activity.getString(R.string.update_checking)).isEmpty())
    }

    @Test fun temporaryDetachRestartsProcessorButTerminalDisposeCannotRestartIt() {
        val probe = Probe()
        val surface = make(UpdateStaticStatus.VERIFYING, probe)
        val expected = activity.getString(R.string.update_verifying)
        mount(surface)
        await { probe.created.get() == 1 && probe.entered.get() == 1 && shownText(expected).size == 1 }

        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        await { probe.exited.get() == 1 }
        assertTrue(shownText(expected).isEmpty())
        compose.runOnIdle { activity.setContentView(surface.view) }
        await { probe.created.get() == 2 && probe.entered.get() == 2 && shownText(expected).size == 1 }

        compose.runOnIdle { surface.dispose() }
        await { probe.exited.get() == 2 }
        compose.runOnIdle {
            surface.view.visibility = View.VISIBLE
            surface.view.createComposition()
        }
        compose.waitForIdle()
        assertTrue(surface.view.hasComposition)
        assertEquals(2, probe.created.get())
        assertEquals(2, probe.entered.get())
        assertEquals(2, probe.exited.get())
        assertTrue(shownText(expected).isEmpty())
    }
}
