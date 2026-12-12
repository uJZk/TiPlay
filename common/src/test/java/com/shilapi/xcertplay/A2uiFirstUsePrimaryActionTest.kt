package com.shilapi.xcertplay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.ScrollView
import android.view.View
import android.view.ViewGroup
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.graphics.toArgb
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.util.ReflectionHelpers

/** Real first-use window and SDK dispatch; all permission state is synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUsePrimaryActionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val history get() = context.getSharedPreferences("tiplay_permission_requests", 0)
    private val completed get() = context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false)

    @Before fun setup() {
        AppLocale.save(context, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            context.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
        val required = BrowserPermissionStatus.runtimeGroups(context).flatMap { it.permissions }.distinct()
        shadowOf(context).grantPermissions(*required.toTypedArray())
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @After fun cleanup() { controller?.pause()?.stop()?.destroy() }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(gate: DelayedAction? = null) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            if (gate != null) it.get().primaryActionProcessorFactory = gate::create
        }.setup()
        focusHost(true)
    }

    private fun focusHost(focused: Boolean) {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(focused) }
        await { activity.window.decorView.hasWindowFocus() == focused }
    }

    private fun click() {
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("onboarding-primary-action").performClick()
    }

    private class DelayedAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val spy = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(spy))
        }
    }

    @Test fun realSdkClickRequestsOnlyCurrentMissingPermission() {
        open()
        click()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), shadowOf(activity).lastRequestedPermission.requestedPermissions)
        assertTrue(history.getBoolean(Manifest.permission.RECORD_AUDIO, false))
        assertFalse(completed)
    }

    @Test fun heldSdkClickCannotActAfterPermissionChangesAndPauseResume() {
        val gate = DelayedAction()
        open(gate)
        try {
            click()
            await { gate.entered.isCompleted }
            shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
            compose.runOnUiThread { requireNotNull(controller).pause().resume() }
            focusHost(true)
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertFalse(completed)
            assertFalse(activity.isFinishing)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun duplicateHeldClicksDispatchOnlyOnceAndOldEventCannotCrossFocusLoss() {
        val gate = DelayedAction()
        val accepted = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().primaryActionProcessorFactory = gate::create
            it.get().primaryDispatchObserved = { accepted.incrementAndGet() }
        }.setup()
        focusHost(true)
        try {
            click()
            await { gate.entered.isCompleted }
            click()
            assertEquals(1, accepted.get())
            focusHost(false)
            focusHost(true)
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertFalse(completed)
            click()
            await { shadowOf(activity).lastRequestedPermission != null }
            assertEquals(2, accepted.get())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun heldOldSdkActionCannotConsumeNewPendingAfterPermissionRefresh() {
        val gate = DelayedAction()
        val accepted = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().primaryActionProcessorFactory = gate::create
            it.get().primaryDispatchObserved = { accepted.incrementAndGet() }
        }.setup()
        focusHost(true)
        try {
            click()
            await { gate.entered.isCompleted }
            assertEquals(1, accepted.get())
            compose.runOnIdle {
                shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh")
            }
            val finish = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish)
            await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and
                androidx.compose.ui.test.hasText(finish)).fetchSemanticsNodes().size == 1 }
            click()
            assertEquals("The new click must be accepted before the old event is released", 2, accepted.get())
            assertFalse("No completion may run while the SDK interceptor is held", completed || activity.isFinishing)
            assertEquals(0, compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size)
            gate.release.complete(Unit)
            await { gate.processed.get() == 2 }
            await { activity.isFinishing || compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1 }
            assertNull("The obsolete grant action must never request the now-granted permission", shadowOf(activity).lastRequestedPermission)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun changedRequestHistoryRejectsHeldActionAndFreshClickUsesCurrentRoute() {
        val gate = DelayedAction()
        val settingsOpens = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            it.get().primaryActionProcessorFactory = gate::create
            it.get().openPermissionSettings = { settingsOpens.incrementAndGet() }
        }.setup()
        focusHost(true)
        try {
            click()
            await { gate.entered.isCompleted }
            history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertEquals(0, settingsOpens.get())
            assertFalse(completed)
            click()
            await { gate.processed.get() == 2 && settingsOpens.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun observedSameCountPermissionAbaRetiresHeldSdkAction() {
        val gate = DelayedAction()
        open(gate)
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnIdle {
                shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
                shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh")
            }
            compose.runOnIdle {
                shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh")
            }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull("The old action must not survive an observed same-count permission A→B→A", shadowOf(activity).lastRequestedPermission)
            assertFalse(completed || activity.isFinishing)
            click()
            await { gate.processed.get() == 2 && shadowOf(activity).lastRequestedPermission != null }
            assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), shadowOf(activity).lastRequestedPermission.requestedPermissions)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun focusLostDuringPrimarySettingsFailureDoesNotLaunchFallbackOrShowStaleFeedback() {
        history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        val attempts = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().launchAppPermissionSettings = { intent, _ -> builder.get().openPermissionSettings(intent) }
            builder.get().openPermissionSettings = {
                attempts.incrementAndGet()
                builder.windowFocusChanged(false)
                throw ActivityNotFoundException()
            }
        }.setup()
        focusHost(true)
        click()
        await { attempts.get() == 1 && !activity.hasWindowFocus() }
        compose.waitForIdle()
        assertEquals("A stale action must not open the fallback", 1, attempts.get())
        assertEquals("A stale action must not leave feedback on the retired button", 0,
            compose.onAllNodes(hasTestTag("onboarding-primary-error")).fetchSemanticsNodes().size)
        assertFalse(completed || activity.isFinishing)
    }

    @Test fun failedSettingsRoutesShowFeedbackBelowOriginalButton() {
        history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        val attempts = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().launchAppPermissionSettings = { intent, _ -> it.get().openPermissionSettings(intent) }
            it.get().openPermissionSettings = { attempts.incrementAndGet(); throw ActivityNotFoundException() }
        }.setup()
        focusHost(true)
        click()
        await { compose.onAllNodes(hasTestTag("onboarding-primary-error")).fetchSemanticsNodes().size == 1 }
        assertEquals(2, attempts.get())
        val button = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("onboarding-primary-error").fetchSemanticsNode()
        assertTrue(feedback.size.height > 0 && feedback.size.width > 0)
        assertTrue(feedback.positionInWindow.y >= button.positionInWindow.y + button.size.height - 1f)
        assertFalse(completed)
    }

    private fun actualPrimaryTextColor(): Int {
        val label = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_grant_missing)
        val matcher = hasText(label, substring = true) and hasAnyAncestor(hasTestTag("onboarding-primary-action")) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val node = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().single()
        val getLayouts = requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle { assertTrue(getLayouts(layouts)) }
        assertEquals(1, layouts.size)
        return layouts.single().layoutInput.style.color.toArgb()
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp-notnight")
    fun primaryActualMaterialTextUsesLightColorScheme() {
        assertEquals(Configuration.UI_MODE_NIGHT_NO, context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        open()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals("The rendered button label must use the actual light Material3 onPrimary color",
            lightColorScheme().onPrimary.toArgb(), actualPrimaryTextColor())
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp-night")
    fun primaryActualMaterialTextUsesDarkColorScheme() {
        assertEquals(Configuration.UI_MODE_NIGHT_YES, context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        open()
        assertEquals(Configuration.UI_MODE_NIGHT_YES, activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals("The rendered button label must use the actual dark Material3 onPrimary color",
            darkColorScheme().onPrimary.toArgb(), actualPrimaryTextColor())
    }

    @Test fun primaryFailureAndLaterRealWheelDoNotUndoUserScroll() {
        history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        val attempts = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().launchAppPermissionSettings = { intent, _ -> builder.get().openPermissionSettings(intent) }
            builder.get().openPermissionSettings = { attempts.incrementAndGet(); throw ActivityNotFoundException() }
        }.setup().visible()
        focusHost(true)
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
        assertTrue("The page must use the real first-use viewport", scroll is FirstUseScrollView)
        await { scroll.isAttachedToWindow && scroll.isShown && scroll.height > 0 && scroll.childCount == 1 &&
            scroll.getChildAt(0).height > scroll.height }
        val maximum = scroll.getChildAt(0).height - scroll.height
        compose.runOnUiThread { scroll.scrollTo(0, maximum / 2) }
        assertTrue("The viewport must allow wheel movement in both directions", scroll.scrollY > 0 && scroll.scrollY < maximum)
        click()
        await { attempts.get() == 2 && compose.onAllNodes(hasTestTag("onboarding-primary-error")).fetchSemanticsNodes().size == 1 }
        val button = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        val feedback = compose.onNodeWithTag("onboarding-primary-error").fetchSemanticsNode()
        assertTrue("The error must be below its own trigger", feedback.boundsInWindow.top >= button.boundsInWindow.bottom)
        val decor = activity.window.decorView
        val visible = Rect()
        assertTrue(decor.getGlobalVisibleRect(visible))
        val screen = IntArray(2); val window = IntArray(2)
        decor.getLocationOnScreen(screen); decor.getLocationInWindow(window)
        visible.offset(window[0] - screen[0], window[1] - screen[1])
        for (node in listOf(button, feedback)) {
            val bounds = node.boundsInWindow
            assertTrue("The trigger and feedback must be fully visible", bounds.width + 1f >= node.size.width &&
                bounds.height + 1f >= node.size.height && bounds.left >= visible.left && bounds.top >= visible.top &&
                bounds.right <= visible.right && bounds.bottom <= visible.bottom)
        }
        val before = scroll.scrollY
        val location = IntArray(2); val decorLocation = IntArray(2)
        scroll.getLocationInWindow(location); decor.getLocationInWindow(decorLocation)
        val x = (location[0] - decorLocation[0] + scroll.width / 2f)
        val y = (location[1] - decorLocation[1] + scroll.height / 2f)
        val time = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, -1f) }
        val event = MotionEvent.obtain(time, time, MotionEvent.ACTION_SCROLL, 1, arrayOf(props), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try { compose.runOnUiThread { assertTrue("The real window must accept the wheel", decor.dispatchGenericMotionEvent(event)) } }
        finally { event.recycle() }
        await { scroll.scrollY != before }
        val afterWheel = scroll.scrollY
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        assertEquals("Feedback must not move the viewport after the user wheel", afterWheel, scroll.scrollY)
    }

    @Test fun changedRationaleRejectsHeldEventAndFreshClickRequestsPermission() {
        history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        shadowOf(context.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, false)
        val gate = DelayedAction()
        val settingsOpens = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().primaryActionProcessorFactory = gate::create
            it.get().openPermissionSettings = { settingsOpens.incrementAndGet() }
            it.get().launchAppPermissionSettings = { _, _ -> settingsOpens.incrementAndGet() }
        }.setup()
        focusHost(true)
        try {
            click()
            await { gate.entered.isCompleted }
            shadowOf(context.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, true)
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertEquals(0, settingsOpens.get())
            click()
            await { gate.processed.get() == 2 && shadowOf(activity).lastRequestedPermission != null }
            assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), shadowOf(activity).lastRequestedPermission.requestedPermissions)
            assertEquals(0, settingsOpens.get())
        } finally { gate.release.complete(Unit) }
    }

    @Test fun heldEventCannotRequestOrCompleteAfterDestroy() {
        val gate = DelayedAction()
        open(gate)
        val oldActivity = activity
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().stop().destroy() }
            controller = null
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            assertNull(shadowOf(oldActivity).lastRequestedPermission)
            assertFalse(completed)
        } finally { gate.release.complete(Unit) }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    @Test fun realPrimaryButtonKeepsFocusAcrossGrantToFinishLabelRefresh() {
        open()
        val oldTouchMode = activity.window.decorView.isInTouchMode
        try {
            await { compose.onAllNodes(hasTestTag("onboarding-primary-action")).fetchSemanticsNodes().size == 1 }
            compose.runOnUiThread {
                assertTrue(activity.hasWindowFocus())
                ReflectionHelpers.callStaticMethod<Void>(org.robolectric.shadows.ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                val host = requireNotNull(activity.window.decorView.findViewWithTag<View>("onboarding_primary_action"))
                val inner = descendants(host).single { it.javaClass.simpleName == "AndroidComposeView" }
                assertTrue("The real Compose host must be attached", inner.isAttachedToWindow)
                assertTrue("The real Compose host must be shown", inner.isShown)
                assertTrue("The real Compose host must accept focus", inner.requestFocusFromTouch())
                assertTrue("The real Compose host must hold focus", inner.hasFocus())
            }
            val node = compose.onNodeWithTag("onboarding-primary-action")
            node.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            node.assertIsFocused()
            val previousId = node.fetchSemanticsNode().id
            compose.runOnIdle {
                shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
                ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh")
            }
            await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and
                androidx.compose.ui.test.hasText(activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish))).fetchSemanticsNodes().size == 1 }
            assertEquals(previousId, node.fetchSemanticsNode().id)
            node.assertIsFocused()
            assertFalse(completed)
        } finally {
            compose.runOnUiThread {
                ReflectionHelpers.callStaticMethod<Void>(org.robolectric.shadows.ShadowWindowManagerGlobal::class.java, "setInTouchMode",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, oldTouchMode))
            }
        }
    }

    private fun latestPrimarySnapshotPublished(): Boolean {
        var matches = false
        compose.runOnUiThread {
            matches = try {
                val control = requireNotNull(ReflectionHelpers.getField<Any?>(activity, "primaryAction"))
                // display is backed by Compose's mutableState delegate, not a JVM field named display.
                val display = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(control, "getDisplay"))
                val shown = ReflectionHelpers.getField<Any?>(display, "snapshot")
                val actual = ReflectionHelpers.callInstanceMethod<Any?>(activity, "readPrimarySnapshot")
                shown != null && shown == actual
            } catch (failure: Throwable) {
                throw AssertionError("Cannot inspect the current primary snapshot", failure)
            }
        }
        return matches
    }

    @Test fun rejectedStaleVisibleGrantRefreshesWithoutHostCallbackAndFreshClickWorks() {
        open()
        val grant = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_grant_missing)
        val finish = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(grant)).fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO) }
        assertEquals("The old grant label must be visible before the click", 1,
            compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(grant)).fetchSemanticsNodes().size)
        click()
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(finish)).fetchSemanticsNodes().size == 1 }
        assertFalse("The discarded click must not complete setup", completed || activity.isFinishing)
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertEquals(0, compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size)
        click()
        await { activity.isFinishing || compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1 }
    }

    @Test fun rejectedStaleSameCountPermissionReplacementPublishesNewOwnerAndFreshClickRequestsIt() {
        open()
        await { latestPrimarySnapshotPublished() }
        compose.runOnIdle {
            shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
            shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        assertFalse("The synthetic permission replacement must make the displayed owner stale", latestPrimarySnapshotPublished())
        click()
        await { latestPrimarySnapshotPublished() }
        assertNull("The stale click must not request the previous permission", shadowOf(activity).lastRequestedPermission)
        assertFalse(completed || activity.isFinishing)
        click()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(activity).lastRequestedPermission.requestedPermissions)
    }

    @Test fun delayedStaleRefreshCannotDismissTheActualConfirmationDialog() {
        val heldRefresh = CopyOnWriteArrayList<Runnable>()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().primaryStalePost = { _, task -> heldRefresh.add(task); true }
        }.setup()
        focusHost(true)
        await { latestPrimarySnapshotPublished() }
        assertNull(shadowOf(activity).lastRequestedPermission)
        history.edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).commit()
        assertFalse(latestPrimarySnapshotPublished())
        click()
        await { heldRefresh.size == 1 }
        assertFalse(completed || activity.isFinishing)
        val continueText = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_continue)
        await { compose.onAllNodes(androidx.compose.ui.test.hasText(continueText)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(continueText).performClick()
        await { compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1 }
        val dialogNode = compose.onNodeWithTag("onboarding-missing-dialog").fetchSemanticsNode().id
        assertTrue("The host must still be focused at the delayed callback precondition", activity.hasWindowFocus())
        compose.runOnUiThread { heldRefresh.single().run() }
        compose.waitForIdle()
        assertEquals("The old refresh must not replace or dismiss the open confirmation", dialogNode,
            compose.onNodeWithTag("onboarding-missing-dialog").fetchSemanticsNode().id)
        assertFalse(completed || activity.isFinishing)
        assertNull("The delayed stale refresh must not launch a system request", shadowOf(activity).lastRequestedPermission)
    }

    @Test fun delayedStaleRefreshCannotRunAfterHostLosesFocus() {
        val heldRefresh = CopyOnWriteArrayList<Runnable>()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().primaryStalePost = { _, task -> heldRefresh.add(task); true }
        }.setup()
        focusHost(true)
        compose.runOnIdle { shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO) }
        click()
        await { heldRefresh.size == 1 }
        assertFalse(latestPrimarySnapshotPublished())
        focusHost(false)
        compose.runOnUiThread { heldRefresh.single().run() }
        compose.waitForIdle()
        assertFalse("A stale callback must not refresh a window that lost focus", latestPrimarySnapshotPublished())
        assertFalse(completed || activity.isFinishing)
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun staleHeldSdkActionRefreshesWithoutLifecycleRoundTripAndNewClickWorks() {
        val gate = DelayedAction()
        open(gate)
        try {
            click()
            await { gate.entered.isCompleted }
            compose.runOnIdle { shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO) }
            gate.release.complete(Unit)
            await { gate.processed.get() == 1 }
            val finish = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish)
            await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(finish)).fetchSemanticsNodes().size == 1 }
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertFalse(completed || activity.isFinishing)
            assertEquals(0, compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size)
            click()
            await { gate.processed.get() == 2 && (activity.isFinishing ||
                compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1) }
        } finally { gate.release.complete(Unit) }
    }

    @Test fun staleVisibleFinishActionCannotRequestBeforeHostRefresh() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = DelayedAction()
        gate.release.complete(Unit)
        val accepted = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().primaryActionProcessorFactory = gate::create
            it.get().primaryDispatchObserved = { accepted.incrementAndGet() }
        }.setup()
        focusHost(true)
        val finish = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(finish)).fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO) }
        val node = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        assertTrue(node.config.contains(SemanticsActions.OnClick))
        assertFalse(node.config.contains(SemanticsProperties.Disabled))
        assertEquals(1, compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(finish)).fetchSemanticsNodes().size)
        val decor = activity.window.decorView
        val host = requireNotNull(decor.findViewWithTag<View>("onboarding_primary_action"))
        assertTrue(host.isAttachedToWindow && host.isShown && host.windowToken == decor.windowToken && activity.hasWindowFocus())
        val visible = Rect()
        assertTrue(decor.getGlobalVisibleRect(visible))
        val screen = IntArray(2); val window = IntArray(2)
        decor.getLocationOnScreen(screen); decor.getLocationInWindow(window)
        visible.offset(window[0] - screen[0], window[1] - screen[1])
        val bounds = node.boundsInWindow
        assertTrue("The old finish action must be completely visible in the real window", bounds.width + 1f >= node.size.width &&
            bounds.height + 1f >= node.size.height && bounds.left >= visible.left && bounds.top >= visible.top &&
            bounds.right <= visible.right && bounds.bottom <= visible.bottom)
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        compose.waitForIdle()
        val staleDispatches = accepted.get()
        if (staleDispatches > 0) await { gate.processed.get() == staleDispatches }
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertFalse(completed || activity.isFinishing)
        assertEquals(0, compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size)
        compose.runOnIdle { ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh") }
        val grant = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_grant_missing)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(grant)).fetchSemanticsNodes().size == 1 }
        click()
        await { shadowOf(activity).lastRequestedPermission != null }
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), shadowOf(activity).lastRequestedPermission.requestedPermissions)
    }

    @Test fun staleVisibleGrantActionCannotCompleteBeforeHostRefresh() {
        val dispatched = AtomicInteger()
        val processed = AtomicInteger()
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also { builder ->
            builder.get().scheduleOpenUpdateCheck = {}
            builder.get().primaryDispatchObserved = { dispatched.incrementAndGet() }
            builder.get().primaryActionProcessorFactory = { catalog, handler ->
                val observer = object : A2uiActionInterceptor {
                    override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? =
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
                A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(observer))
            }
        }.setup()
        focusHost(true)
        val grant = activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_grant_missing)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(grant)).fetchSemanticsNodes().size == 1 }
        // Android changes permission independently before Activity.refresh publishes a new display snapshot.
        compose.runOnIdle { shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO) }
        assertEquals("The old grant label must remain displayed", 1,
            compose.onAllNodes(hasTestTag("onboarding-primary-action") and androidx.compose.ui.test.hasText(grant)).fetchSemanticsNodes().size)
        val visibleButton = compose.onNodeWithTag("onboarding-primary-action").fetchSemanticsNode()
        assertFalse("The old label must still be actionable for this negative control", visibleButton.config.contains(SemanticsProperties.Disabled))
        assertTrue("The old label must expose a real click", visibleButton.config.contains(SemanticsActions.OnClick))
        val decor = activity.window.decorView
        val host = requireNotNull(decor.findViewWithTag<View>("onboarding_primary_action"))
        assertTrue(host.isAttachedToWindow && host.isShown && host.windowToken == decor.windowToken && activity.hasWindowFocus())
        val visible = Rect()
        assertTrue(decor.getGlobalVisibleRect(visible))
        val screen = IntArray(2); val window = IntArray(2)
        decor.getLocationOnScreen(screen); decor.getLocationInWindow(window)
        visible.offset(window[0] - screen[0], window[1] - screen[1])
        val bounds = visibleButton.boundsInWindow
        assertTrue("The old action must be completely visible in the real window", bounds.width + 1f >= visibleButton.size.width &&
            bounds.height + 1f >= visibleButton.size.height && bounds.left >= visible.left && bounds.top >= visible.top &&
            bounds.right <= visible.right && bounds.bottom <= visible.bottom)
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        compose.waitForIdle()
        val staleDispatches = dispatched.get()
        if (staleDispatches > 0) await { processed.get() == staleDispatches }
        assertFalse("An obsolete grant label must not complete onboarding", completed || activity.isFinishing)
        assertNull("An obsolete grant label must not request a permission", shadowOf(activity).lastRequestedPermission)
        assertEquals("An obsolete grant label must not open confirmation", 0,
            compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size)
        compose.runOnIdle { ReflectionHelpers.callInstanceMethod<Void>(activity, "refresh") }
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and
            androidx.compose.ui.test.hasText(activity.getString(com.shilapi.xcertplay.host.R.string.onboarding_finish))).fetchSemanticsNodes().size == 1 }
        val before = dispatched.get()
        click()
        await { activity.isFinishing || compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1 }
        assertEquals("A fresh click must dispatch exactly once", before + 1, dispatched.get())
    }
}
