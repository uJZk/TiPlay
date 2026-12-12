package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateChannel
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiUpdateChannelViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>
    private var controllerResumed = false
    private lateinit var surface: A2uiUpdateChannelView
    private var channel = UpdateChannel.STABLE
    private var canChoose = true
    private val choices = mutableListOf<UpdateChannel>()
    private val messages = CopyOnWriteArrayList<A2uiServerToClientMessage>()
    private val processors = CopyOnWriteArrayList<Processor>()
    private val created = AtomicInteger()
    private val entered = AtomicInteger()
    private val exited = AtomicInteger()
    private val title get() = activity.getString(R.string.settings_update_channel)
    private val actionTag = "update-channel-action"
    private val cancelTag = "update-channel-cancel"
    private fun optionTag(value: UpdateChannel) = "update-channel-${value.name}"

    private fun processor(catalog: A2uiCatalog): Processor {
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
                try { actual.collectMessages() } finally { exited.incrementAndGet() }
            }
        }
    }

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controllerResumed = true
        surface = A2uiUpdateChannelView(activity, read = { channel }, canChoose = { canChoose },
            choose = { choices.add(it); channel = it }, processorFactory = ::processor)
        activity.setContentView(surface.view)
        awaitAction()
    }

    @After fun cleanup() {
        compose.runOnIdle {
            try {
                if (::surface.isInitialized) surface.dispose()
                if (::activity.isInitialized) activity.finish()
            } finally {
                if (::controller.isInitialized) {
                    if (controllerResumed) controller.pause().stop()
                    controller.destroy()
                }
            }
        }
    }

    private fun composition(view: A2uiUpdateChannelView): ComposeView =
        A2uiUpdateChannelView::class.java.getDeclaredField("compositionView").apply { isAccessible = true }.get(view) as ComposeView
    private fun nodes(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun awaitAction() = await { nodes(actionTag).size == 1 }
    // Only read the current iteration's already-created SDK objects after timeout.
    // These pinned alpha02 fields are diagnostic only: unavailable is not failure proof.
    private class IterationProcessor(val actual: Processor) {
        val entered = AtomicInteger()
        val exited = AtomicInteger()
    }

    private fun currentChannelProcessorDiagnostic(processor: Processor, expected: UpdateChannel): String {
        val surfaces = processor.activeSurfaces.value.toList()
        val perSurface = surfaces.map { sdkSurface ->
            val matches = runCatching {
                val model = sdkSurface.javaClass.getMethod("getDataModel").invoke(sdkSurface)
                model.javaClass.getMethod("get", androidx.a2ui.model.protocol.A2uiDataPath::class.java)
                    .invoke(model, androidx.a2ui.model.protocol.A2uiDataPath("/channel")) == listOf(expected.name)
            }.getOrNull()
            val registryState = runCatching {
                val registry = sdkSurface.javaClass.getMethod("getComponentRegistry").invoke(sdkSurface)
                val records = registry.javaClass.getDeclaredField("records").apply { isAccessible = true }.get(registry)
                val states = registry.javaClass.getDeclaredField("states").apply { isAccessible = true }.get(registry)
                val lock = registry.javaClass.getDeclaredField("registryLock").apply { isAccessible = true }
                    .get(registry) as java.util.concurrent.locks.ReentrantLock
                if (!lock.tryLock()) null else try {
                    val record = records.javaClass.getMethod("get", Any::class.java).invoke(records, "root")
                    val state = states.javaClass.getMethod("get", Any::class.java).invoke(states, "root")
                        as? androidx.compose.runtime.State<*>
                    val observed = state?.value
                    val recordKind = when (record?.javaClass?.name) {
                        null -> "missing"
                        "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Valid" -> "valid"
                        "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Error" -> "error"
                        else -> "other"
                    }
                    "record=$recordKind/statePresent=${state != null}/stateValid=${observed?.javaClass?.simpleName == "Valid"}" +
                        "/sameRecord=${state != null && observed === record}"
                } finally { lock.unlock() }
            }.getOrNull()
            "channelMatches=$matches/root=$registryState"
        }
        val pending = runCatching {
            val actors = processor.javaClass.getDeclaredField("activeActors").apply { isAccessible = true }
                .get(processor) as Map<*, *>
            actors.values.map { actor ->
                requireNotNull(actor)
                (actor.javaClass.getDeclaredField("pendingMessageCount").apply { isAccessible = true }
                    .get(actor) as AtomicInteger).get()
            }
        }.getOrNull()
        return "surfaces=${surfaces.size} surfaceStates=$perSurface actorPending=$pending"
    }

    private fun label(value: UpdateChannel): String = activity.getString(when (value) {
        UpdateChannel.STABLE -> R.string.settings_update_channel_stable
        UpdateChannel.BETA -> R.string.settings_update_channel_beta
    })
    private fun awaitChannel(value: UpdateChannel) = await {
        nodes(actionTag).size == 1 && compose.onAllNodes(hasText("$title · ${label(value)}")).fetchSemanticsNodes().size == 1
    }
    private fun open() {
        awaitAction()
        compose.onNodeWithTag(actionTag).performClick()
        await { UpdateChannel.entries.all { nodes(optionTag(it)).size == 1 } && nodes(cancelTag).size == 1 }
    }
    private fun selected(value: UpdateChannel): Boolean =
        compose.onNodeWithTag(optionTag(value)).fetchSemanticsNode().config[SemanticsProperties.Selected]
    private fun choose(value: UpdateChannel) {
        open()
        compose.onNodeWithTag(optionTag(value)).performClick()
        awaitAction()
    }
    @Suppress("UNCHECKED_CAST")
    private fun selectionCallback(): (UpdateChannel) -> Unit =
        A2uiUpdateChannelView::class.java.getDeclaredField("activeSelection").apply { isAccessible = true }
            .get(surface) as (UpdateChannel) -> Unit
    @Suppress("UNCHECKED_CAST")
    private fun cancelCallback(): () -> Unit =
        A2uiUpdateChannelView::class.java.getDeclaredField("activeCancel").apply { isAccessible = true }
            .get(surface) as () -> Unit

    @Test fun realModelUpdatesRenderedValueAndDialogWithoutChangingHost() {
        val field = A2uiUpdateChannelView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateModel = field.get(surface) as (List<String>) -> Unit
        compose.runOnIdle { updateModel(listOf("BETA")) }
        awaitChannel(UpdateChannel.BETA)
        assertEquals(UpdateChannel.STABLE, channel)
        assertTrue(choices.isEmpty())
        open()
        assertTrue(selected(UpdateChannel.BETA))
        assertFalse(selected(UpdateChannel.STABLE))
        compose.onNodeWithTag(cancelTag).performClick()
        compose.runOnIdle { surface.refresh() }
        awaitChannel(UpdateChannel.STABLE)
        choose(UpdateChannel.BETA)
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun bootstrapMessagesContainOnlyPublicChannelValuesAndFixedLocalizedOptions() {
        await { messages.any { it is A2uiUpdateComponentsMessage } && messages.any { it is A2uiUpdateDataModelMessage } }
        val data = messages.filterIsInstance<A2uiUpdateDataModelMessage>()
        assertTrue(data.all { it.surfaceId == "update-channel" && it.value in listOf(listOf("STABLE"), listOf("BETA")) })
        assertTrue(data.all { it.path.matches(Regex("/[A-Za-z][A-Za-z0-9_]*")) })
        val component = messages.filterIsInstance<A2uiUpdateComponentsMessage>().single().components.single()
        assertEquals("ChoicePicker", component.type)
        assertEquals(title, component.properties["label"])
        @Suppress("UNCHECKED_CAST")
        val options = component.properties["options"] as List<Map<String, Any?>>
        assertEquals(setOf("STABLE", "BETA"), options.map { it["value"] }.toSet())
        assertEquals(setOf(label(UpdateChannel.STABLE), label(UpdateChannel.BETA)), options.map { it["label"] }.toSet())
        // This probe sees processor.processMessage bootstrap messages. It does not
        // claim to observe all internal onValueChange writes or outbound events.
        // Bootstrap data consists only of the enum and fixed localized labels.
        assertTrue(component.properties.keys.all { it in setOf("label", "options", "value", "variant") })
        assertTrue(options.all { it.keys == setOf("label", "value") })
        assertEquals(mapOf("path" to data.single().path), component.properties["value"])
    }

    @Test fun rapidSelectionsAndExternalRefreshKeepNewestValue() {
        val expected = List(11) { if (it % 2 == 0) UpdateChannel.BETA else UpdateChannel.STABLE }
        expected.forEach { value -> choose(value); awaitChannel(value) }
        assertEquals(expected, choices)
        compose.runOnIdle { channel = UpdateChannel.STABLE; surface.refresh() }
        awaitChannel(UpdateChannel.STABLE)
        open()
        assertTrue(selected(UpdateChannel.STABLE))
        assertFalse(selected(UpdateChannel.BETA))
        compose.onNodeWithTag(cancelTag).performClick()
        awaitChannel(UpdateChannel.STABLE)
        assertEquals(expected, choices)
    }

    @Test fun doubleOpenAndCancelledDialogCannotApplyOldChoice() {
        val openAction = requireNotNull(compose.onNodeWithTag(actionTag).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        // Both actions are invoked while the original node is still attached and before recomposition.
        compose.runOnIdle { openAction(); openAction() }
        await { nodes(optionTag(UpdateChannel.STABLE)).size == 1 && nodes(optionTag(UpdateChannel.BETA)).size == 1 && nodes(cancelTag).size == 1 }
        val staleSelection = selectionCallback()
        val staleCancel = cancelCallback()
        compose.onNodeWithTag(cancelTag).performClick()
        awaitAction()
        open()
        compose.runOnIdle { staleSelection(UpdateChannel.BETA); staleCancel() }
        assertTrue(choices.isEmpty())
        assertEquals(1, nodes(optionTag(UpdateChannel.BETA)).size)
        compose.onNodeWithTag(optionTag(UpdateChannel.BETA)).performClick()
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun choosingCurrentChannelIsANoop() {
        choose(UpdateChannel.STABLE)
        awaitChannel(UpdateChannel.STABLE)
        assertTrue(choices.isEmpty())
        choose(UpdateChannel.BETA)
        awaitChannel(UpdateChannel.BETA)
        choose(UpdateChannel.BETA)
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun explicitRefreshInvalidatesAnOpenChoice() {
        open()
        val oldSelection = selectionCallback()
        val oldCancel = cancelCallback()
        compose.runOnIdle { surface.refresh(invalidateOpenDialog = true); oldSelection(UpdateChannel.BETA); oldCancel() }
        awaitChannel(UpdateChannel.STABLE)
        assertTrue(choices.isEmpty())
        open()
        compose.runOnIdle { oldSelection(UpdateChannel.BETA); oldCancel() }
        assertEquals(1, nodes(optionTag(UpdateChannel.BETA)).size)
        assertTrue(choices.isEmpty())
        compose.onNodeWithTag(optionTag(UpdateChannel.BETA)).performClick()
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun completedSelectionRejectsASecondCallbackInTheSameFrame() {
        open()
        val selection = selectionCallback()
        compose.runOnIdle { selection(UpdateChannel.BETA); selection(UpdateChannel.STABLE) }
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun unavailableWhileDialogIsOpenRejectsOldChoiceAndCanBeReenabled() {
        open()
        val oldSelection = selectionCallback()
        val oldCancel = cancelCallback()
        compose.runOnIdle {
            canChoose = false
            surface.refresh()
            // Exercise callbacks before the next frame rather than trusting disabled UI.
            oldSelection(UpdateChannel.BETA)
            oldCancel()
        }
        assertEquals(UpdateChannel.STABLE, channel)
        assertTrue(choices.isEmpty())
        awaitAction()
        compose.onNodeWithTag(actionTag).assertIsNotEnabled()
        assertTrue(nodes(optionTag(UpdateChannel.BETA)).isEmpty())
        compose.runOnIdle { canChoose = true; surface.refresh() }
        awaitAction()
        compose.onNodeWithTag(actionTag).assertIsEnabled()
        choose(UpdateChannel.BETA)
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun liveGuardRejectsChoiceBeforeHostHasRefreshedDisabledUi() {
        open()
        val selection = selectionCallback()
        compose.runOnIdle { canChoose = false; selection(UpdateChannel.BETA) }
        assertEquals(UpdateChannel.STABLE, channel)
        assertTrue(choices.isEmpty())
        awaitAction()
        compose.onNodeWithTag(actionTag).assertIsNotEnabled()
        assertTrue(nodes(optionTag(UpdateChannel.BETA)).isEmpty())
        compose.runOnIdle { canChoose = true; surface.refresh() }
        awaitAction()
        compose.onNodeWithTag(actionTag).assertIsEnabled()
        choose(UpdateChannel.BETA)
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun terminalDisposeBeforeFirstAttachDoesNotStartProcessor() {
        val createdBeforeAttach = AtomicInteger()
        val messagesBeforeAttach = AtomicInteger()
        val enteredBeforeAttach = AtomicInteger()
        val cold = A2uiUpdateChannelView(activity, read = { channel }, canChoose = { canChoose },
            choose = { choices.add(it) }, processorFactory = { catalog ->
                createdBeforeAttach.incrementAndGet()
                val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                object : Processor by actual {
                    override fun processMessage(message: A2uiServerToClientMessage) {
                        messagesBeforeAttach.incrementAndGet(); actual.processMessage(message)
                    }
                    override suspend fun collectMessages() {
                        enteredBeforeAttach.incrementAndGet(); actual.collectMessages()
                    }
                }
            })
        try {
            compose.runOnIdle {
                cold.dispose()
                cold.view.visibility = View.VISIBLE
                activity.setContentView(cold.view)
                composition(cold).createComposition()
            }
            compose.waitForIdle()
            assertTrue(composition(cold).hasComposition)
            assertEquals(0, createdBeforeAttach.get())
            assertEquals(0, messagesBeforeAttach.get())
            assertEquals(0, enteredBeforeAttach.get())
            assertTrue(nodes(actionTag).isEmpty())
            assertTrue(choices.isEmpty())
        } finally { compose.runOnIdle { cold.dispose() } }
    }

    @Test fun detachReattachAndTerminalDisposeInvalidateOldDialogsAndProcessor() {
        open()
        val oldSelection = selectionCallback()
        val oldCancel = cancelCallback()
        compose.runOnIdle {
            activity.setContentView(TextView(activity))
            oldSelection(UpdateChannel.BETA)
            oldCancel()
        }
        await { exited.get() == 1 }
        assertTrue(choices.isEmpty())
        compose.runOnIdle { activity.setContentView(surface.view) }
        await { created.get() == 2 && entered.get() == 2 && nodes(actionTag).size == 1 }
        open()
        compose.runOnIdle { oldSelection(UpdateChannel.BETA); oldCancel() }
        assertTrue(choices.isEmpty())
        assertEquals(1, nodes(optionTag(UpdateChannel.BETA)).size)
        compose.onNodeWithTag(optionTag(UpdateChannel.BETA)).performClick()
        awaitChannel(UpdateChannel.BETA)
        open()
        val disposedSelection = selectionCallback()
        val disposedCancel = cancelCallback()
        compose.runOnIdle { surface.dispose(); disposedSelection(UpdateChannel.STABLE); disposedCancel() }
        await { exited.get() == 2 }
        assertEquals(listOf(UpdateChannel.BETA), choices)
        compose.runOnIdle { surface.view.visibility = View.VISIBLE; composition(surface).createComposition() }
        compose.waitForIdle()
        assertEquals(2, created.get())
        assertEquals(2, entered.get())
        assertTrue(nodes(actionTag).isEmpty())
    }

    @Test fun hidingAttachedSurfaceRetiresOldDialogCallbacks() {
        open()
        val oldSelection = selectionCallback()
        val oldCancel = cancelCallback()
        compose.runOnIdle {
            assertTrue(surface.view.isAttachedToWindow)
            surface.view.visibility = View.GONE
            assertTrue(surface.view.isAttachedToWindow)
            surface.view.visibility = View.VISIBLE
            oldSelection(UpdateChannel.BETA)
            oldCancel()
        }
        assertTrue(choices.isEmpty())
        assertEquals(UpdateChannel.STABLE, channel)
        awaitAction()
        open()
        compose.runOnIdle { oldSelection(UpdateChannel.BETA); oldCancel() }
        assertTrue(choices.isEmpty())
        assertEquals(1, nodes(optionTag(UpdateChannel.BETA)).size)
        compose.onNodeWithTag(optionTag(UpdateChannel.BETA)).performClick()
        awaitChannel(UpdateChannel.BETA)
        assertEquals(listOf(UpdateChannel.BETA), choices)
    }

    @Test fun hiddenAcrossFramesRetainsProcessorAndAppliesExternalRefresh() {
        open()
        val oldSelection = selectionCallback()
        val oldCancel = cancelCallback()
        compose.runOnIdle { surface.view.visibility = View.GONE }
        compose.waitForIdle()
        assertTrue(surface.view.isAttachedToWindow)
        assertEquals(1, created.get())
        assertEquals(1, entered.get())
        assertEquals(0, exited.get())
        compose.runOnIdle {
            channel = UpdateChannel.BETA
            surface.refresh()
        }
        compose.waitForIdle()
        compose.runOnIdle { surface.view.visibility = View.VISIBLE }
        awaitChannel(UpdateChannel.BETA)
        assertEquals(1, created.get())
        assertEquals(1, entered.get())
        assertEquals(0, exited.get())
        compose.runOnIdle { oldSelection(UpdateChannel.STABLE); oldCancel() }
        assertEquals(UpdateChannel.BETA, channel)
        assertTrue(choices.isEmpty())
        open()
        assertTrue(selected(UpdateChannel.BETA))
        compose.onNodeWithTag(optionTag(UpdateChannel.STABLE)).performClick()
        awaitChannel(UpdateChannel.STABLE)
        assertEquals(listOf(UpdateChannel.STABLE), choices)
    }

    @Test fun cancellingDialogRestoresFocusedChannelAction() {
        compose.runOnIdle { controller.windowFocusChanged(true) }
        compose.onNodeWithTag(actionTag).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag(actionTag).assertIsFocused()
        open()
        compose.onNodeWithTag(cancelTag).performClick()
        awaitAction()
        compose.onNodeWithTag(actionTag).assertIsFocused()
    }

    @Test fun controlsExposeLocalizedLabelsSelectionRolesAndTouchSize() {
        val action = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
        assertEquals(Role.Button, action.config[SemanticsProperties.Role])
        assertTrue(action.config.contains(SemanticsActions.OnClick))
        assertTrue(action.config.contains(SemanticsActions.RequestFocus))
        assertTrue(action.config.contains(SemanticsProperties.Focused))
        assertTrue(action.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        assertTrue(hasText("$title · ${label(UpdateChannel.STABLE)}").matches(compose.onNodeWithTag(actionTag).fetchSemanticsNode()))
        open()
        for (value in UpdateChannel.entries) {
            val node = compose.onNodeWithTag(optionTag(value)).fetchSemanticsNode()
            assertEquals(Role.RadioButton, node.config[SemanticsProperties.Role])
            assertEquals(value == UpdateChannel.STABLE, node.config[SemanticsProperties.Selected])
            assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
            assertTrue(hasText(label(value)).matches(compose.onNodeWithTag(optionTag(value)).fetchSemanticsNode()))
        }
        compose.onNodeWithTag(cancelTag).performClick()
        awaitAction()
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun localizedChannelAndStatusAreUntruncatedAndAccessibleAtLargeText() {
        val resources = intArrayOf(
            R.string.settings_update_channel_checking_short,
            R.string.settings_update_channel_no_update_short,
            R.string.settings_update_channel_available_short,
            R.string.settings_update_channel_failed_short,
        )
        val locales = listOf("en", "ar", "es", "ja", "ru", "uk", "zh-CN", "zh-TW")
        val original = android.content.res.Configuration(activity.resources.configuration)
        val originalDirection = activity.window.decorView.layoutDirection
        val originalFlags = activity.applicationInfo.flags
        // The Robolectric fixture does not merge mobile's supportsRtl manifest flag.
        activity.applicationInfo.flags = originalFlags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        lateinit var viewport: android.widget.ScrollView
        var viewportWidthDp = 320
        fun layoutViewport() {
            val width = (viewportWidthDp * activity.resources.displayMetrics.density).toInt()
            val height = (360 * activity.resources.displayMetrics.density).toInt()
            activity.window.decorView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            activity.window.decorView.layout(0, 0, width, height)
        }
        fun measuredText(tag: String): Pair<androidx.compose.ui.semantics.SemanticsNode, androidx.compose.ui.text.TextLayoutResult> {
            val node = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            return node to layouts.single()
        }
        fun assertEntirelyVisible(tag: String, expected: String) {
            val (node, layout) = measuredText(tag)
            val diagnostic = "$tag [$expected] node=${node.size} layout=${layout.size} lines=${layout.lineCount}"
            assertEquals(diagnostic, expected, layout.layoutInput.text.text)
            assertEquals(diagnostic, 1.5f, layout.layoutInput.density.fontScale, 0.01f)
            assertEquals(diagnostic, expected.length, layout.getLineEnd(layout.lineCount - 1, true))
            assertFalse(diagnostic, layout.didOverflowHeight)
            for (line in 0 until layout.lineCount) {
                assertFalse(diagnostic, layout.isLineEllipsized(line))
                assertTrue(diagnostic, layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <= node.size.width + 1f)
                assertTrue(diagnostic, layout.getLineTop(line) >= -1f && layout.getLineBottom(line) <= node.size.height + 1f)
            }
            val button = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
            assertTrue(diagnostic, node.boundsInWindow.left >= button.boundsInWindow.left - 1f &&
                node.boundsInWindow.right <= button.boundsInWindow.right + 1f &&
                node.boundsInWindow.top >= button.boundsInWindow.top - 1f &&
                node.boundsInWindow.bottom <= button.boundsInWindow.bottom + 1f)
        }
        try {
            for (tag in locales) for (widthDp in listOf(320, 480)) {
                val locale = java.util.Locale.forLanguageTag(tag)
                viewportWidthDp = widthDp
                // Each factory belongs only to the view created in this locale/width
                // iteration. Never choose an instance from the test's historical list.
                val iterationCreated = AtomicInteger()
                val iterationLatest = java.util.concurrent.atomic.AtomicReference<IterationProcessor?>()
                lateinit var iterationSurface: A2uiUpdateChannelView
                compose.runOnIdle {
                    surface.dispose()
                    val configuration = android.content.res.Configuration(original).apply {
                        setLocale(locale); setLayoutDirection(locale); fontScale = 1.5f
                    }
                    @Suppress("DEPRECATION")
                    activity.resources.updateConfiguration(configuration, activity.resources.displayMetrics)
                    activity.window.decorView.layoutDirection = configuration.layoutDirection
                    iterationSurface = A2uiUpdateChannelView(activity, read = { channel }, canChoose = { canChoose },
                        choose = { choices.add(it); channel = it }, processorFactory = { catalog ->
                            created.incrementAndGet()
                            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
                            processors.add(actual)
                            val iteration = IterationProcessor(actual)
                            iterationCreated.incrementAndGet()
                            iterationLatest.set(iteration)
                            object : Processor by actual {
                                override fun processMessage(message: A2uiServerToClientMessage) {
                                    messages.add(message)
                                    actual.processMessage(message)
                                }
                                override suspend fun collectMessages() {
                                    entered.incrementAndGet()
                                    iteration.entered.incrementAndGet()
                                    try { actual.collectMessages() } finally {
                                        iteration.exited.incrementAndGet()
                                        exited.incrementAndGet()
                                    }
                                }
                            }
                        })
                    surface = iterationSurface
                    surface.view.layoutDirection = configuration.layoutDirection
                    val filler = (500 * activity.resources.displayMetrics.density).toInt()
                    val content = android.widget.LinearLayout(activity).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        addView(View(activity), android.widget.LinearLayout.LayoutParams(-1, filler))
                        addView(surface.view, android.widget.LinearLayout.LayoutParams(-1, -2))
                        addView(View(activity), android.widget.LinearLayout.LayoutParams(-1, filler))
                    }
                    viewport = android.widget.ScrollView(activity).apply { addView(content) }
                    activity.setContentView(viewport)
                    layoutViewport()
                }
                var lastActionNodeCount: Int? = null
                try {
                    await { nodes(actionTag).size.also { lastActionNodeCount = it } == 1 }
                } catch (original: androidx.compose.ui.test.ComposeTimeoutException) {
                    // Capture counters and geometry without registering any SDK observer.
                    // A failure in diagnostics never replaces the original timeout.
                    val diagnostics = runCatching {
                        val latest = iterationLatest.get()
                        var viewState = "unavailable"
                        var expectedChannel: UpdateChannel? = null
                        compose.runOnUiThread {
                            val host = iterationSurface.view
                            val inner = composition(iterationSurface)
                            expectedChannel = channel
                            viewState = "sameView=${surface === iterationSurface}" +
                                "/attached=${host.isAttachedToWindow}/shown=${host.isShown}" +
                                "/size=${host.width}x${host.height}" +
                                "/composeAttached=${inner.isAttachedToWindow}/composeShown=${inner.isShown}" +
                                "/composeSize=${inner.width}x${inner.height}"
                        }
                        val sdk = if (latest != null && expectedChannel != null)
                            currentChannelProcessorDiagnostic(latest.actual, requireNotNull(expectedChannel)) else "unavailable"
                        "locale=$tag/widthDp=$widthDp view=$viewState" +
                            " iterationFactoryCreated=${iterationCreated.get()}" +
                            " latestProcessorPresent=${latest != null}" +
                            " latestCollectorEntered=${latest?.entered?.get()} latestCollectorExited=${latest?.exited?.get()}" +
                            " lastActionNodes=$lastActionNodeCount $sdk"
                    }.getOrElse { diagnosticFailure -> "diagnosticUnavailable=${diagnosticFailure.javaClass.simpleName}" }
                    throw AssertionError("Update-channel timeout: $diagnostics", original)
                }
                assertEquals("$tag locale must be installed on activity", locale.language,
                    activity.resources.configuration.locales[0].language)
                assertEquals("$tag direction must match locale", if (tag == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR,
                    surface.view.layoutDirection)
                var channelHeight: Int? = null
                for (selected in UpdateChannel.entries) {
                    compose.runOnIdle { channel = selected; surface.setStatus(null); surface.refresh(); layoutViewport() }
                    val channelName = activity.getString(if (selected == UpdateChannel.STABLE)
                        R.string.settings_update_channel_stable else R.string.settings_update_channel_beta)
                    val expectedMain = activity.getString(R.string.settings_update_channel) + " · " + channelName
                    await {
                        compose.onAllNodes(hasTestTag("update-channel-main-label"), useUnmergedTree = true)
                            .fetchSemanticsNodes().any { node -> node.config.contains(SemanticsProperties.Text) &&
                                node.config[SemanticsProperties.Text].any { it.text == expectedMain } }
                    }
                    compose.runOnIdle { layoutViewport() }
                    val originalButton = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
                    val originalHeight = originalButton.size.height
                    channelHeight?.let { assertEquals("$tag switching channels must not change button height", it, originalHeight) }
                    channelHeight = originalHeight
                    val location = IntArray(2)
                    viewport.getLocationInWindow(location)
                    val viewportBottom = location[1] + viewport.height - viewport.paddingBottom
                    compose.runOnIdle {
                        viewport.scrollBy(0, (originalButton.boundsInWindow.bottom - viewportBottom + 4f).toInt())
                    }
                    val baselineScroll = viewport.scrollY
                    val placed = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
                    assertTrue("$tag button must start visible at bottom", placed.boundsInWindow.bottom <= viewportBottom + 1f &&
                        placed.boundsInWindow.bottom >= viewportBottom - 6f)
                    for (id in resources) {
                        val expected = activity.getString(id)
                        compose.runOnIdle { surface.setStatus(expected) }
                        await {
                            compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true)
                                .fetchSemanticsNodes().any { node -> node.config.contains(SemanticsProperties.Text) &&
                                    node.config[SemanticsProperties.Text].any { it.text == expected } }
                        }
                        compose.runOnIdle { layoutViewport() }
                        assertEntirelyVisible("update-channel-main-label", expectedMain)
                        assertEntirelyVisible("update-channel-inline-status", expected)
                        assertEquals("$tag status must not move the viewport", baselineScroll, viewport.scrollY)
                        val (mainNode, mainLayout) = measuredText("update-channel-main-label")
                        val (statusNode, statusLayout) = measuredText("update-channel-inline-status")
                        val expectedDirection = if (tag == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl
                            else androidx.compose.ui.unit.LayoutDirection.Ltr
                        assertEquals("$tag main layout direction", expectedDirection, mainLayout.layoutInput.layoutDirection)
                        assertEquals("$tag status layout direction", expectedDirection, statusLayout.layoutInput.layoutDirection)
                        if (widthDp >= 480) {
                            if (tag == "ar") assertTrue("RTL status must precede label", statusNode.boundsInWindow.right <= mainNode.boundsInWindow.left)
                            else assertTrue("LTR label must precede status", mainNode.boundsInWindow.right <= statusNode.boundsInWindow.left)
                        } else {
                            assertTrue("narrow status must follow the full main label", statusNode.boundsInWindow.top >= mainNode.boundsInWindow.bottom)
                        }
                        val button = compose.onNodeWithTag(actionTag).fetchSemanticsNode()
                        assertEquals("$tag result must not change button height", originalHeight, button.size.height)
                        assertTrue("$tag status must remain visible at the viewport edge",
                            statusNode.boundsInWindow.bottom <= viewportBottom + 1f &&
                                statusNode.boundsInWindow.top >= location[1] + viewport.paddingTop - 1f)
                        val spoken = button.config[SemanticsProperties.Text].map { it.text }
                        assertEquals("$tag status must be present once in merged button semantics", 1, spoken.count { it == expected })
                        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite, button.config[SemanticsProperties.LiveRegion])
                    }
                }
            }
        } finally {
            compose.runOnIdle {
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(original, activity.resources.displayMetrics)
                activity.window.decorView.layoutDirection = originalDirection
                activity.applicationInfo.flags = originalFlags
            }
        }
    }
}
