package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.Button
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateCheckResult
import com.shilapi.xcertplay.update.UpdateCheckOutcome
import com.shilapi.xcertplay.update.UpdateRelease
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Activity-level regression using synthetic metadata and captured check workers; no network is used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class AboutUpdateCheckActionIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var originalFlags = 0
    private val workers = mutableListOf<Runnable>()
    private val release = UpdateRelease("v999999.0.0", "app.apk", "https://example.com/app.apk", "https://example.com/SHA256SUMS.txt")

    @Before fun setup() {
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
    }

    @After fun cleanup() {
        try {
            controller?.pause()?.stop()?.destroy()
            UpdateAvailability.clearAllForTest(app)
        } finally {
            app.applicationInfo.flags = originalFlags
        }
    }

    private fun start(factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null): DiPlayActivity {
        val c = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        // The factory must be injected before onCreate builds the initial surface.
        if (factory != null) c.get().updateCheckProcessorFactory = factory
        controller = c.create().start().resume().visible()
        return c.get().also { it.updateCheckWorker = { task -> workers.add(task) } }
    }

    // These tests exercise a user clicking a foreground About page. Robolectric does
    // not necessarily give a newly resumed Activity window focus on its own.
    private fun focusForegroundAbout(activity: DiPlayActivity) {
        compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
        assertTrue("foreground About requires window focus", activity.window.decorView.hasWindowFocus())
    }

    private class ActionProbe {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val firstAction = AtomicReference<A2uiUserAction?>(null)
        val firstHandler = AtomicReference<A2uiActionInterceptor?>(null)
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (firstAction.compareAndSet(null, action)) {
                        firstHandler.set(handler)
                        captured.complete(Unit)
                        return withContext(NonCancellable) {
                            release.await()
                            handler.onInterceptAction(action).also { processed.incrementAndGet() }
                        }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
        }
    }

    private class DelayedSecondProcessor {
        val created = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val order = created.incrementAndGet()
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(handler))
            return object : Processor by actual {
                override suspend fun collectMessages() {
                    if (order == 2) {
                        entered.complete(Unit)
                        release.await()
                    }
                    actual.collectMessages()
                }
            }
        }
    }

    /** Captures a real old event and separately blocks the rebuilt row processor. */
    private class StopRestartProbe {
        val actionCaptured = CompletableDeferred<Unit>()
        val releaseAction = CompletableDeferred<Unit>()
        val actionProcessed = AtomicInteger()
        val secondProcessorEntered = CompletableDeferred<Unit>()
        val releaseProcessor = CompletableDeferred<Unit>()
        private val created = AtomicInteger()

        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val order = created.incrementAndGet()
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (actionCaptured.complete(Unit)) return withContext(NonCancellable) {
                        releaseAction.await()
                        handler.onInterceptAction(action).also { actionProcessed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { actionProcessed.incrementAndGet() }
                }
            }
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
            return object : Processor by actual {
                override suspend fun collectMessages() {
                    if (order == 2) {
                        secondProcessorEntered.complete(Unit)
                        releaseProcessor.await()
                    }
                    actual.collectMessages()
                }
            }
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun checkButton(activity: DiPlayActivity): View? =
        activity.window.decorView.findViewWithTag("update_check_action")
    private fun awaitCheck(activity: DiPlayActivity): View {
        await { checkButton(activity)?.isAttachedToWindow == true }
        return requireNotNull(checkButton(activity))
    }
    private fun checkControl(activity: DiPlayActivity): A2uiUpdateCheckActionView? =
        ReflectionHelpers.getField(activity, "updateCheckControl")
    private fun checkFocused(activity: DiPlayActivity) = checkControl(activity)?.hasFocus() == true
    // Safe diagnostics only: focus types and booleans, no user text or paths.
    private fun focusDiagnostic(activity: DiPlayActivity, original: View): String {
        val host = ReflectionHelpers.getField<View>(activity, "updateRowHost")
        fun describe(view: View?): String = if (view == null) "null" else
            "${view.javaClass.simpleName}(isHost=${view === host},isOriginal=${view === original}," +
                "isCheckTag=${view.tag == "update_check_action"},focused=${view.isFocused})"
        val chain = generateSequence(original) { it.parent as? View }
            .take(12).joinToString(">") { it.javaClass.simpleName }
        val pending = ReflectionHelpers.getField<Any?>(activity, "clearPendingUpdateCheckFocus") != null
        return "hostAttached=${host.isAttachedToWindow},hostFocused=${host.isFocused},hostHasFocus=${host.hasFocus()}," +
            "hostFocusable=${host.isFocusable},hostTouchFocusable=${host.isFocusableInTouchMode}," +
            "findFocus=${describe(host.findFocus())},currentFocus=${describe(activity.currentFocus)}," +
            "originalAttached=${original.isAttachedToWindow},originalFocused=${checkFocused(activity)}," +
            "originalShown=${original.isShown},pending=$pending,chain=$chain"
    }

    private fun clickCheck(activity: DiPlayActivity) {
        assertNotNull(checkButton(activity))
        compose.onNodeWithTag("update_check_action").performClick()
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun stage(activity: DiPlayActivity, name: String) {
        val type = activity.javaClass.declaredClasses.single { it.simpleName == "UpdateStage" }
        val value = requireNotNull(type.enumConstants).single { (it as Enum<*>).name == name }
        ReflectionHelpers.setField(activity, "updateStage", value)
    }
    private fun stageName(activity: DiPlayActivity) =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name
    private fun generation(activity: DiPlayActivity) = ReflectionHelpers.getField<Int>(activity, "updateGeneration")
    private fun render(activity: DiPlayActivity) = ReflectionHelpers.callInstanceMethod<Void>(activity, "render")
    private fun syntheticBackground(value: UpdateRelease?) {
        val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = true))
        assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, value, failed = false))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Robolectric decor wheel verifies the action is reachable, not automatically revealed. */
    private fun assertDownloadActionReachable(activity: DiPlayActivity) {
        await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
        val decor = activity.window.decorView
        val scroll = descendants(decor).filterIsInstance<ScrollView>().first()
        fun fits(): Boolean {
            val node = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
            var result = false
            compose.runOnUiThread {
                val at = IntArray(2)
                scroll.getLocationInWindow(at)
                val visible = android.graphics.Rect()
                if (scroll.getLocalVisibleRect(visible)) {
                    visible.offset(at[0] - scroll.scrollX, at[1] - scroll.scrollY)
                    val left = maxOf(visible.left, at[0] + scroll.paddingLeft)
                    val top = maxOf(visible.top, at[1] + scroll.paddingTop)
                    val right = minOf(visible.right, at[0] + scroll.width - scroll.paddingRight)
                    val bottom = minOf(visible.bottom, at[1] + scroll.height - scroll.paddingBottom)
                    val x = node.positionInWindow.x; val y = node.positionInWindow.y
                    result = node.layoutInfo.isPlaced && node.size.width > 0 && node.size.height > 0 &&
                        x >= left && y >= top && x + node.size.width <= right && y + node.size.height <= bottom &&
                        node.boundsInWindow.left <= x + .5f && node.boundsInWindow.top <= y + .5f &&
                        node.boundsInWindow.right >= x + node.size.width - .5f && node.boundsInWindow.bottom >= y + node.size.height - .5f
                }
            }
            return result
        }
        var moves = 0
        while (!fits() && moves < 24) {
            val node = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
            val before = scroll.scrollY
            var accepted = false
            compose.runOnUiThread {
                val sl = IntArray(2); val dl = IntArray(2)
                scroll.getLocationInWindow(sl); decor.getLocationInWindow(dl)
                val direction = if (node.positionInWindow.y < sl[1] + scroll.paddingTop) 1f else -1f
                val props = android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE }
                val coords = android.view.MotionEvent.PointerCoords().apply {
                    x = sl[0] - dl[0] + scroll.width * .5f
                    y = sl[1] - dl[1] + scroll.height * .5f
                    setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, direction)
                }
                val now = android.os.SystemClock.uptimeMillis()
                val event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_SCROLL,
                    1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
                accepted = try { decor.dispatchGenericMotionEvent(event) } finally { event.recycle() }
            }
            assertTrue("decor accepts the synthetic wheel", accepted)
            await { scroll.scrollY != before }
            moves++
        }
        assertTrue("download action is reachable in the real viewport", fits())
        compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled()
            .assertTextEquals(activity.getString(R.string.update_download))
    }

    @Test fun pausedPhoneAboutDownloadButtonCannotStartUntilResumed() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        val captured = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val oldDelivered = CompletableDeferred<Unit>()
        val entries = AtomicInteger()
        val firstRouteValid = AtomicBoolean(false)
        val secondRouteValid = AtomicBoolean(false)
        val downloads = AtomicInteger()
        val processors = java.util.concurrent.CopyOnWriteArrayList<Processor>()
        val factory: (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, handler ->
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action !is androidx.a2ui.model.protocol.A2uiEventAction || action.eventName != "download_update") {
                        return handler.onInterceptAction(action)
                    }
                    val routeValid = action.surfaceId == "about-update-check" && action.componentId == "root" &&
                        action.context.keys == setOf("nonce") && (action.context["nonce"] as? String)?.isNotEmpty() == true
                    return withContext(NonCancellable) {
                        when (entries.incrementAndGet()) {
                            1 -> {
                                firstRouteValid.set(routeValid)
                                captured.complete(Unit)
                                releaseOld.await()
                                handler.onInterceptAction(action).also { oldDelivered.complete(Unit) }
                            }
                            2 -> {
                                secondRouteValid.set(routeValid)
                                handler.onInterceptAction(action)
                            }
                            else -> error("unexpected additional download action")
                        }
                    }
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate)).also { processors.add(it) }
        }
        try {
            UpdateAvailability.save(app, release)
            val c = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
            c.get().scheduleOpenUpdateCheck = {}
            c.get().updateCheckProcessorFactory = factory
            c.get().updateDownloadWorker = { downloads.incrementAndGet() }
            controller = c.create().start().resume().visible()
            val activity = c.get()
            compose.runOnIdle { c.windowFocusChanged(true) }
            assertTrue("the resumed window must have focus", activity.hasWindowFocus())
            await { checkControl(activity)?.isStableMode() == true && processors.size == 1 &&
                processors.single().activeSurfaces.value.size == 1 &&
                compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
            val original = requireNotNull(checkControl(activity))
            val oldProcessor = processors.single()
            val oldSurface = oldProcessor.activeSurfaces.value.single()
            var oldBinding: Any? = null
            compose.runOnIdle {
                val window = requireNotNull(activity.window.decorView.windowToken)
                assertTrue("the action host is attached to the focused window", original.view.isAttachedToWindow &&
                    original.view.isShown && original.view.windowToken === window)
                oldBinding = requireNotNull(original.stableBindingToken())
                assertTrue("the old binding is live before pause", original.isLiveBinding(oldBinding))
            }
            assertDownloadActionReachable(activity)
            compose.onNodeWithTag("update_download_action").performClick()
            await { captured.isCompleted }
            assertTrue("the first action uses the real allowlisted SDK route and opaque context", firstRouteValid.get())
            assertEquals("a captured action has not yet started a download", 0, downloads.get())
            compose.runOnIdle {
                c.pause()
                assertTrue("the retiring action host remains attached while paused", original.view.isAttachedToWindow)
                assertFalse("the old binding is retired on pause", original.isLiveBinding(oldBinding))
            }
            // Compose is disposed on pause: release the real queued SDK event while
            // paused instead of invoking a detached semantics callback as a physical click.
            releaseOld.complete(Unit)
            await { oldDelivered.isCompleted }
            assertEquals("the paused action cannot start a download", 0, downloads.get())
            compose.runOnIdle {
                c.resume()
                c.windowFocusChanged(true)
            }
            assertTrue("the resumed window must regain focus", activity.hasWindowFocus())
            await { checkControl(activity)?.let { it !== original && it.isStableMode() } == true &&
                processors.size == 2 && processors.last().activeSurfaces.value.size == 1 &&
                compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
            assertNotSame("resume creates a new processor", oldProcessor, processors.last())
            assertNotSame("resume creates a new surface", oldSurface, processors.last().activeSurfaces.value.single())
            assertDownloadActionReachable(activity)
            compose.onNodeWithTag("update_download_action").performClick()
            await { downloads.get() == 1 }
            assertTrue("the resumed click enters the real SDK on the download route", secondRouteValid.get())
            assertEquals("exactly the old and new SDK events were observed", 2, entries.get())
            assertEquals("exactly one new download is scheduled", 1, downloads.get())
        } finally {
            releaseOld.complete(Unit)
            controller?.let { active ->
                if (!active.get().isDestroyed) {
                    if (active.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) active.pause()
                    if (active.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) active.stop()
                    active.destroy()
                }
            }
            controller = null
            AirPlayPersistence.saveRunMode(app, originalMode)
        }
    }

    @Test fun everyStageThatOfferedCheckingStillStartsOneManualCheck() {
        val activity = start()
        focusForegroundAbout(activity)
        for (name in listOf("IDLE", "FAILED", "AVAILABLE", "READY")) {
            compose.runOnIdle {
                stage(activity, name)
                render(activity)
            }
            awaitCheck(activity)
            val before = workers.size
            val previousGeneration = generation(activity)
            clickCheck(activity)
            await { workers.size == before + 1 }
            assertEquals("CHECKING", stageName(activity))
            assertEquals(previousGeneration + 1, generation(activity))
        }
    }

    @Test fun activeDownloadAndVerificationExposeNoCheckAction() {
        val activity = start()
        for (name in listOf("DOWNLOADING", "VERIFYING")) {
            compose.runOnIdle { stage(activity, name); render(activity) }
            compose.waitForIdle()
            assertNull(checkButton(activity))
            assertEquals(name, stageName(activity))
            assertTrue(workers.isEmpty())
        }
    }

    @Test fun sameFrameRepeatedClickStartsOnlyOneCheck() {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        val previousGeneration = generation(activity)
        val click = requireNotNull(compose.onNodeWithTag("update_check_action")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { repeat(20) { click() } }
        await { workers.isNotEmpty() }
        compose.waitForIdle()
        assertEquals(1, workers.size)
        assertEquals(previousGeneration + 1, generation(activity))
        assertEquals("CHECKING", stageName(activity))
    }

    @Test fun backgroundReplacementPreservesScrollAndCheckFocus() {
        val activity = start()
        val original = awaitCheck(activity)
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().first()
        compose.runOnIdle {
            val decor = activity.window.decorView
            decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, 320, 300)
            scroll.scrollTo(0, 60)
            assertTrue("test must exercise nonzero scrolling", scroll.scrollY > 0)
        }
        compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        val beforeScroll = scroll.scrollY
        val beforeFocus = focusDiagnostic(activity, original)
        compose.runOnIdle { syntheticBackground(release) }
        try {
            await { checkFocused(activity) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            compose.onNodeWithTag("update_check_action").assertIsDisplayed()
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("check focus did not restore: before=[$beforeFocus] after=[${focusDiagnostic(activity, original)}]", failure)
        }
        assertEquals(beforeScroll, scroll.scrollY)
        compose.waitForIdle()
        assertTrue(workers.isEmpty())
        assertEquals("AVAILABLE", stageName(activity))
    }

    @Test fun queuedOldActionIsRejectedAfterBackgroundRowReplacement() {
        val probe = ActionProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            awaitCheck(activity)
            clickCheck(activity)
            await { probe.captured.isCompleted }
            val captured = probe.firstAction.get()
            assertTrue("the captured SDK event is the user's update check",
                captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
            assertTrue(workers.isEmpty())
            compose.runOnIdle { syntheticBackground(release) }
            awaitCheck(activity)
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertTrue(workers.isEmpty())
            assertEquals("AVAILABLE", stageName(activity))
            clickCheck(activity)
            await { workers.size == 1 }
        } finally { probe.release.complete(Unit) }
    }

    @Test fun queuedOldActionIsRejectedAfterLeavingPage() {
        val probe = ActionProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            awaitCheck(activity)
            clickCheck(activity)
            await { probe.captured.isCompleted }
            val captured = probe.firstAction.get()
            assertTrue("the captured SDK event is the user's update check",
                captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
            assertTrue("a held SDK event has not started a worker", workers.isEmpty())
            compose.runOnIdle {
                ReflectionHelpers.setField(activity, "page", "settings")
                render(activity)
            }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertTrue(workers.isEmpty())
        } finally { probe.release.complete(Unit) }
    }

    @Test fun queuedActionCannotSurvivePauseAndResume() {
        val probe = ActionProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            awaitCheck(activity)
            clickCheck(activity)
            await { probe.captured.isCompleted }
            val captured = probe.firstAction.get()
            assertTrue("the captured SDK event is the user's update check",
                captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
            compose.runOnIdle { requireNotNull(controller).pause().resume() }
            awaitCheck(activity)
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertTrue(workers.isEmpty())
            clickCheck(activity)
            await { workers.size == 1 }
        } finally { probe.release.complete(Unit) }
    }

    @Test fun focusedCheckRegainsFocusAfterPauseAndResume() {
        val probe = DelayedSecondProcessor()
        val activity = start(probe::create)
        try {
            val original = awaitCheck(activity)
            compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            compose.runOnIdle {
                assertTrue(checkFocused(activity))
                val before = focusDiagnostic(activity, original)
                requireNotNull(controller).pause()
                val host = ReflectionHelpers.getField<View>(activity, "updateRowHost")
                assertTrue("the host must hold focus during pause: before=[$before] after=[${focusDiagnostic(activity, original)}]", host.isFocused)
                requireNotNull(controller).resume()
            }
            await { probe.entered.isCompleted }
            assertNull("replacement processor is still suspended", checkButton(activity))
            probe.release.complete(Unit)
            await { checkFocused(activity) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            val replacement = requireNotNull(checkButton(activity))
            assertNotSame(original, replacement)
            val postedBarrier = AtomicBoolean(false)
            compose.runOnIdle { replacement.post { postedBarrier.set(true) } }
            await { postedBarrier.get() }
            assertTrue("restored focus survives the posted ready callback", checkFocused(activity))
            assertTrue(workers.isEmpty())
        } finally { probe.release.complete(Unit) }
    }

    private fun awaitChannelAction() = await {
        compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1
    }
    private fun channelHost(activity: DiPlayActivity): View =
        ReflectionHelpers.getField<A2uiUpdateChannelView>(activity, "updateChannelControl").view
    private fun channelFocusRequest(): () -> Boolean = requireNotNull(
        compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
            .config[SemanticsActions.RequestFocus].action)

    @Test fun focusMovedDuringPauseIsNotStolenOnResume() {
        val probe = DelayedSecondProcessor()
        val activity = start(probe::create)
        try {
            val original = awaitCheck(activity)
            awaitChannelAction()
            val channel = channelHost(activity)
            val requestChannelFocus = channelFocusRequest()
            compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            compose.runOnIdle {
                assertTrue(checkFocused(activity))
                val before = focusDiagnostic(activity, original)
                requireNotNull(controller).pause()
                val host = ReflectionHelpers.getField<View>(activity, "updateRowHost")
                assertTrue("the host must hold focus before the move: before=[$before] after=[${focusDiagnostic(activity, original)}]", host.isFocused)
                assertTrue(requestChannelFocus())
                assertTrue(channel.hasFocus())
                requireNotNull(controller).resume()
            }
            await { probe.entered.isCompleted }
            assertNull("replacement processor is still suspended", checkButton(activity))
            probe.release.complete(Unit)
            val replacement = awaitCheck(activity)
            assertNotSame(original, replacement)
            val postedBarrier = AtomicBoolean(false)
            compose.runOnIdle { replacement.post { postedBarrier.set(true) } }
            await { postedBarrier.get() }
            assertTrue("resume must not steal focus after it moved", channel.hasFocus())
            compose.onNodeWithTag("update-channel-action").assertIsFocused()
            assertFalse(checkFocused(activity))
            compose.onNodeWithTag("update_check_action").assertIsNotFocused()
            assertTrue(workers.isEmpty())
        } finally { probe.release.complete(Unit) }
    }

    @Test fun externalChannelChangeReplacesIdleFailedAndReadyRowAndRejectsQueuedOldAction() {
        for (name in listOf("IDLE", "FAILED", "READY")) {
            val probe = ActionProbe()
            val activity = start(probe::create)
            try {
                focusForegroundAbout(activity)
                compose.runOnIdle { stage(activity, name); render(activity) }
                val original = awaitCheck(activity)
                val stable = checkControl(activity)?.isStableMode() == true
                val previousChannel = UpdateAvailability.channelSnapshot(app)
                clickCheck(activity)
                await { probe.captured.isCompleted }
                val captured = probe.firstAction.get()
                assertTrue("the held SDK event is the update check",
                    captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
                assertTrue(workers.isEmpty())
                // Model a different window: no cache result changes, only the saved channel.
                compose.runOnIdle {
                    UpdateAvailability.setChannel(app, UpdateChannel.BETA)
                    shadowOf(Looper.getMainLooper()).idle()
                }
                assertNotEquals("the channel revision advances", previousChannel, UpdateAvailability.channelSnapshot(app))
                if (stable) {
                    await { checkButton(activity) === original && original.isAttachedToWindow &&
                        compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().size == 1 }
                } else {
                    await { checkButton(activity)?.let { it !== original && it.isAttachedToWindow } == true }
                }
                assertEquals(name, stageName(activity))
                assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
                assertNull(UpdateAvailability.available(app, "0.2.20"))
                probe.release.complete(Unit)
                await { probe.processed.get() == 1 }
                assertTrue("old-channel action must not schedule a worker", workers.isEmpty())
                val observed = mutableListOf<UpdateChannel>()
                activity.updateCheckRequest = { context: Context, _: UpdateAvailability.ChannelSnapshot ->
                    observed += UpdateAvailability.channel(context)
                    UpdateCheckOutcome(UpdateCheckResult.Failed, null)
                }
                clickCheck(activity)
                await { workers.size == 1 }
                assertEquals("CHECKING", stageName(activity))
                workers.removeAt(0).run()
                await { stageName(activity) == "FAILED" }
                assertEquals(listOf(UpdateChannel.BETA), observed)
            } finally {
                probe.release.complete(Unit)
                controller?.pause()?.stop()?.destroy()
                controller = null
                workers.clear()
                UpdateAvailability.clearAllForTest(app)
                UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test fun queuedActionIsRetiredWhenChannelChangesAwayAndBackInOneMainThreadTurn() {
        val probe = ActionProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            val original = awaitCheck(activity)
            val stable = checkControl(activity)?.isStableMode() == true
            val previousChannel = UpdateAvailability.channelSnapshot(app)
            clickCheck(activity)
            await { probe.captured.isCompleted }
            val captured = probe.firstAction.get()
            assertTrue("the held SDK event is the update check",
                captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
            assertTrue(workers.isEmpty())
            compose.runOnIdle {
                UpdateAvailability.setChannel(app, UpdateChannel.BETA)
                UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
                assertEquals(UpdateChannel.STABLE, UpdateAvailability.channel(app))
                assertNotEquals("a channel round trip advances the revision", previousChannel,
                    UpdateAvailability.channelSnapshot(app))
                // Invoke the captured real handler on the main thread before consuming
                // either posted change notification. Avoid blocking the looper: a
                // non-suspending Main.immediate handler must finish in this call.
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertSame("the old row is still present before notifications", original, checkButton(activity))
                var handled = false
                val invocation = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.UNDISPATCHED) {
                    requireNotNull(probe.firstHandler.get()).onInterceptAction(requireNotNull(probe.firstAction.get()))
                    handled = true
                }
                try {
                    assertTrue("handler must complete synchronously without blocking main", invocation.isCompleted)
                    assertFalse("handler must complete normally", invocation.isCancelled)
                    assertTrue(handled)
                    assertTrue("old action must already be rejected before notifications", workers.isEmpty())
                } finally { invocation.cancel() }
                // Now consume the two notifications and let the row rebuild.
                shadowOf(Looper.getMainLooper()).idle()
            }
            if (stable) {
                await { checkButton(activity) === original && original.isAttachedToWindow &&
                    compose.onAllNodes(hasTestTag("update_check_action")).fetchSemanticsNodes().size == 1 }
            } else {
                await { checkButton(activity)?.let { it !== original && it.isAttachedToWindow } == true }
            }
            assertEquals("IDLE", stageName(activity))
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertTrue("a returned channel value must not revalidate the old action", workers.isEmpty())
            val observed = mutableListOf<UpdateChannel>()
            activity.updateCheckRequest = { context: Context, _: UpdateAvailability.ChannelSnapshot ->
                observed += UpdateAvailability.channel(context)
                UpdateCheckOutcome(UpdateCheckResult.Failed, null)
            }
            clickCheck(activity)
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "FAILED" }
            assertEquals(listOf(UpdateChannel.STABLE), observed)
        } finally { probe.release.complete(Unit) }
    }

    @Test fun externalChannelChangesCannotReplaceInProgressStatus() {
        val activity = start()
        var channel = UpdateChannel.STABLE
        for (name in listOf("CHECKING", "DOWNLOADING", "VERIFYING")) {
            compose.runOnIdle { stage(activity, name); render(activity) }
            val host = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost")
            val before = host.getChildAt(0)
            channel = if (channel == UpdateChannel.STABLE) UpdateChannel.BETA else UpdateChannel.STABLE
            compose.runOnIdle {
                UpdateAvailability.setChannel(app, channel)
                // Revision listeners post to this looper; drain the notification before asserting.
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(name, stageName(activity))
            assertSame("in-progress row must not be replaced", before, host.getChildAt(0))
            assertEquals(channel, UpdateAvailability.channel(app))
            assertTrue(workers.isEmpty())
        }
    }

    @Test fun stoppedPageReadsBackgroundCacheAndRestoresFocusWithoutRunningOldAction() {
        val probe = StopRestartProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            val original = awaitCheck(activity)
            compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            compose.runOnIdle {
                assertTrue(checkFocused(activity))
            }
            clickCheck(activity)
            await { probe.actionCaptured.isCompleted }
            assertTrue("the queued action must not yet schedule a check", workers.isEmpty())
            compose.runOnIdle {
                val before = focusDiagnostic(activity, original)
                requireNotNull(controller).pause().stop()
                val host = ReflectionHelpers.getField<View>(activity, "updateRowHost")
                assertTrue("the row must retain the check focus: before=[$before] after=[${focusDiagnostic(activity, original)}]", host.isFocused)
            }
            // The listener is closed while stopped. Publish to the real cache and drain
            // the main looper to prove no stopped-page update has been applied yet.
            compose.runOnIdle { syntheticBackground(release) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("IDLE", stageName(activity))
            compose.runOnIdle { requireNotNull(controller).restart().start().resume() }
            assertEquals("AVAILABLE", stageName(activity))
            await { probe.secondProcessorEntered.isCompleted }
            assertNull("new row processor remains suspended", checkButton(activity))
            probe.releaseAction.complete(Unit)
            await { probe.actionProcessed.get() == 1 }
            assertTrue("the retired queued action cannot schedule a check", workers.isEmpty())
            probe.releaseProcessor.complete(Unit)
            await { checkFocused(activity) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            val replacement = requireNotNull(checkButton(activity))
            assertNotSame(original, replacement)
            // The ready callback is posted on attach; this FIFO post passes it.
            val postedBarrier = AtomicBoolean(false)
            compose.runOnIdle { replacement.post { postedBarrier.set(true) } }
            await { postedBarrier.get() }
            assertTrue(checkFocused(activity))
            assertEquals("AVAILABLE", stageName(activity))
            assertTrue(workers.isEmpty())
        } finally {
            probe.releaseAction.complete(Unit)
            probe.releaseProcessor.complete(Unit)
        }
    }

    @Test fun queuedActionCannotStartCheckWhenDownloadStartsBeforeDelivery() {
        val probe = ActionProbe()
        val activity = start(probe::create)
        try {
            focusForegroundAbout(activity)
            awaitCheck(activity)
            clickCheck(activity)
            await { probe.captured.isCompleted }
            val captured = probe.firstAction.get()
            assertTrue("the captured SDK event is the user's update check",
                captured is androidx.a2ui.model.protocol.A2uiEventAction && captured.eventName == "check_update")
            compose.runOnIdle { stage(activity, "DOWNLOADING") }
            probe.release.complete(Unit)
            await { probe.processed.get() == 1 }
            assertEquals("DOWNLOADING", stageName(activity))
            assertTrue(workers.isEmpty())
        } finally { probe.release.complete(Unit) }
    }

    /** Move focus synchronously from the old native button's detach callback. */
    private fun assertDetachFocusMoveIsRespected(pause: Boolean) {
        val probe = DelayedSecondProcessor()
        val activity = start(probe::create)
        val original = awaitCheck(activity)
        awaitChannelAction()
        val channel = channelHost(activity)
        val requestChannelFocus = channelFocusRequest()
        val detaches = AtomicInteger()
        val requested = AtomicBoolean(false)
        val focusedDuringDetach = AtomicBoolean(false)
        activity.updateCheckButtonDisposed = {
            detaches.incrementAndGet()
            requested.set(requestChannelFocus())
            focusedDuringDetach.set(channel.hasFocus())
        }
        try {
            compose.onNodeWithTag("update_check_action").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.onNodeWithTag("update_check_action").assertIsFocused()
            compose.runOnIdle {
                assertTrue(checkFocused(activity))
                if (pause) {
                    requireNotNull(controller).pause()
                } else {
                    syntheticBackground(release)
                }
                // This is an in-stack race, not a focus move performed later by the test.
                assertEquals("detach must happen during row disposal", 1, detaches.get())
                assertTrue("focus request must be accepted in detach callback", requested.get())
                assertTrue("channel must actually own focus in detach callback", focusedDuringDetach.get())
                assertTrue("channel must retain focus after disposal", channel.hasFocus())
                if (pause) requireNotNull(controller).resume()
            }
            await { probe.entered.isCompleted }
            assertNull("new processor must still be suspended", checkButton(activity))
            probe.release.complete(Unit)
            val replacement = awaitCheck(activity)
            assertNotSame(original, replacement)
            val readyBarrier = AtomicBoolean(false)
            compose.runOnIdle { replacement.post { readyBarrier.set(true) } }
            await { readyBarrier.get() }
            assertTrue("old focus must not be restored over the detach-time move", channel.hasFocus())
            compose.onNodeWithTag("update-channel-action").assertIsFocused()
            assertFalse(checkFocused(activity))
            compose.onNodeWithTag("update_check_action").assertIsNotFocused()
            assertTrue(workers.isEmpty())
        } finally {
            activity.updateCheckButtonDisposed = {}
            probe.release.complete(Unit)
        }
    }

    @Test fun detachFocusMoveDuringPauseIsNotStolenOnResume() =
        assertDetachFocusMoveIsRespected(pause = true)

    private class StableLayoutGate {
        @Volatile var armed = false
        @Volatile var onOffer: (() -> Unit)? = null
        val held = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        fun offer(delivery: () -> Unit) {
            onOffer?.invoke()
            if (armed) held.add(delivery) else delivery()
        }
        fun release() {
            armed = false
            while (true) (held.poll() ?: break).invoke()
        }
    }

    private data class StableScene(
        val activity: DiPlayActivity,
        val control: A2uiUpdateCheckActionView,
        val host: View,
        val scroll: ScrollView,
        val processor: Processor,
        val surface: Any,
        val count: AtomicInteger,
        val checkGate: StableLayoutGate,
        val hintGate: StableLayoutGate,
        var ticketNotBefore: Long = 0,
    )

    private fun stableScene(): StableScene {
        val count = AtomicInteger()
        val processor = AtomicReference<Processor?>()
        val c = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        c.get().scheduleOpenUpdateCheck = {}
        c.get().updateCheckProcessorFactory = { catalog, interceptor ->
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor)).also {
                count.incrementAndGet(); processor.set(it)
            }
        }
        controller = c.create().start().resume().visible()
        val activity = c.get().also { it.updateCheckWorker = { task -> workers.add(task) } }
        compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
        assertTrue(activity.hasWindowFocus() && activity.window.decorView.hasWindowFocus())
        awaitCheck(activity)
        val control = ReflectionHelpers.getField<A2uiUpdateCheckActionView>(activity, "updateCheckControl")
        val host = control.composeView
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().first()
        compose.runOnIdle {
            val decor = activity.window.decorView
            decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, 320, 300)
        }
        compose.onNodeWithTag("update_check_action")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        assertTrue("fixture scrolls to the focused action", scroll.scrollY > 0)
        val focused = requireNotNull(activity.window.decorView.findFocus())
        assertTrue(host.isAttachedToWindow && focused.hasFocus())
        assertSame(activity.window.decorView.windowToken, focused.windowToken)
        compose.runOnUiThread { shadowOf(activity).setCurrentFocus(focused) }
        val checkGate = StableLayoutGate()
        val hintGate = StableLayoutGate()
        activity.aboutViewportCheckReadyGate = checkGate::offer
        activity.aboutViewportHintReadyGate = hintGate::offer
        await { processor.get()?.activeSurfaces?.value?.size == 1 }
        val actual = requireNotNull(processor.get())
        return StableScene(activity, control, host, scroll, actual, actual.activeSurfaces.value.single(), count, checkGate, hintGate)
    }

    private fun beginStableBackground(scene: StableScene, focusMovedInCallback: Boolean = false) {
        scene.checkGate.armed = true
        scene.hintGate.armed = true
        val before = UpdateAvailability.requestSnapshot(app)
        scene.ticketNotBefore = android.os.SystemClock.uptimeMillis()
        compose.runOnIdle { syntheticBackground(release) }
        assertTrue(UpdateAvailability.requestSnapshot(app).serial > before.serial)
        await {
            if (focusMovedInCallback) scene.checkGate.held.isNotEmpty()
            else scene.checkGate.held.isNotEmpty() && scene.hintGate.held.isNotEmpty() &&
                ReflectionHelpers.getField<Any?>(scene.activity, "aboutViewportTicket") != null
        }
        await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
        compose.runOnUiThread {
            val snapshot = ReflectionHelpers.getField<androidx.compose.runtime.MutableState<A2uiUpdateCheckActionView.StableSnapshot?>>(scene.control, "stableSnapshot\$delegate").value
            val cache = requireNotNull(snapshot?.owner?.let { ReflectionHelpers.getField<UpdateAvailability.RenderSnapshot>(it, "cache") })
            assertEquals(UpdateAvailability.requestSnapshot(app), cache.request)
            assertEquals(release, cache.release)
            if (!focusMovedInCallback) {
                val ticket = requireNotNull(ReflectionHelpers.getField<Any?>(scene.activity, "aboutViewportTicket"))
                val hints = ReflectionHelpers.getField<A2uiPageHintsView>(scene.activity, "aboutUpdateHints")
                assertSame(scene.control, ReflectionHelpers.getField<Any>(ticket, "control"))
                assertSame(scene.scroll, ReflectionHelpers.getField<Any>(ticket, "scroll"))
                assertSame(hints, ReflectionHelpers.getField<Any>(ticket, "hints"))
                assertEquals(snapshot, ReflectionHelpers.getField<A2uiUpdateCheckActionView.StableSnapshot?>(ticket, "expected"))
                assertEquals(hints.currentRevision(), ReflectionHelpers.getField<Long>(ticket, "expectedHint"))
                assertTrue(scene.checkGate.held.isNotEmpty() && scene.hintGate.held.isNotEmpty())
            }
        }
        assertSame(scene.control, ReflectionHelpers.getField<A2uiUpdateCheckActionView>(scene.activity, "updateCheckControl"))
        assertSame(scene.host, scene.control.composeView)
        assertSame(scene.surface, scene.processor.activeSurfaces.value.single())
        assertEquals(1, scene.count.get())
    }

    private fun actualChannelFocus(scene: StableScene, channel: View): View {
        var owner: View? = null
        compose.runOnUiThread {
            val decor = scene.activity.window.decorView
            val current = requireNotNull(decor.findFocus())
            assertTrue(scene.activity.hasWindowFocus() && decor.hasWindowFocus())
            assertSame(current, scene.activity.window.currentFocus)
            assertTrue(current.isFocused && current.isAttachedToWindow && current.isShown)
            assertTrue(generateSequence(current) { it.parent as? View }.any { it === channel })
            assertSame(decor.windowToken, current.windowToken)
            assertSame(decor.windowToken, channel.windowToken)
            shadowOf(scene.activity).setCurrentFocus(current)
            owner = current
        }
        return requireNotNull(owner)
    }

    private fun finishStableLayouts(scene: StableScene) {
        val observer = scene.scroll.viewTreeObserver
        val draws = AtomicInteger()
        val listener = android.view.ViewTreeObserver.OnPreDrawListener { draws.incrementAndGet(); true }
        compose.runOnUiThread { observer.addOnPreDrawListener(listener) }
        try {
            var before = 0
            compose.runOnUiThread {
                scene.checkGate.release(); scene.hintGate.release()
                assertTrue("layout release precedes the ticket deadline", android.os.SystemClock.uptimeMillis() - scene.ticketNotBefore < 900L)
                before = draws.get(); scene.scroll.invalidate(); scene.scroll.requestLayout()
            }
            repeat(6) {
                if (draws.get() == before) {
                    assertTrue("frame precedes the ticket deadline", android.os.SystemClock.uptimeMillis() - scene.ticketNotBefore < 900L)
                    compose.mainClock.advanceTimeByFrame()
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
            assertTrue("a frame follows released layouts", draws.get() > before)
            compose.waitForIdle()
            assertSame(scene.host, scene.control.composeView)
            assertSame(scene.surface, scene.processor.activeSurfaces.value.single())
            assertEquals(1, scene.count.get())
        } finally {
            compose.runOnUiThread { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
        }
    }

    @Test fun backgroundLayoutDoesNotStealFocusMovedDuringCallback() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val scene = stableScene()
            awaitChannelAction()
            val channel = channelHost(scene.activity)
            val focus = channelFocusRequest()
            val moved = AtomicBoolean(false)
            val accepted = AtomicBoolean(false)
            val before = UpdateAvailability.requestSnapshot(app)
            scene.checkGate.onOffer = {
                val ticket = ReflectionHelpers.getField<Any?>(scene.activity, "aboutViewportTicket")
                val expected = ticket?.let { ReflectionHelpers.getField<A2uiUpdateCheckActionView.StableSnapshot?>(it, "expected") }
                val current = ReflectionHelpers.getField<androidx.compose.runtime.MutableState<A2uiUpdateCheckActionView.StableSnapshot?>>(scene.control, "stableSnapshot\$delegate").value
                val cache = current?.owner?.let { ReflectionHelpers.getField<UpdateAvailability.RenderSnapshot>(it, "cache") }
                val request = UpdateAvailability.requestSnapshot(app)
                if (ticket != null && ReflectionHelpers.getField<Any>(ticket, "control") === scene.control &&
                    expected != null && expected == current && cache != null && cache.request == request && cache.release == release &&
                    request.serial > before.serial && moved.compareAndSet(false, true)) {
                    accepted.set(focus())
                }
            }
            try {
                beginStableBackground(scene, focusMovedInCallback = true)
                assertTrue("focus moved during a layout callback", moved.get() && accepted.get() && channel.hasFocus())
                val owner = actualChannelFocus(scene, channel)
                finishStableLayouts(scene)
                assertTrue("late layout does not steal channel focus", channel.hasFocus())
                assertSame(owner, actualChannelFocus(scene, channel))
                compose.onNodeWithTag("update-channel-action").assertIsFocused()
                compose.onNodeWithTag("update_check_action").assertIsNotFocused()
                assertTrue("background result starts no check worker", workers.isEmpty())
            } finally {
                compose.runOnUiThread { scene.checkGate.onOffer = null; scene.checkGate.release(); scene.hintGate.release() }
            }
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    @Test fun backgroundLayoutDoesNotReverseUserScroll() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val scene = stableScene()
            try {
                beginStableBackground(scene)
                val before = scene.scroll.scrollY
                compose.runOnUiThread { scene.scroll.scrollTo(0, 0) }
                assertTrue("later selected position differs", before > 0 && scene.scroll.scrollY == 0)
                finishStableLayouts(scene)
                assertEquals("late layout does not reverse the selected position", 0, scene.scroll.scrollY)
                assertTrue("background result starts no check worker", workers.isEmpty())
            } finally { compose.runOnUiThread { scene.checkGate.release(); scene.hintGate.release() } }
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    @Test fun backgroundLayoutDoesNotReverseWheel() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val scene = stableScene()
            try {
                beginStableBackground(scene)
                val before = scene.scroll.scrollY
                var accepted = false
                compose.runOnUiThread {
                    val pos = IntArray(2)
                    val decorPos = IntArray(2)
                    scene.scroll.getLocationInWindow(pos)
                    scene.activity.window.decorView.getLocationInWindow(decorPos)
                    val now = android.os.SystemClock.uptimeMillis()
                    val props = android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE }
                    val coords = android.view.MotionEvent.PointerCoords().apply {
                        x = pos[0] - decorPos[0] + scene.scroll.width * .5f
                        y = pos[1] - decorPos[1] + scene.scroll.height * .5f
                        setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, 1f)
                    }
                    val event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_SCROLL,
                        1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
                    try { accepted = scene.activity.window.decorView.dispatchGenericMotionEvent(event) }
                    finally { event.recycle() }
                }
                await { scene.scroll.scrollY < before }
                assertTrue("decor accepted the synthetic wheel", accepted)
                val selected = scene.scroll.scrollY
                val owner = requireNotNull(scene.activity.window.decorView.findFocus())
                assertSame("window and decor agree on the focus owner", owner, scene.activity.window.currentFocus)
                finishStableLayouts(scene)
                assertEquals("late layout does not reverse the wheel position", selected, scene.scroll.scrollY)
                assertSame("late layout retains the actual focus owner", owner, scene.activity.window.decorView.findFocus())
                assertTrue("background result starts no check worker", workers.isEmpty())
            } finally { compose.runOnUiThread { scene.checkGate.release(); scene.hintGate.release() } }
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    @Test fun backgroundLayoutDoesNotStealExplicitlyMovedFocus() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val scene = stableScene()
            try {
                beginStableBackground(scene)
                awaitChannelAction()
                val channel = channelHost(scene.activity)
                compose.runOnIdle { assertTrue(channelFocusRequest()()) }
                assertTrue(channel.hasFocus())
                val owner = actualChannelFocus(scene, channel)
                val selected = scene.scroll.scrollY
                finishStableLayouts(scene)
                assertEquals("late layout does not reverse the selected position", selected, scene.scroll.scrollY)
                assertTrue("late layout does not steal channel focus", channel.hasFocus())
                assertSame(owner, actualChannelFocus(scene, channel))
                compose.onNodeWithTag("update-channel-action").assertIsFocused()
                compose.onNodeWithTag("update_check_action").assertIsNotFocused()
                assertTrue("background result starts no check worker", workers.isEmpty())
            } finally { compose.runOnUiThread { scene.checkGate.release(); scene.hintGate.release() } }
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    @Test fun backgroundResultsCannotReplaceARealInFlightManualCheck() {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        clickCheck(activity)
        await { workers.size == 1 }
        assertEquals("CHECKING", stageName(activity))
        compose.runOnIdle { syntheticBackground(release) }
        assertEquals("CHECKING", stageName(activity))
        assertEquals(1, workers.size)
        // The captured runnable is intentionally not executed; it would otherwise use a network.
    }

    @Test fun capturedManualWorkerPublishesSyntheticSuccessAndFailure() {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        activity.updateCheckRequest = { context: Context, _: UpdateAvailability.ChannelSnapshot ->
            val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 1_000L, force = true))
            check(UpdateAvailability.finishCheck(context, ticket, 1_000L, release, failed = false))
            UpdateCheckOutcome(UpdateCheckResult.Available(release), ticket)
        }
        clickCheck(activity)
        await { workers.size == 1 }
        assertEquals("CHECKING", stageName(activity))
        workers.removeAt(0).run()
        await { stageName(activity) == "AVAILABLE" }
        assertEquals(release, ReflectionHelpers.getField<UpdateRelease>(activity, "updateRelease"))
        awaitCheck(activity)
        activity.updateCheckRequest = { _: Context, _: UpdateAvailability.ChannelSnapshot -> UpdateCheckOutcome(UpdateCheckResult.Failed, null) }
        clickCheck(activity)
        await { workers.size == 1 }
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        assertEquals(activity.getString(R.string.settings_update_check_failed),
            ReflectionHelpers.getField<String>(activity, "updateMessage"))
    }

    @Test fun staleManualResultDoesNotReplaceNewerGeneration() {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        activity.updateCheckRequest = { _: Context, _: UpdateAvailability.ChannelSnapshot -> UpdateCheckOutcome(UpdateCheckResult.Failed, null) }
        clickCheck(activity)
        await { workers.size == 1 }
        val staleWorker = workers.removeAt(0)
        val nextGeneration = generation(activity) + 1
        ReflectionHelpers.setField(activity, "updateGeneration", nextGeneration)
        stage(activity, "DOWNLOADING")
        staleWorker.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(nextGeneration, generation(activity))
        assertEquals("DOWNLOADING", stageName(activity))
        assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
    }

    @Test fun cancelledInterruptedAndFatalCheckWorkersReleaseTheCurrentCheckingUi() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        val wasInterrupted = Thread.currentThread().isInterrupted
        try {
            for (failure in listOf(CancellationException("synthetic cancellation"),
                InterruptedException("synthetic interruption"), AssertionError("synthetic fatal error"))) {
                activity.updateCheckRequest = { _, _ -> throw failure }
                awaitCheck(activity)
                clickCheck(activity)
                await { workers.size == 1 }
                val worker = workers.removeAt(0)
                if (failure is Error) {
                    assertSame(failure, assertThrows(Error::class.java) { worker.run() })
                } else {
                    worker.run()
                }
                if (failure is InterruptedException) {
                    assertTrue("the interrupt flag is restored", Thread.currentThread().isInterrupted)
                    if (!wasInterrupted) Thread.interrupted()
                }
                shadowOf(Looper.getMainLooper()).idle()
                await { stageName(activity) == "IDLE" }
                assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
            }
            awaitCheck(activity)
            clickCheck(activity)
            await { workers.size == 1 }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt() else Thread.interrupted()
        }
    }

    @Test fun cancelledOldCheckDoesNotReleaseAReplacementCheckingUi() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        val failure = CancellationException("synthetic old cancellation")
        activity.updateCheckRequest = { _, _ -> throw failure }
        clickCheck(activity)
        await { workers.size == 1 }
        val staleWorker = workers.removeAt(0)
        val replacementGeneration = generation(activity) + 1
        ReflectionHelpers.setField(activity, "updateGeneration", replacementGeneration)
        stage(activity, "CHECKING")

        staleWorker.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(replacementGeneration, generation(activity))
        assertEquals("CHECKING", stageName(activity))
        assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
    }

    @Test fun schedulingFailureShowsFeedbackAndDiscardsAnUnstartedWorker() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        var queued: Runnable? = null
        var requestCount = 0
        activity.updateCheckRequest = { _, _ ->
            requestCount++
            UpdateCheckOutcome(UpdateCheckResult.Failed, null)
        }
        activity.updateCheckWorker = {
            queued = it
            throw IllegalStateException("synthetic scheduler failure")
        }

        clickCheck(activity)
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        val feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
        val button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertExists()
        requireNotNull(queued).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, requestCount)
        assertEquals("FAILED", stageName(activity))
    }

    @Test fun schedulerFailureAfterWorkerStartsDoesNotReplaceItsResult() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        activity.updateCheckRequest = { _, _ -> UpdateCheckOutcome(UpdateCheckResult.UpToDate, null) }
        activity.updateCheckWorker = {
            it.run()
            throw IllegalStateException("synthetic failure after start")
        }

        clickCheck(activity)
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
    }

    @Test fun schedulerFailureFromOldGenerationDoesNotReplaceNewCheck() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        awaitCheck(activity)
        activity.updateCheckWorker = {
            ReflectionHelpers.setField(activity, "updateGeneration", generation(activity) + 1)
            throw IllegalStateException("synthetic old scheduling failure")
        }

        clickCheck(activity)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("CHECKING", stageName(activity))
        assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
    }

    @Test fun manualFailureAndNoUpdateRenderMaterialFeedbackBelowTheCheckButton() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val activity = start()
            focusForegroundAbout(activity)
            awaitCheck(activity)
            activity.updateCheckRequest = { _: Context, _: UpdateAvailability.ChannelSnapshot ->
                UpdateCheckOutcome(UpdateCheckResult.Failed, null)
            }
            clickCheck(activity)
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "FAILED" }
            await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
            var feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
            var button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
            assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
            compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertExists()
            assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite,
                feedback.config[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion])

            activity.updateCheckRequest = { context: Context, _: UpdateAvailability.ChannelSnapshot ->
                val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 2_000L, force = true))
                check(UpdateAvailability.finishCheck(context, ticket, 2_000L, null, failed = false))
                UpdateCheckOutcome(UpdateCheckResult.UpToDate, ticket)
            }
            awaitCheck(activity)
            clickCheck(activity)
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "IDLE" }
            await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
            feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
            button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
            assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
            compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
            // A different channel cannot inherit the old channel's manual result.
            compose.runOnIdle { UpdateAvailability.setChannel(app, UpdateChannel.BETA) }
            await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().isEmpty() }
            assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
        } finally {
            AirPlayPersistence.saveRunMode(app, originalMode)
        }
    }

    @Test fun changingChannelDoesNotMislabelItsFailureAsACheckButtonResult() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val activity = start()
            activity.updateCheckRequest = { _: Context, _: UpdateAvailability.ChannelSnapshot ->
                UpdateCheckOutcome(UpdateCheckResult.Failed, null)
            }
            await { compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("update-channel-action").performClick()
            await { compose.onAllNodes(hasTestTag("update-channel-BETA")).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("update-channel-BETA").performClick()
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "FAILED" }
            awaitCheck(activity)
            compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
            assertEquals(activity.getString(R.string.settings_update_check_failed),
                ReflectionHelpers.getField<String>(activity, "updateMessage"))
        } finally {
            AirPlayPersistence.saveRunMode(app, originalMode)
        }
    }

    @Test fun manualNewVersionAppearsBelowCheckAndKeepsTheDownloadAction() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val activity = start()
            focusForegroundAbout(activity)
            awaitCheck(activity)
            activity.updateCheckRequest = { context: Context, _: UpdateAvailability.ChannelSnapshot ->
                val ticket = requireNotNull(UpdateAvailability.beginCheck(context, 1_000L, force = true))
                check(UpdateAvailability.finishCheck(context, ticket, 1_000L, release, failed = false))
                UpdateCheckOutcome(UpdateCheckResult.Available(release), ticket)
            }
            clickCheck(activity)
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "AVAILABLE" }
            await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
            val feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
            val button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
            assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
            compose.onNodeWithText(activity.getString(R.string.settings_update_available_version, release.tagName)).assertExists()
            await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
            assertTrue("The download action host remains shown", checkControl(activity)?.view?.isShown == true)
            compose.onNodeWithTag("update_download_action").assertIsEnabled()
                .assertTextEquals(activity.getString(R.string.update_download))
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    @Test fun downloadExpiryAfterBackgroundAvailabilityCannotReuseEarlierCheckFailure() {
        val originalMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try {
            val activity = start()
            focusForegroundAbout(activity)
            awaitCheck(activity)
            activity.updateCheckRequest = { _: Context, _: UpdateAvailability.ChannelSnapshot ->
                UpdateCheckOutcome(UpdateCheckResult.Failed, null)
            }
            clickCheck(activity)
            await { workers.size == 1 }
            workers.removeAt(0).run()
            await { stageName(activity) == "FAILED" }
            await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
            compose.runOnIdle { syntheticBackground(release) }
            await { stageName(activity) == "AVAILABLE" }
            await { compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
            val downloads = AtomicInteger()
            activity.updateDownloadWorker = { downloads.incrementAndGet() }
            compose.onNodeWithTag("update_download_action").assertIsEnabled()
            val downloadClick = requireNotNull(compose.onNodeWithTag("update_download_action")
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            // In one main-thread turn, invalidate the cached release before the posted listener
            // runs, and click the still-visible action. It must expire the download selection.
            compose.runOnIdle {
                val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 3_000L, force = true))
                check(UpdateAvailability.finishCheck(app, ticket, 3_000L, null, failed = false))
                assertTrue(downloadClick())
            }
            await { stageName(activity) == "IDLE" }
            await { compose.onAllNodes(hasTestTag("update_download_feedback")).fetchSemanticsNodes().size == 1 }
            awaitCheck(activity)
            compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
            assertNull(ReflectionHelpers.getField<String?>(activity, "updateMessage"))
            assertEquals("an expired release cannot start a download", 0, downloads.get())
            val feedback = compose.onNodeWithTag("update_download_feedback").fetchSemanticsNode()
            val button = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
            assertTrue("the failure remains below the stale download action", feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
            compose.onNodeWithTag("update_download_action").assertIsNotEnabled()
            compose.onNodeWithText(activity.getString(R.string.update_failed)).assertExists()
        } finally { AirPlayPersistence.saveRunMode(app, originalMode) }
    }

    private fun chooseUpdateChannel(channel: UpdateChannel) {
        await { compose.onAllNodes(hasTestTag("update-channel-action")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-action").performClick()
        val choice = "update-channel-${channel.name}"
        await { compose.onAllNodes(hasTestTag(choice)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag(choice).performClick()
        await { workers.isNotEmpty() }
    }

    private fun withPhoneBrowser(block: () -> Unit) {
        val previous = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, com.shilapi.xcertplay.orchestration.CarPlayRunMode.PHONE_BROWSER)
        try { block() } finally { AirPlayPersistence.saveRunMode(app, previous) }
    }

    private fun setSyntheticResult(activity: DiPlayActivity, result: UpdateCheckResult) {
        activity.updateCheckRequest = { context, snapshot ->
            val ticket = UpdateAvailability.beginCheck(context, 1_000L, force = true, expectedSnapshot = snapshot)
            if (ticket == null) UpdateCheckOutcome(UpdateCheckResult.Skipped, null)
            else {
                val found = (result as? UpdateCheckResult.Available)?.release
                check(UpdateAvailability.finishCheck(context, ticket, 1_000L, found, failed = result == UpdateCheckResult.Failed))
                UpdateCheckOutcome(result, ticket)
            }
        }
    }

    private fun checkChannelFeedback(activity: DiPlayActivity, message: String) {
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val explanationText = activity.getString(R.string.settings_update_explanation)
        await { compose.onAllNodes(androidx.compose.ui.test.hasText(explanationText)).fetchSemanticsNodes().size == 1 }
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("update-channel-feedback").fetchSemanticsNode()
        assertTrue("channel result must follow its actual control", feedback.boundsInWindow.top >= channel.boundsInWindow.bottom)
        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite,
            feedback.config[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion])
        val explanation = compose.onNodeWithText(explanationText).fetchSemanticsNode()
        assertTrue("result must precede the explanatory text", feedback.boundsInWindow.bottom <= explanation.boundsInWindow.top)
        compose.onNodeWithText(message).assertExists()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
        assertFalse("channel result must not also appear as an Android text label",
            descendants(activity.window.decorView).filterIsInstance<android.widget.TextView>()
                .any { it.text.toString() == message })
    }

    @Test fun channelFailureAppearsImmediatelyUnderChannelAndManualRetryHasItsOwnResult() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        checkChannelFeedback(activity, activity.getString(R.string.settings_update_check_failed))
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        awaitCheck(activity)
        clickCheck(activity)
        await { workers.size == 1 }
        workers.removeAt(0).run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        val button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
    }

    @Test fun channelNoUpdateAppearsImmediatelyUnderChannel() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "IDLE" }
        checkChannelFeedback(activity, activity.getString(R.string.settings_update_no_available))
    }

    @Test fun channelAvailableAppearsUnderChannelAndKeepsDownloadAction() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Available(release))
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "AVAILABLE" }
        checkChannelFeedback(activity, activity.getString(R.string.settings_update_available_version, release.tagName))
        assertDownloadActionReachable(activity)
    }

    @Test fun channelAbaRejectsTheLateFirstResult() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        chooseUpdateChannel(UpdateChannel.STABLE)
        val current = workers.removeAt(0)
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("CHECKING", stageName(activity))
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        current.run()
        await { stageName(activity) == "IDLE" }
        checkChannelFeedback(activity, activity.getString(R.string.settings_update_no_available))
    }

    @Test fun lateChannelResultAfterLeavingDoesNotAttachToTheNextAboutVisit() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "settings")
            render(activity)
        }
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "about")
            render(activity)
        }
        awaitChannelAction()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    @Test fun lateChannelResultCannotAttachToRecreatedActivity() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle { requireNotNull(controller).pause().stop().destroy() }
        controller = null
        val recreated = start()
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        awaitChannelAction()
        assertEquals(UpdateChannel.BETA, UpdateAvailability.channel(app))
        assertEquals("IDLE", stageName(recreated))
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    @Test fun automaticUpdateNoticeIsAtPageTopAndNeverBecomesActionFeedback() = withPhoneBrowser {
        val activity = start()
        awaitChannelAction()
        compose.runOnIdle {
            val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = false))
            assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, release, failed = false))
            shadowOf(Looper.getMainLooper()).idle()
        }
        await { compose.onAllNodes(hasTestTag("connection_hint:update")).fetchSemanticsNodes().size == 1 }
        val notice = compose.onNodeWithTag("connection_hint:update").fetchSemanticsNode()
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        assertTrue("automatic update notice belongs at the top of the page", notice.boundsInWindow.bottom <= channel.boundsInWindow.top)
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
        assertDownloadActionReachable(activity)
    }

    /** The check task is captured by the fixture and is deliberately completed later. */
    private fun shortAboutViewport(activity: DiPlayActivity): ScrollView {
        awaitChannelAction()
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().first()
        compose.runOnIdle {
            val decor = activity.window.decorView
            decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, 320, 300)
        }
        val nativeFocusRequested = AtomicBoolean(false)
        compose.runOnIdle {
            requireNotNull(controller).windowFocusChanged(true)
            channelHost(activity).apply { isFocusableInTouchMode = true; nativeFocusRequested.set(requestFocus()) }
        }
        try {
            await { activity.window.decorView.hasWindowFocus() && activity.window.decorView.findFocus() != null }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val host = channelHost(activity)
            throw AssertionError("window=${activity.window.decorView.hasWindowFocus()} " +
                "requested=${nativeFocusRequested.get()} hostFocused=${host.hasFocus()} " +
                "activityFocus=${activity.currentFocus != null} decorFocus=${activity.window.decorView.findFocus() != null}", failure)
        }
        compose.onNodeWithTag("update-channel-action")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        val channelTop = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().boundsInWindow.top
        compose.runOnIdle { scroll.scrollBy(0, (channelTop - 75f).toInt()) }
        assertTrue("the short viewport must actually scroll", scroll.scrollY > 0)
        return scroll
    }

    @Test fun channelSelectionAndDelayedResultKeepTheShortPageAndVisibleFeedback() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        val scroll = shortAboutViewport(activity)
        val initialScroll = scroll.scrollY
        val originalChannel = channelHost(activity)
        val originalNodeId = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        assertSame("selecting a channel must not rebuild the page", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertTrue("selection must not reset the viewport", scroll.scrollY > 0)
        assertEquals(initialScroll, scroll.scrollY)
        assertSame(originalChannel, channelHost(activity))
        assertEquals(originalNodeId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        val whileChecking = scroll.scrollY
        pending.run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        assertSame("completion must not replace the actual ScrollView", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("completion must preserve the nonzero viewport", whileChecking, scroll.scrollY)
        assertSame(originalChannel, channelHost(activity))
        assertEquals(originalNodeId, compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().id)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        compose.onNodeWithTag("update-channel-feedback").assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
    }

    @Test fun delayedChannelResultDoesNotReverseUserScrollOrMoveFocus() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        val scroll = shortAboutViewport(activity)
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        assertSame(scroll, descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        val beforeMove = scroll.scrollY
        assertTrue("initial channel viewport must be scrolled", beforeMove > 0)
        // Move focus while the request is still unresolved. Focus and scrolling are
        // deliberate later user choices and cannot be restored to the channel action.
        val back = compose.onNodeWithText(activity.getString(R.string.back))
        back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        back.assertIsFocused()
        compose.runOnIdle { scroll.scrollTo(0, 0) }
        assertEquals(0, scroll.scrollY)
        pending.run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame("the original viewport must remain in the hierarchy", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("completion must not undo the later user scroll", 0, scroll.scrollY)
        back.assertIsFocused()
        compose.onNodeWithTag("update-channel-action").assertIsNotFocused()
        // The feedback may be off-screen after the user moved away. It must remain
        // available at the channel action rather than forcing the viewport back.
        val feedback = compose.onNodeWithTag("update-channel-feedback").fetchSemanticsNode()
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= channel.boundsInWindow.bottom)
    }

    /** Commit a real second check ticket and drain the preference-change callback. */
    private fun finishLaterBackgroundCheck(failed: Boolean) {
        compose.runOnIdle {
            val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 2_000L, force = false))
            assertTrue(UpdateAvailability.finishCheck(app, ticket, 2_000L, null, failed = failed))
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun channelFailureSurvivesLaterSameChannelBackgroundFailureButNotSuccess() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        finishLaterBackgroundCheck(failed = true)
        compose.waitForIdle()
        assertEquals("FAILED", stageName(activity))
        checkChannelFeedback(activity, activity.getString(R.string.settings_update_check_failed))
        finishLaterBackgroundCheck(failed = false)
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    @Test fun manualFailureSurvivesLaterSameChannelBackgroundFailureButNotSuccess() = withPhoneBrowser {
        val activity = start()
        focusForegroundAbout(activity)
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        awaitCheck(activity)
        clickCheck(activity)
        await { workers.size == 1 }
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        finishLaterBackgroundCheck(failed = true)
        compose.waitForIdle()
        assertEquals("FAILED", stageName(activity))
        val button = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
        assertTrue(feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertExists()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        finishLaterBackgroundCheck(failed = false)
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
    }

    @Test fun secondActivityFailureKeepsFirstChannelFailureAndSuccessClearsIt() = withPhoneBrowser {
        val first = start()
        setSyntheticResult(first, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(first) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val secondController = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        secondController.get().scheduleOpenUpdateCheck = {}
        try {
            val second = secondController.create().start().resume().visible().get()
            second.updateCheckWorker = { workers.add(it) }
            setSyntheticResult(second, UpdateCheckResult.Failed)
            ReflectionHelpers.callInstanceMethod<Unit>(second, "checkForUpdates")
            require(workers.size == 1)
            workers.removeAt(0).run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("FAILED", stageName(first))
            assertEquals(first.getString(R.string.settings_update_check_failed),
                ReflectionHelpers.getField<String?>(first, "updateMessage"))
            assertNotNull("the first activity must retain its own action feedback",
                ReflectionHelpers.getField<Any?>(first, "updateCheckFeedback"))
            setSyntheticResult(second, UpdateCheckResult.UpToDate)
            ReflectionHelpers.callInstanceMethod<Unit>(second, "checkForUpdates")
            require(workers.size == 1)
            workers.removeAt(0).run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("IDLE", stageName(first))
            assertNull(ReflectionHelpers.getField<String?>(first, "updateMessage"))
            assertNull(ReflectionHelpers.getField<Any?>(first, "updateCheckFeedback"))
        } finally {
            secondController.pause().stop().destroy()
        }
    }

    @Test fun externalChannelAbaRetiresInFlightChannelCheck() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        compose.runOnIdle {
            UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
            UpdateAvailability.setChannel(app, UpdateChannel.BETA)
            shadowOf(Looper.getMainLooper()).idle()
        }
        await { stageName(activity) == "IDLE" }
        pending.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("IDLE", stageName(activity))
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    private fun layoutShortAboutPage(activity: DiPlayActivity) {
        val decor = activity.window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, 320, 300)
    }

    private fun feedbackLineCount(message: String): Int {
        val node = compose.onNodeWithText(message, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
        return layouts.single().lineCount
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun channelLongFeedbackThenEmptyReleasesItsTemporaryMinimumHeight() = withPhoneBrowser {
        val activity = start()
        val longRelease = release.copy(tagName = "v999999.0.0-beta." + "a".repeat(200))
        setSyntheticResult(activity, UpdateCheckResult.Available(longRelease))
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "AVAILABLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val host = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "aboutChannelFeedbackHost")
        val message = activity.getString(R.string.settings_update_available_version, longRelease.tagName)
        await {
            compose.runOnUiThread { layoutShortAboutPage(activity) }
            host.height > 80 && runCatching { feedbackLineCount(message) > 1 }.getOrDefault(false)
        }
        val longHeight = host.height
        compose.runOnIdle { UpdateAvailability.setChannel(app, UpdateChannel.STABLE) }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().isEmpty() }
        await { compose.runOnUiThread { layoutShortAboutPage(activity) }; host.childCount == 0 && host.height == 0 }
        assertEquals("the temporary placeholder must not survive empty feedback", 0, host.minimumHeight)
        assertTrue("the long result must really have occupied space", longHeight > host.height)
    }

    @Test fun readyToChannelCheckingEventuallyReleasesRowPlaceholder() = withPhoneBrowser {
        val activity = start()
        val apk = java.io.File.createTempFile("synthetic-ready-", ".apk", activity.cacheDir)
        apk.writeBytes(byteArrayOf(1, 2, 3))
        try {
            compose.runOnIdle {
                UpdateAvailability.save(app, release)
                ReflectionHelpers.setField(activity, "updateRelease", release)
                ReflectionHelpers.setField(activity, "updateFile", apk)
                ReflectionHelpers.setField(activity, "updateSavedPath", "x".repeat(200))
                ReflectionHelpers.setField(activity, "updateSavedUri", android.net.Uri.parse("content://example.test/export/1"))
                ReflectionHelpers.setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(app))
                stage(activity, "READY")
                render(activity)
            }
            awaitChannelAction()
            await { compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes().size == 1 }
            val row = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost")
            await { row.height > 80 }
            val readyHeight = row.height
            setSyntheticResult(activity, UpdateCheckResult.UpToDate)
            chooseUpdateChannel(UpdateChannel.BETA)
            val pending = workers.removeAt(0)
            assertSame(row, ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost"))
            assertEquals("CHECKING", stageName(activity))
            pending.run()
            await { stageName(activity) == "IDLE" }
            await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
            awaitCheck(activity)
            await { row.minimumHeight == 0 && row.height < readyHeight }
            assertEquals("temporary READY height must be released after replacement settles", 0, row.minimumHeight)
        } finally { apk.delete() }
    }

    @Test fun delayedManualCheckPreservesPageAndRespectsLaterUserScrollAndFocus() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        val scroll = shortAboutViewport(activity)
        awaitCheck(activity)
        compose.onNodeWithTag("update_check_action")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        assertTrue("manual check must begin from a scrolled viewport", scroll.scrollY > 0)
        clickCheck(activity)
        await { workers.size == 1 }
        val pending = workers.removeAt(0)
        assertSame("manual click must not rebuild the page", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        awaitChannelAction()
        compose.onNodeWithTag("update-channel-action")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        compose.runOnIdle { scroll.scrollTo(0, 0) }
        pending.run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame(scroll, descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("completion must not undo later user scroll", 0, scroll.scrollY)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        compose.onNodeWithTag("update_check_action").assertIsNotFocused()
    }

    @Test fun channelResultCompletingWhilePausedDoesNotScrollOrStealFocusAfterResume() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        val scroll = shortAboutViewport(activity)
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        val beforePause = scroll.scrollY
        compose.runOnIdle { requireNotNull(controller).pause() }
        pending.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame("background completion must not rebuild the page", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("background completion must not scroll", beforePause, scroll.scrollY)
        compose.runOnIdle { requireNotNull(controller).resume() }
        awaitChannelAction()
        val back = compose.onNodeWithText(activity.getString(R.string.back))
        back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        back.assertIsFocused()
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        back.assertIsFocused()
        compose.onNodeWithTag("update-channel-action").assertIsNotFocused()
    }

    @Test fun oldVisitCompletionCannotRebuildOrMoveNewAboutVisit() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        shortAboutViewport(activity)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "settings")
            render(activity)
            ReflectionHelpers.setField(activity, "page", "about")
            render(activity)
        }
        val newScroll = shortAboutViewport(activity)
        val newChannel = channelHost(activity)
        val before = newScroll.scrollY
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { newScroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame("old completion cannot rebuild the new About visit", newScroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertSame(newChannel, channelHost(activity))
        assertEquals(before, newScroll.scrollY)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
    }

    @Test fun cancelledOldVisitDoesNotRebuildOrMoveNewAboutVisit() = withPhoneBrowser {
        val activity = start()
        activity.updateCheckRequest = { _, _ -> throw CancellationException("synthetic old cancellation") }
        shortAboutViewport(activity)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "settings")
            render(activity)
            ReflectionHelpers.setField(activity, "page", "about")
            render(activity)
        }
        val newScroll = shortAboutViewport(activity)
        val newChannel = channelHost(activity)
        val before = newScroll.scrollY
        compose.onNodeWithTag("update-channel-action").assertIsFocused()

        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { newScroll.post { barrier.set(true) } }
        await { barrier.get() }

        assertSame("old cancellation cannot rebuild the new About visit", newScroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertSame(newChannel, channelHost(activity))
        assertEquals(before, newScroll.scrollY)
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun channelLongFeedbackThenShortResultReleasesOldHeight() = withPhoneBrowser {
        val activity = start()
        val longRelease = release.copy(tagName = "v999999.0.0-beta." + "a".repeat(200))
        setSyntheticResult(activity, UpdateCheckResult.Available(longRelease))
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "AVAILABLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val host = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "aboutChannelFeedbackHost")
        val message = activity.getString(R.string.settings_update_available_version, longRelease.tagName)
        await {
            compose.runOnUiThread { layoutShortAboutPage(activity) }
            host.height > 80 && runCatching { feedbackLineCount(message) > 1 }.getOrDefault(false)
        }
        val longHeight = host.height
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        chooseUpdateChannel(UpdateChannel.STABLE)
        workers.removeAt(0).run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
        await { compose.runOnUiThread { layoutShortAboutPage(activity) }; host.minimumHeight == 0 && host.height < longHeight }
        assertEquals("old multiline height cannot remain as a permanent spacer", 0, host.minimumHeight)
    }

    @Test fun channelResultAfterWindowFocusRoundTripDoesNotReplayRevealOrMoveFocus() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        val scroll = shortAboutViewport(activity)
        // Put the channel near the bottom of the short viewport so a late reveal
        // would need to scroll; selection and the dialog still use the real A2UI UI.
        val channelBottom = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().boundsInWindow.bottom
        compose.runOnIdle { scroll.scrollBy(0, (channelBottom - 275f).toInt()) }
        assertTrue("fixture must have a nonzero viewport", scroll.scrollY > 0)
        compose.runOnIdle { requireNotNull(controller).windowFocusChanged(true) }
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        awaitChannelAction()
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
        val viewport = scroll.scrollY
        val focused = activity.window.decorView.findFocus()
        assertNotNull("the focused channel requires an Android focus owner", focused)
        compose.runOnIdle {
            requireNotNull(controller).windowFocusChanged(false)
            requireNotNull(controller).windowFocusChanged(true)
        }
        assertEquals(viewport, scroll.scrollY)
        pending.run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame(scroll, descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("a lost and regained window must not replay the old reveal", viewport, scroll.scrollY)
        assertSame("the late result must not move focus", focused, activity.window.decorView.findFocus())
        compose.onNodeWithTag("update-channel-action").assertIsFocused()
    }


    /**
     * A queued lookup has not allocated a real ticket yet. Do not re-enable a
     * second same-channel manual action merely because About was left and reopened.
     * Depends on helpers in channel-feedback-tests-snippet.kt.
     */
    private fun verifyReturnKeepsCheckingUntilOldWorkerFinishes(channelTriggered: Boolean) {
        val activity = start()
        focusForegroundAbout(activity)
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        if (channelTriggered) chooseUpdateChannel(UpdateChannel.BETA) else {
            awaitCheck(activity)
            clickCheck(activity)
            await { workers.size == 1 }
        }
        assertEquals("CHECKING", stageName(activity))
        val previousChannel = UpdateAvailability.channel(app)
        val queuedOld = workers.removeAt(0)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "settings")
            render(activity)
            ReflectionHelpers.setField(activity, "page", "about")
            render(activity)
        }
        awaitChannelAction()
        assertEquals(previousChannel, UpdateAvailability.channel(app))
        assertEquals("returning must not release the in-flight check gate", "CHECKING", stageName(activity))
        assertTrue("no additional user check may have been scheduled", workers.isEmpty())
        compose.onNodeWithTag("update_check_action").assertDoesNotExist()
        // The original worker really allocates and commits a ticket only now.
        queuedOld.run()
        await { stageName(activity) == "IDLE" }
        awaitCheck(activity)
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
        assertTrue("old result must not cause another queued action", workers.isEmpty())
        // A new explicit click is allowed only after the prior worker completed.
        clickCheck(activity)
        await { workers.size == 1 }
        assertEquals("CHECKING", stageName(activity))
        workers.removeAt(0).run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
    }

    @Test fun returningToAboutKeepsQueuedChannelCheckGated() = withPhoneBrowser {
        verifyReturnKeepsCheckingUntilOldWorkerFinishes(channelTriggered = true)
    }

    @Test fun returningToAboutKeepsQueuedManualCheckGated() = withPhoneBrowser {
        verifyReturnKeepsCheckingUntilOldWorkerFinishes(channelTriggered = false)
    }

    private fun visibleScrollBounds(scroll: ScrollView): Pair<Float, Float> {
        val location = IntArray(2)
        scroll.getLocationInWindow(location)
        return (location[1] + scroll.paddingTop).toFloat() to
            (location[1] + scroll.height - scroll.paddingBottom).toFloat()
    }

    private fun semanticText(node: androidx.compose.ui.semantics.SemanticsNode): String {
        val config = node.config
        val pieces = mutableListOf<String>()
        if (config.contains(androidx.compose.ui.semantics.SemanticsProperties.Text))
            pieces += config[androidx.compose.ui.semantics.SemanticsProperties.Text].map { it.text }
        if (config.contains(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription))
            pieces += config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription]
        if (config.contains(androidx.compose.ui.semantics.SemanticsProperties.StateDescription))
            pieces += config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        return pieces.joinToString(" ")
    }

    private fun placeWholeChannelAtViewportBottom(scroll: ScrollView) {
        val initial = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().boundsInWindow
        val (_, bottom) = visibleScrollBounds(scroll)
        // Leave 4 px inside the actual viewport. ScrollView clamps if the desired
        // position cannot be reached; the assertions below make that a fixture error.
        compose.runOnIdle { scroll.scrollBy(0, (initial.bottom - (bottom - 4f)).toInt()) }
        val button = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().boundsInWindow
        val (top, actualBottom) = visibleScrollBounds(scroll)
        assertTrue("fixture: whole button must be in the visible viewport", button.top >= top && button.bottom <= actualBottom)
        assertTrue("fixture: button bottom must be close to the visible lower edge", button.bottom >= actualBottom - 16f)
        assertTrue("fixture: viewport must already be scrolled", scroll.scrollY > 0)
    }

    private fun assertInlineResultAtViewportBottom(result: UpdateCheckResult, expectedStage: String) {
        val activity = start()
        setSyntheticResult(activity, result)
        val scroll = shortAboutViewport(activity)
        placeWholeChannelAtViewportBottom(scroll)
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        placeWholeChannelAtViewportBottom(scroll)
        val before = scroll.scrollY
        pending.run()
        await { stageName(activity) == expectedStage }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        await { compose.onAllNodes(hasTestTag("update-channel-feedback")).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame("completion must not rebuild the page", scroll,
            descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("completion must not auto-scroll", before, scroll.scrollY)
        val button = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        val status = compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).fetchSemanticsNode()
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertIsDisplayed()
        val (viewportTop, viewportBottom) = visibleScrollBounds(scroll)
        assertTrue("inline status must be visible within the real viewport",
            status.boundsInWindow.top >= viewportTop && status.boundsInWindow.bottom <= viewportBottom)
        assertTrue("status must be inside its triggering button",
            status.boundsInWindow.top >= button.boundsInWindow.top && status.boundsInWindow.bottom <= button.boundsInWindow.bottom)
        val inlineText = semanticText(status)
        assertTrue("status must expose concise readable semantics", inlineText.isNotBlank())
        assertTrue("merged button must expose the short status to accessibility services",
            semanticText(button).contains(inlineText))
        val detail = compose.onNodeWithTag("update-channel-feedback").fetchSemanticsNode()
        assertTrue("complete feedback stays below the channel button", detail.boundsInWindow.top >= button.boundsInWindow.bottom)
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    @Test fun channelAvailableShowsAccessibleInlineStatusWithoutScrollingAtBottom() = withPhoneBrowser {
        assertInlineResultAtViewportBottom(UpdateCheckResult.Available(release), "AVAILABLE")
    }

    @Test fun channelUpToDateShowsAccessibleInlineStatusWithoutScrollingAtBottom() = withPhoneBrowser {
        assertInlineResultAtViewportBottom(UpdateCheckResult.UpToDate, "IDLE")
    }

    @Test fun channelFailureShowsAccessibleInlineStatusWithoutScrollingAtBottom() = withPhoneBrowser {
        assertInlineResultAtViewportBottom(UpdateCheckResult.Failed, "FAILED")
    }

    @Test fun manualCheckDoesNotKeepOrCreateChannelInlineResult() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        awaitCheck(activity)
        clickCheck(activity)
        await { workers.size == 1 }
        workers.removeAt(0).run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-check-feedback")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        val check = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
        val detail = compose.onNodeWithTag("update-check-feedback").fetchSemanticsNode()
        assertTrue(detail.boundsInWindow.top >= check.boundsInWindow.bottom)
    }

    @Test fun automaticUpdateUsesPageTopAndNeverChannelInlineStatus() = withPhoneBrowser {
        val activity = start()
        awaitChannelAction()
        compose.runOnIdle {
            val ticket = requireNotNull(UpdateAvailability.beginCheck(app, 1_000L, force = false))
            assertTrue(UpdateAvailability.finishCheck(app, ticket, 1_000L, release, failed = false))
            shadowOf(Looper.getMainLooper()).idle()
        }
        await { compose.onAllNodes(hasTestTag("connection_hint:update")).fetchSemanticsNodes().size == 1 }
        val notice = compose.onNodeWithTag("connection_hint:update").fetchSemanticsNode()
        val button = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        assertTrue(notice.boundsInWindow.bottom <= button.boundsInWindow.top)
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithTag("update-check-feedback").assertDoesNotExist()
    }

    @Test fun staleChannelAbaCannotAttachOldResultStatus() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        chooseUpdateChannel(UpdateChannel.STABLE)
        val current = workers.removeAt(0)
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("CHECKING", stageName(activity))
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertDoesNotExist()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        current.run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(activity.getString(R.string.settings_update_no_available)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertDoesNotExist()
    }

    @Test fun oldChannelResultAfterLeavingAndReturningHasNoNewVisitStatus() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle {
            ReflectionHelpers.setField(activity, "page", "settings"); render(activity)
            ReflectionHelpers.setField(activity, "page", "about"); render(activity)
        }
        assertEquals("CHECKING", stageName(activity))
        old.run()
        await { stageName(activity) == "IDLE" }
        awaitChannelAction()
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertDoesNotExist()
    }

    @Test fun oldChannelResultCannotAttachToRecreatedAbout() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        chooseUpdateChannel(UpdateChannel.BETA)
        val old = workers.removeAt(0)
        compose.runOnIdle { requireNotNull(controller).pause().stop().destroy() }
        controller = null
        val recreated = start()
        old.run()
        shadowOf(Looper.getMainLooper()).idle()
        awaitChannelAction()
        assertEquals("IDLE", stageName(recreated))
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("update-channel-feedback").assertDoesNotExist()
    }

    @Test fun userScrollDuringChannelCheckIsNeverUndoneByInlineResult() = withPhoneBrowser {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.Failed)
        val scroll = shortAboutViewport(activity)
        placeWholeChannelAtViewportBottom(scroll)
        chooseUpdateChannel(UpdateChannel.BETA)
        val pending = workers.removeAt(0)
        val beforeUserMove = scroll.scrollY
        assertTrue(beforeUserMove > 0)
        compose.runOnIdle { scroll.scrollTo(0, 0) }
        assertEquals(0, scroll.scrollY)
        pending.run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertEquals("result must not override a later user scroll", 0, scroll.scrollY)
        // The user can return to the control; an off-screen result may remain off-screen.
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode().boundsInWindow
        val (_, viewportBottom) = visibleScrollBounds(scroll)
        compose.runOnIdle { scroll.scrollBy(0, (channel.bottom - (viewportBottom - 4f)).toInt()) }
        compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("update-channel-feedback").assertExists()
    }

    @Test fun channelNoValidatedNetworkShowsCheckFailureAtTheChannel() = withPhoneBrowser {
        val activity = start()
        activity.updateCheckRequest = { _, _ -> throw java.io.IOException("synthetic no validated internet") }
        chooseUpdateChannel(UpdateChannel.BETA)
        workers.removeAt(0).run()
        await { stageName(activity) == "FAILED" }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val status = compose.onNodeWithTag("update-channel-inline-status", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(activity.getString(R.string.settings_update_channel_failed_short), semanticText(status))
        compose.onNodeWithText(activity.getString(R.string.settings_update_check_failed)).assertExists()
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        val detail = compose.onNodeWithTag("update-channel-feedback").fetchSemanticsNode()
        assertTrue(detail.boundsInWindow.top >= channel.boundsInWindow.bottom)
    }

    /**
     * Candidate for AboutUpdateCheckActionIntegrationTest. Unlike a fixed second
     * processor gate, this is armed only AFTER the READY panel's real check
     * surface has been created and measured. The next processor is the actual
     * CHECKING row surface, and no fake button or fake measurement is used.
     * Depends on withPhoneBrowser, awaitCheck, chooseUpdateChannel,
     * shortAboutViewport, stage, and layoutShortAboutPage from the About fixtures.
     */
    private class ArmableCheckProcessor {
        val armed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            count.incrementAndGet()
            val real = A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(handler))
            return object : Processor by real {
                override suspend fun collectMessages() {
                    if (armed.compareAndSet(true, false)) {
                        entered.complete(Unit)
                        release.await()
                    }
                    real.collectMessages()
                }
            }
        }
    }

    private fun prepareMeasuredReadyPanel(activity: DiPlayActivity, apk: java.io.File) {
        compose.runOnIdle {
            UpdateAvailability.save(app, release)
            ReflectionHelpers.setField(activity, "updateRelease", release)
            ReflectionHelpers.setField(activity, "updateFile", apk)
            ReflectionHelpers.setField(activity, "updateSavedPath", "synthetic-path-" + "x".repeat(200))
            ReflectionHelpers.setField(activity, "updateSavedUri", android.net.Uri.parse("content://example.test/export/1"))
            ReflectionHelpers.setField(activity, "updateReadyChannelSnapshot", UpdateAvailability.channelSnapshot(app))
            stage(activity, "READY")
            render(activity)
        }
        awaitChannelAction()
        awaitCheck(activity) // READY also includes a check button; let it fully start.
        await { compose.onAllNodes(hasTestTag("update_install_action")).fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { layoutShortAboutPage(activity) }
    }

    @Test fun readyToChannelCheckingWaitsForRealDisabledButtonMeasurementBeforeReleasingHeight() = withPhoneBrowser {
        val probe = ArmableCheckProcessor()
        val activity = start(probe::create)
        val apk = java.io.File.createTempFile("synthetic-ready-", ".apk", activity.cacheDir)
        apk.writeBytes(byteArrayOf(1, 2, 3))
        try {
            awaitCheck(activity) // First, initial IDLE surface.
            prepareMeasuredReadyPanel(activity, apk) // Second, actual READY surface.
            val scroll = shortAboutViewport(activity)
            val row = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost")
            compose.runOnIdle { layoutShortAboutPage(activity) }
            assertTrue("READY row must occupy measured height", row.height > 0)
            val readyHeight = row.height
            val scrollBefore = scroll.scrollY
            assertTrue("fixture must begin with a scrolled viewport", scrollBefore > 0)
            setSyntheticResult(activity, UpdateCheckResult.UpToDate)
            probe.armed.set(true)
            val startedAt = android.os.SystemClock.uptimeMillis()
            chooseUpdateChannel(UpdateChannel.BETA)
            assertEquals(1, workers.size) // Keep lookup pending: isolate row rendering.
            await { probe.entered.isCompleted }
            assertEquals("CHECKING", stageName(activity))
            assertNull("the replacement A2UI check button must still be unrendered", checkButton(activity))
            assertSame(row, ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost"))
            compose.runOnIdle { layoutShortAboutPage(activity) }
            assertTrue("run the barrier assertions before the 1.5 s fallback",
                android.os.SystemClock.uptimeMillis() - startedAt < 1_500L)
            assertTrue("unmeasured replacement must retain the old row height", row.minimumHeight >= readyHeight)
            assertEquals("the pre-existing scroll must not clamp while the real processor is held", scrollBefore, scroll.scrollY)
            assertSame(scroll, descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())

            probe.release.complete(Unit)
            val button = awaitCheck(activity)
            await {
                compose.runOnUiThread { layoutShortAboutPage(activity) }
                button.isAttachedToWindow && button.width > 0 && button.height > 0 && row.minimumHeight == 0
            }
            assertTrue("measurement, not the 1.5 s fallback, must release this hold",
                android.os.SystemClock.uptimeMillis() - startedAt < 1_500L)
            val semantics = compose.onNodeWithTag("update_check_action").fetchSemanticsNode()
            assertTrue("the measured CHECKING action must be disabled",
                semantics.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled))
            assertTrue("the actual Compose button must have a nonzero measured height", semantics.boundsInWindow.height > 0f)
            assertSame(row, ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost"))
        } finally {
            probe.release.complete(Unit)
            apk.delete()
        }
    }

    @Test fun stalledCheckingProcessorEventuallyUsesTheExplicitReservationTimeout() = withPhoneBrowser {
        val probe = ArmableCheckProcessor()
        val activity = start(probe::create)
        val apk = java.io.File.createTempFile("synthetic-ready-", ".apk", activity.cacheDir)
        apk.writeBytes(byteArrayOf(1, 2, 3))
        try {
            awaitCheck(activity)
            prepareMeasuredReadyPanel(activity, apk)
            val scroll = shortAboutViewport(activity)
            val row = ReflectionHelpers.getField<android.widget.FrameLayout>(activity, "updateRowHost")
            compose.runOnIdle { layoutShortAboutPage(activity) }
            val readyHeight = row.height
            assertTrue(readyHeight > 0 && scroll.scrollY > 0)
            setSyntheticResult(activity, UpdateCheckResult.UpToDate)
            probe.armed.set(true)
            val startedAt = android.os.SystemClock.uptimeMillis()
            chooseUpdateChannel(UpdateChannel.BETA)
            await { probe.entered.isCompleted }
            assertNull(checkButton(activity))
            assertTrue("the timeout must not have elapsed before the first assertion",
                android.os.SystemClock.uptimeMillis() - startedAt < 1_500L)
            assertTrue("the hold starts at the READY row height", row.minimumHeight >= readyHeight)
            // Explicitly advance the paused Robolectric looper; the real processor
            // remains blocked, so only the advertised fallback can release the hold.
            compose.runOnIdle {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_501))
            }
            assertNull("fallback does not fabricate a rendered check control", checkButton(activity))
            assertEquals("the 1.5 s timeout must bound an unrendered reservation", 0, row.minimumHeight)
        } finally {
            probe.release.complete(Unit)
            apk.delete()
        }
    }

    private fun mixedKeyboardThenTouchChannelChoice(userScrollsAfterSelection: Boolean) {
        val activity = start()
        setSyntheticResult(activity, UpdateCheckResult.UpToDate)
        val scroll = shortAboutViewport(activity)
        awaitCheck(activity)
        compose.onNodeWithTag("update_check_action")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        val channel = compose.onNodeWithTag("update-channel-action").fetchSemanticsNode()
        val location = IntArray(2)
        scroll.getLocationInWindow(location)
        compose.runOnIdle { scroll.scrollBy(0, (channel.boundsInWindow.top - location[1] - 40f).toInt()) }
        compose.onNodeWithTag("update_check_action").assertIsFocused()
        compose.onNodeWithTag("update-channel-action").performTouchInput { click() }
        await { compose.onAllNodes(hasTestTag("update-channel-BETA")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-BETA").performTouchInput { click() }
        await { workers.size == 1 }
        val pending = workers.removeAt(0)
        if (userScrollsAfterSelection) compose.runOnIdle { scroll.scrollTo(0, 0) }
        val beforeResult = scroll.scrollY
        pending.run()
        await { stageName(activity) == "IDLE" }
        await { compose.onAllNodes(hasTestTag("update-channel-inline-status"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val barrier = AtomicBoolean(false)
        compose.runOnIdle { scroll.post { barrier.set(true) } }
        await { barrier.get() }
        assertSame(scroll, descendants(activity.window.decorView).filterIsInstance<ScrollView>().first())
        assertEquals("channel result must not restore a stale check-button scroll", beforeResult, scroll.scrollY)
        compose.onNodeWithTag("update_check_action").assertIsNotFocused()
        if (userScrollsAfterSelection) assertEquals(0, scroll.scrollY)
    }

    @Test fun touchChannelAfterKeyboardCheckFocusDoesNotRestoreTheOldFocus() = withPhoneBrowser {
        mixedKeyboardThenTouchChannelChoice(userScrollsAfterSelection = false)
    }

    @Test fun touchChannelThenUserScrollDoesNotRestoreTheOldFocus() = withPhoneBrowser {
        mixedKeyboardThenTouchChannelChoice(userScrollsAfterSelection = true)
    }

}
