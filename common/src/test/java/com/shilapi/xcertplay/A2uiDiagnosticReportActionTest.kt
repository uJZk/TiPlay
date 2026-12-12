package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiClientToServerMessage
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class A2uiDiagnosticReportActionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: Activity
    private lateinit var surface: A2uiDiagnosticReportActionView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outbound = CopyOnWriteArrayList<A2uiClientToServerMessage>()
    private var busy = false
    private var invoked = 0
    private val label get() = activity.getString(R.string.settings_view_logs)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
    }
    @After fun cleanup() {
        if (::surface.isInitialized) compose.runOnIdle { surface.dispose() }
        compose.runOnIdle { activity.setContentView(TextView(activity)); activity.finish(); controller.pause().stop().destroy() }
        scope.cancel()
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun awaitButton() = await { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
    private fun create(factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null) {
        surface = if (factory == null) A2uiDiagnosticReportActionView(activity, { busy }, { invoked++ })
        else A2uiDiagnosticReportActionView(activity, { busy }, { invoked++ }, processorFactory = factory)
        compose.runOnIdle { activity.setContentView(surface.view) }
        awaitButton()
    }
    private fun delayedFactory(captured: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>,
        processed: AtomicInteger): (A2uiCatalog, A2uiActionInterceptor) -> Processor = { catalog, handler ->
        val delay = object : A2uiActionInterceptor {
            override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                captured.complete(Unit)
                return withContext(NonCancellable) {
                    release.await()
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
        }
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delay)).also { processor ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) { processor.outboundEvents.collect { outbound.add(it) } }
        }
    }

    @Test fun materialButtonReportsAccessibleRoleAndRejectsBusyAction() {
        create()
        val node = compose.onNodeWithText(label).fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        compose.onNodeWithText(label).assertIsEnabled().performClick()
        await { invoked == 1 }
        compose.runOnIdle { busy = true; surface.setBusy(true) }
        awaitButton()
        compose.onNodeWithText(label).assertIsNotEnabled()
        assertEquals(1, invoked)
        compose.runOnIdle { busy = false; surface.setBusy(false) }
        awaitButton()
        compose.onNodeWithText(label).assertIsEnabled().performClick()
        await { invoked == 2 }
    }

    @Test fun delayedActionCannotCrossBusyCycleAndNewActionStillWorks() {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        create(delayedFactory(captured, release, processed))
        try {
            compose.onNodeWithText(label).performClick()
            await { captured.isCompleted }
            compose.runOnIdle { busy = true; surface.setBusy(true); busy = false; surface.setBusy(false) }
            awaitButton()
            release.complete(Unit)
            await { processed.get() == 1 }
            assertEquals(0, invoked)
            compose.onNodeWithText(label).performClick()
            await { processed.get() == 2 && invoked == 1 }
            assertTrue(outbound.isEmpty())
        } finally { release.complete(Unit) }
    }

    private fun assertDelayedActionCannotCrossVisibilityCycle(hideAncestor: Boolean) {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val factory = delayedFactory(captured, release, processed)
        val page = BrowserAdvancedPage(activity, changed = {}, returnToMain = {}, showLogs = { invoked++ },
            reportFactory = { host, busyState, action ->
                A2uiDiagnosticReportActionView(host, busyState, action, processorFactory = factory).also { surface = it }
            })
        val ancestor = FrameLayout(activity)
        compose.runOnIdle {
            if (hideAncestor) { ancestor.addView(page.view); activity.setContentView(ancestor) }
            else activity.setContentView(page.view)
        }
        awaitButton()
        try {
            compose.onNodeWithText(label).performClick()
            await { captured.isCompleted }
            compose.runOnIdle {
                val target = if (hideAncestor) ancestor else page.view
                target.visibility = View.GONE
                target.visibility = View.VISIBLE
            }
            awaitButton()
            release.complete(Unit)
            await { processed.get() == 1 }
            assertEquals(0, invoked)
            compose.onNodeWithText(label).performClick()
            await { processed.get() == 2 && invoked == 1 }
            assertTrue(outbound.isEmpty())
        } finally { release.complete(Unit) }
    }

    @Test fun delayedActionCannotCrossHiddenPageThenReshown() =
        assertDelayedActionCannotCrossVisibilityCycle(hideAncestor = false)

    @Test fun delayedActionCannotCrossHiddenAncestorThenReshown() =
        assertDelayedActionCannotCrossVisibilityCycle(hideAncestor = true)

    @Test fun delayedActionCannotCrossPageDetachment() {
        val captured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        create(delayedFactory(captured, release, processed))
        try {
            compose.onNodeWithText(label).performClick()
            await { captured.isCompleted }
            compose.runOnIdle { activity.setContentView(TextView(activity)) }
            release.complete(Unit)
            await { processed.get() == 1 }
            assertEquals(0, invoked)
            assertTrue(outbound.isEmpty())
        } finally { release.complete(Unit) }
    }
}
