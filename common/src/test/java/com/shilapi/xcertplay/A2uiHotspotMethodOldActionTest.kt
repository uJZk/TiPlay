package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.protocol.A2uiEventAction
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.lifecycleScope
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Real local A2UI processor and ComponentActivity; not a complete phone-host integration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiHotspotMethodOldActionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity get() = controller.get()
    private lateinit var picker: A2uiHotspotMethodView
    private val selections = CopyOnWriteArrayList<HotspotAddressMethod>()

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
    }

    @After fun cleanup() {
        if (::picker.isInitialized) compose.runOnUiThread { picker.dispose() }
        if (::controller.isInitialized && !activity.isDestroyed) controller.pause().stop().destroy()
    }

    private fun await(stage: String, condition: () -> Boolean) = try {
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (failure: AssertionError) { throw AssertionError(stage, failure) }
    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1

    private fun open() {
        compose.runOnUiThread { controller.windowFocusChanged(true) }
        await("host window focus") { activity.window.decorView.hasWindowFocus() && has("hotspot-method-entry") }
        val previous = ShadowDialog.getShownDialogs().filter { it.isShowing }.toSet()
        compose.onNodeWithTag("hotspot-method-entry").performClick()
        await("new actual dialog") {
            has("hotspot-method-dialog") && ShadowDialog.getShownDialogs().count { it.isShowing && it !in previous } == 1
        }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing && it !in previous }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("dialog focus") { decor.hasWindowFocus() && has("hotspot-method-option:NORMAL") }
    }

    @Test fun systemReturnWaitsForSameViewToReattachBeforeRestoringFeedback() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.NORMAL)
        val container = android.widget.FrameLayout(activity)
        picker = A2uiHotspotMethodView(activity, select = { method, result, _ ->
            result(method, R.string.settings_hotspot_method_selected, true)
            picker.prepareSystemHandoff()
        })
        compose.runOnUiThread {
            activity.setContentView(container)
            container.addView(picker.view)
        }
        open()
        compose.onNodeWithTag("hotspot-method-option:NORMAL").performScrollTo().performClick()
        await("accepted choice has inline feedback") { has("hotspot-method-feedback:NORMAL") }
        val original = picker.view
        compose.runOnUiThread { controller.pause(); container.removeView(original) }
        assertFalse("same picker must be detached while paused", original.isAttachedToWindow)
        compose.runOnUiThread { controller.resume(); controller.windowFocusChanged(true) }
        assertFalse("activity resumes before the same picker is attached", original.isAttachedToWindow)
        assertSame("the same host and page remain", container, activity.findViewById<android.widget.FrameLayout>(android.R.id.content).getChildAt(0))
        compose.runOnUiThread { container.addView(original) }
        assertSame("the identical picker is reattached", original, picker.view)
        await("dialog restored after attach without another click") { has("hotspot-method-dialog") }
        val decor = requireNotNull(ShadowDialog.getShownDialogs().single { it.isShowing }.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await("restored option and its original feedback") {
            decor.hasWindowFocus() && has("hotspot-method-option:NORMAL") && has("hotspot-method-feedback:NORMAL")
        }
        compose.onNodeWithTag("hotspot-method-close").performClick()
        await("user closed restored dialog") { !has("hotspot-method-dialog") }
        compose.runOnUiThread { controller.pause(); controller.resume(); controller.windowFocusChanged(true) }
        await("picker is still attached after subsequent resume") { original.isAttachedToWindow && has("hotspot-method-entry") }
        assertFalse("an explicitly closed dialog must not reopen", has("hotspot-method-dialog"))
    }

    @Test fun leavingPageDuringSystemAuthorizationDoesNotReopenPicker() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.NORMAL)
        var pageCurrent = true
        picker = A2uiHotspotMethodView(activity, select = { method, result, _ ->
            result(method, R.string.settings_hotspot_method_selected, true)
            picker.prepareSystemHandoff()
        }, canRestore = { pageCurrent })
        compose.runOnUiThread { activity.setContentView(picker.view) }
        open()
        compose.onNodeWithTag("hotspot-method-option:NORMAL").performScrollTo().performClick()
        await("accepted choice has inline feedback") { has("hotspot-method-feedback:NORMAL") }
        compose.runOnUiThread { controller.pause(); pageCurrent = false; controller.resume(); controller.windowFocusChanged(true) }
        await("page remains attached after resume") { picker.view.isAttachedToWindow && has("hotspot-method-entry") }
        assertFalse("a retired page must not restore its old dialog", has("hotspot-method-dialog"))
    }

    @Test fun replayedOldSdkSelectionCannotAffectReopenedDialog() {
        val captured = AtomicReference<A2uiEventAction>()
        val productionInterceptor = AtomicReference<A2uiActionInterceptor>()
        val replayFinished = AtomicBoolean()
        picker = A2uiHotspotMethodView(activity, select = { method, result, _ ->
            selections.add(method)
            result(method, R.string.settings_hotspot_method_selected, true)
        }, processorFactory = { catalog, interceptor ->
            productionInterceptor.set(interceptor)
            val capture = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction && action.eventName == "select_hotspot_method" &&
                        captured.compareAndSet(null, action)) return null
                    return interceptor.onInterceptAction(action)
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(capture))
        })
        compose.runOnUiThread { activity.setContentView(picker.view) }
        open()
        compose.onNodeWithTag("hotspot-method-option:NORMAL").performScrollTo().performClick()
        await("old real SDK action captured") { captured.get() != null }
        assertTrue("captured action has not selected a method", selections.isEmpty())
        compose.onNodeWithTag("hotspot-method-close").performClick()
        await("old dialog removed") { !has("hotspot-method-dialog") }
        open()
        // Replay the real SDK payload at the production interceptor boundary.
        compose.runOnUiThread {
            activity.lifecycleScope.launch {
                requireNotNull(productionInterceptor.get()).onInterceptAction(requireNotNull(captured.get()))
                replayFinished.set(true)
            }
        }
        await("old action replay finished") { replayFinished.get() }
        assertTrue("old action must not run in the reopened dialog", selections.isEmpty())
        compose.onNodeWithTag("hotspot-method-option:NORMAL").performScrollTo().performClick()
        await("new SDK action reaches callback") { selections.size == 1 }
        assertEquals(listOf(HotspotAddressMethod.NORMAL), selections.toList())
    }
}
