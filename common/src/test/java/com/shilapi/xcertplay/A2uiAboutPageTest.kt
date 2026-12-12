package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiAboutPageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private var controllerReady = false
    private var returns = 0
    private var updates = 0
    private val title get() = activity.getString(R.string.diplay)
    private val tagline get() = activity.getString(R.string.settings_phone_about_tagline)
    private val description get() = activity.getString(R.string.settings_phone_about_description)
    private val licenseTitle get() = activity.getString(R.string.made_possible_by_open_source)
    private val licenseBody get() = activity.getString(R.string.receiver_based_on_xcertplay_licensed_under_gpl_3_0_diplay)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controllerReady = true
    }

    @After fun cleanup() {
        compose.runOnIdle {
            try {
                if (controllerReady) activity.setContentView(TextView(activity))
                if (::activity.isInitialized) activity.finish()
            } finally {
                if (controllerReady) controller.pause().stop().destroy()
            }
        }
    }

    private fun build(version: String): View = BrowserAboutPage.build(activity, version, updates = { parent ->
        parent.addView(Button(activity).apply {
            text = "Native update action"
            tag = "update-action"
            setOnClickListener { updates++ }
        })
    }, back = { returns++ })

    private fun waitForText(version: String) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        listOf(activity.getString(R.string.back), title, tagline, version, description, licenseTitle, licenseBody).all { text ->
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    @Test fun optionalBodySpacingDoesNotChangeTheDefault() {
        val defaultText = A2uiAboutTextView(activity, "default-body-spacing", listOf(AboutTextLine("Alpha", "body")))
        val compactText = A2uiAboutTextView(activity, "compact-body-spacing", listOf(AboutTextLine("Omega", "body")),
            bodyTopPaddingDp = 0)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(defaultText.view)
            addView(compactText.view)
        }
        activity.setContentView(container)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText("Alpha")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText("Omega")).fetchSemanticsNodes().size == 1 &&
                defaultText.view.height > 0 && compactText.view.height > 0
        }
        val difference = defaultText.view.height - compactText.view.height
        assertTrue(kotlin.math.abs(difference - 8f * activity.resources.displayMetrics.density) <= 1f)
        assertFalse(compose.onNodeWithText("Alpha").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        assertFalse(compose.onNodeWithText("Omega").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }

    @Test fun textSurfacesKeepNativeUpdateAndA2uiReturnInTheirOriginalOrder() {
        val root = build("0.2.13")
        activity.setContentView(root)
        waitForText("0.2.13")
        val content = (root as ScrollView).getChildAt(0) as LinearLayout
        val surfaces = descendants(content).filterIsInstance<ComposeView>().toList()
        assertEquals(3, surfaces.size)
        val back = surfaces[0]
        val introduction = surfaces[1]
        val openSource = surfaces[2]
        val update = descendants(content).filterIsInstance<Button>().single { it.tag == "update-action" }
        assertSame(content, back.parent)
        assertSame(content, introduction.parent)
        assertSame(content, update.parent)
        assertSame(content, openSource.parent)
        assertTrue(content.indexOfChild(back) < content.indexOfChild(introduction))
        assertTrue(content.indexOfChild(introduction) < content.indexOfChild(update))
        assertTrue(content.indexOfChild(update) < content.indexOfChild(openSource))
        val backNode = compose.onNodeWithText(activity.getString(R.string.back)).fetchSemanticsNode()
        assertEquals(Role.Button, backNode.config[SemanticsProperties.Role])
        assertTrue(backNode.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        val before = listOf(title, tagline, "0.2.13", description).map {
            compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top
        }
        assertEquals(before.sorted(), before)
        assertTrue(compose.onNodeWithText(licenseTitle).fetchSemanticsNode().boundsInRoot.top <
            compose.onNodeWithText(licenseBody).fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText(activity.getString(R.string.back)).performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); returns == 1 }
        update.performClick()
        assertEquals(1, returns)
        assertEquals(1, updates)
    }

    @Test fun staleReturnActionCannotNavigateAfterPageReplacement() {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val oldPage = BrowserAboutPage.build(activity, "0.2.13", backFactory = { host, back ->
            A2uiLocalActionButtonView(host, LocalSettingsAction.ABOUT_BACK, onAction = back,
                processorFactory = { catalog, handler ->
                    val delay = object : A2uiActionInterceptor {
                        override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                            captured.complete(Unit)
                            return withContext(NonCancellable) {
                                release.await()
                                handler.onInterceptAction(action).also { processed.incrementAndGet() }
                            }
                        }
                    }
                    A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delay))
                })
        }, back = { returns++ })
        try {
            activity.setContentView(oldPage)
            waitForText("0.2.13")
            compose.onNodeWithText(activity.getString(R.string.back)).performClick()
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); captured.isCompleted }
            assertEquals(0, returns)
            compose.runOnIdle { activity.setContentView(build("0.2.14")) }
            waitForText("0.2.14")
            release.complete(Unit)
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); processed.get() == 1 }
            assertEquals(0, returns)
            compose.onNodeWithText(activity.getString(R.string.back)).performClick()
            compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); returns == 1 }
        } finally { release.complete(Unit) }
    }

    @Test fun a2uiModelUpdateChangesRenderedCopyWithoutChangingHostInput() {
        lateinit var processor: Processor
        val input = listOf(AboutTextLine("Original heading", "h1"), AboutTextLine("Original body", "body"))
        val surface = A2uiAboutTextView(activity, "about-model-test", input,
            processorFactory = { catalog -> A2uiMessageProcessor(catalogs = listOf(catalog)).also { processor = it } })
        activity.setContentView(surface.view)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText("Original heading")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText("Original body")).fetchSemanticsNodes().size == 1
        }
        processor.processMessage(A2uiUpdateDataModelMessage("about-model-test", "/copy0", "Updated heading"))
        processor.processMessage(A2uiUpdateDataModelMessage("about-model-test", "/copy1", "Updated body"))
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText("Updated heading")).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodes(hasText("Updated body")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Original heading").assertDoesNotExist()
        compose.onNodeWithText("Original body").assertDoesNotExist()
        assertEquals("Original heading", input[0].text)
        assertEquals("Original body", input[1].text)
    }

    @Test fun onlyOriginalHeadingsAreHeadingsAndTextIsNotAnnouncedAsLiveStatus() {
        val root = build("0.2.13")
        activity.setContentView(root)
        waitForText("0.2.13")
        for (text in listOf(title, "0.2.13", licenseTitle)) {
            val config = compose.onNodeWithText(text).fetchSemanticsNode().config
            assertTrue(text, config.contains(SemanticsProperties.Heading))
            assertFalse(text, config.contains(SemanticsProperties.LiveRegion))
        }
        for (text in listOf(tagline, description, licenseBody)) {
            val config = compose.onNodeWithText(text).fetchSemanticsNode().config
            assertFalse(text, config.contains(SemanticsProperties.Heading))
            assertFalse(text, config.contains(SemanticsProperties.LiveRegion))
        }
    }

    @Test fun surfacesRestoreAfterReattachmentAndRebuilding() {
        val root = build("0.2.13")
        activity.setContentView(root)
        waitForText("0.2.13")
        compose.runOnIdle {
            activity.setContentView(TextView(activity))
            activity.setContentView(root)
        }
        waitForText("0.2.13")
        compose.runOnIdle { activity.setContentView(build("0.2.14")) }
        waitForText("0.2.14")
        compose.onNodeWithText("0.2.13").assertDoesNotExist()
    }

    @Test fun detachedSurfaceStopsItsProcessorAndReattachmentStartsOneNewProcessor() {
        val created = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val surface = A2uiAboutTextView(activity, "about-lifecycle-test", listOf(AboutTextLine("About", "h1")),
            processorFactory = { catalog ->
                created.incrementAndGet()
                val delegate = A2uiMessageProcessor(catalogs = listOf(catalog))
                object : Processor by delegate {
                    override suspend fun collectMessages() {
                        entered.incrementAndGet()
                        try { delegate.collectMessages() } finally { exited.incrementAndGet() }
                    }
                }
            })
        activity.setContentView(surface.view)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            entered.get() == 1 && compose.onAllNodes(hasText("About")).fetchSemanticsNodes().size == 1
        }
        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        compose.waitUntil(5_000) { exited.get() == 1 }
        compose.runOnIdle { activity.setContentView(surface.view) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            entered.get() == 2 && compose.onAllNodes(hasText("About")).fetchSemanticsNodes().size == 1
        }
        assertEquals(2, created.get())
        compose.runOnIdle { activity.setContentView(TextView(activity)) }
        compose.waitUntil(5_000) { exited.get() == 2 }
    }

    @Test fun narrowLargeTextDoesNotOverlapNativeUpdateAndRemainsScrollable() {
        activity.resources.configuration.fontScale = 1.5f
        @Suppress("DEPRECATION")
        activity.resources.displayMetrics.scaledDensity = activity.resources.displayMetrics.density * 1.5f
        val root = build("0.2.13") as ScrollView
        activity.setContentView(root)
        waitForText("0.2.13")
        val width = (320 * activity.resources.displayMetrics.density).toInt()
        val height = (480 * activity.resources.displayMetrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val content = root.getChildAt(0) as LinearLayout
        val surfaces = descendants(content).filterIsInstance<ComposeView>().toList()
        val update = descendants(content).filterIsInstance<Button>().single { it.tag == "update-action" }
        assertEquals(3, surfaces.size)
        assertTrue(surfaces.all { it.height > 0 })
        assertTrue(surfaces[0].bottom <= surfaces[1].top)
        assertTrue(surfaces[1].bottom <= update.top)
        assertTrue(update.bottom <= surfaces[2].top)
        assertTrue(content.height > root.height)
        for (text in listOf(description, licenseBody)) {
            val node = compose.onNodeWithText(text).fetchSemanticsNode()
            assertTrue(node.size.width > 0 && node.size.height > 0)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h480dp")
    fun chineseResourcesAreRenderedAndKeepTheirHeadingSemantics() {
        activity.setContentView(build("0.2.13"))
        waitForText("0.2.13")
        assertTrue(description.contains("安卓手机"))
        assertTrue(description.contains("车载浏览器"))
        assertTrue(compose.onNodeWithText(licenseTitle).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        assertFalse(compose.onNodeWithText(description).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }
}
