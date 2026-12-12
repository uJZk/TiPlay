package com.shilapi.xcertplay

import android.Manifest
import android.os.Looper
import android.view.View
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseContinueTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val completed get() = context.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false)

    @Before fun setup() {
        AppLocale.save(context, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            context.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(context, BrowserCarPlaySettings.Mode.USB)
        val permissions = BrowserPermissionStatus.runtimeGroups(context).flatMap { it.permissions }.distinct()
        shadowOf(context).grantPermissions(*permissions.toTypedArray())
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @After fun cleanup() { controller?.pause()?.stop()?.destroy() }

    private fun open(factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            if (factory != null) it.get().continueActionProcessorFactory = factory
        }.setup()
        focusHost()
    }

    private fun focusHost() {
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun dialogVisible() =
        compose.onAllNodes(hasTestTag("onboarding-missing-dialog")).fetchSemanticsNodes().size == 1

    private fun awaitDialog() {
        await { dialogVisible() }
        await { ShadowDialog.getShownDialogs().any { it.isShowing } }
        val dialog = ShadowDialog.getShownDialogs().last { it.isShowing }
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            if (!decor.hasWindowFocus()) {
                val root = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
        }
        await { decor.hasWindowFocus() }
    }

    private fun confirmDialog() {
        awaitDialog()
        await {
            val nodes = compose.onAllNodes(hasTestTag("onboarding-missing-confirm")).fetchSemanticsNodes()
            nodes.size == 1 && !nodes.single().config.contains(SemanticsProperties.Disabled)
        }
        compose.onNodeWithTag("onboarding-missing-confirm").performClick()
    }

    private fun cancelDialog() {
        awaitDialog()
        compose.onNodeWithTag("onboarding-missing-cancel").performClick()
        await { !dialogVisible() }
        focusHost()
    }

    private fun clickContinue() {
        val label = activity.getString(R.string.onboarding_continue)
        await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(label).performClick()
    }

    @Test fun materialActionShowsConfirmationAndContinuesOnlyAfterApproval() {
        open()
        val label = activity.getString(R.string.onboarding_continue)
        await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        val node = compose.onNodeWithText(label).fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        clickContinue()
        awaitDialog()
        assertFalse(completed)
        cancelDialog()
        assertFalse(activity.isFinishing)
        assertFalse(completed)
        clickContinue()
        awaitDialog()
        confirmDialog()
        await { completed && activity.isFinishing }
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

    @Test fun delayedClickCannotContinueAfterMissingPermissionIsGranted() {
        val delayed = DelayedAction()
        open(delayed::create)
        try {
            clickContinue()
            await { delayed.entered.isCompleted }
            shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
            requireNotNull(controller).pause().resume()
            focusHost()
            val surface = activity.window.decorView.findViewWithTag<View>("onboarding_continue_action")
            assertEquals(View.GONE, surface.visibility)
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertFalse(activity.isFinishing)
            assertFalse(completed)
            assertFalse(dialogVisible())
        } finally { delayed.release.complete(Unit) }
    }

    @Test fun delayedClickCannotCrossHiddenAndReshownPermissionStateButNewClickWorks() {
        val delayed = DelayedAction()
        open(delayed::create)
        try {
            clickContinue()
            await { delayed.entered.isCompleted }
            shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
            requireNotNull(controller).pause().resume()
            focusHost()
            val surface = activity.window.decorView.findViewWithTag<View>("onboarding_continue_action")
            assertEquals(View.GONE, surface.visibility)
            shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
            requireNotNull(controller).pause().resume()
            focusHost()
            assertEquals(View.VISIBLE, surface.visibility)
            val label = activity.getString(R.string.onboarding_continue)
            await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertFalse(activity.isFinishing)
            assertFalse(completed)
            assertFalse(dialogVisible())
            clickContinue()
            await { delayed.processed.get() == 2 && dialogVisible() }
            cancelDialog()
            assertFalse(completed)
        } finally { delayed.release.complete(Unit) }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h480dp")
    fun chineseContinueHasAccessibleButtonAndRetainsConfirmation() {
        open()
        assertEquals("暂时继续", activity.getString(R.string.onboarding_continue))
        val label = activity.getString(R.string.onboarding_continue)
        await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        assertEquals(Role.Button, compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsProperties.Role])
        clickContinue()
        awaitDialog()
        cancelDialog()
        assertFalse(completed)
    }

    @Test fun delayedClickCannotContinueAfterActivityIsDestroyed() {
        val delayed = DelayedAction()
        open(delayed::create)
        try {
            clickContinue()
            await { delayed.entered.isCompleted }
            requireNotNull(controller).pause().stop().destroy()
            controller = null
            open()
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertFalse(completed)
            assertFalse(activity.isFinishing)
            assertFalse(dialogVisible())
            clickContinue()
            awaitDialog()
            cancelDialog()
            assertFalse(completed)
        } finally { delayed.release.complete(Unit) }
    }
}
