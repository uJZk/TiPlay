package com.shilapi.xcertplay

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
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
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController

/** Tests the processor itself, not just the selected value or updater registration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class A2uiProcessorLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var controller: ActivityController<ComponentActivity>

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
    }

    @After fun cleanup() {
        compose.runOnIdle {
            try { activity.setContentView(TextView(activity)) }
            finally { controller.pause().stop().destroy() }
        }
    }

    private class Probe {
        val created = AtomicInteger()
        val sent = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()

        fun create(catalog: A2uiCatalog): Processor {
            created.incrementAndGet()
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
            return object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    sent.incrementAndGet()
                    actual.processMessage(message)
                }
                override suspend fun collectMessages() {
                    entered.incrementAndGet()
                    try { actual.collectMessages() } finally { exited.incrementAndGet() }
                }
            }
        }
    }

    private data class Surface(val view: ComposeView, val dispose: () -> Unit)
    private enum class Kind { SOURCE, MODE, BOOLEAN, FRAME_RATE }

    private fun makeSurface(kind: Kind, probe: Probe): Surface = when (kind) {
        Kind.SOURCE -> A2uiNetworkSourceView(activity, read = { BrowserConnectionDraft.Source.LOCAL },
            choose = {}, processorFactory = probe::create).let { Surface(it.view, it::dispose) }
        Kind.MODE -> A2uiCarPlayModeView(activity, read = { BrowserCarPlaySettings.Mode.WIRELESS },
            choose = {}, processorFactory = probe::create).let { Surface(it.view, it::dispose) }
        Kind.BOOLEAN -> A2uiBooleanSettingView(activity, "lifecycle-boolean", R.string.settings_browser_boot_connect,
            description = null, read = { false }, save = {}, processorFactory = probe::create)
            .let { Surface(it.view, it::dispose) }
        Kind.FRAME_RATE -> A2uiFrameRateView(activity, read = { 60 },
            choose = { _, updateLabel -> updateLabel() }, processorFactory = probe::create)
            .let { Surface(it.view, it::dispose) }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun hasRenderedControl(kind: Kind, surface: Surface): Boolean = when (kind) {
        Kind.SOURCE -> compose.onAllNodes(hasTestTag("network-source-LOCAL")).fetchSemanticsNodes().size == 1 &&
            compose.onAllNodes(hasTestTag("network-source-LAN")).fetchSemanticsNodes().size == 1
        Kind.MODE -> compose.onAllNodes(hasTestTag("carplay-mode-button")).fetchSemanticsNodes().size == 1
        Kind.BOOLEAN -> compose.onAllNodes(hasText(activity.getString(R.string.settings_browser_boot_connect)))
            .fetchSemanticsNodes().isNotEmpty()
        Kind.FRAME_RATE -> compose.onAllNodes(hasTestTag("frame-rate-choice")).fetchSemanticsNodes().size == 1
    }

    private fun awaitCondition(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun verify(kind: Kind) {
        val coldProbe = Probe()
        val cold = makeSurface(kind, coldProbe)
        val liveProbe = Probe()
        val live = makeSurface(kind, liveProbe)
        var testFailure: Throwable? = null
        try {
            // Explicitly make a terminally disposed view visible and create its root
            // composition. This exercises more than an updater that happens to be null.
            compose.runOnIdle {
                cold.dispose()
                cold.view.visibility = View.VISIBLE
                activity.setContentView(cold.view)
                cold.view.createComposition()
            }
            compose.waitForIdle()
            assertTrue(cold.view.hasComposition)
            assertEquals(0, coldProbe.created.get())
            assertEquals(0, coldProbe.sent.get())
            assertEquals(0, coldProbe.entered.get())

            // A normal visible instance is the positive control: it must create the
            // real processor, send all three messages, run its collector and render.
            compose.runOnIdle { activity.setContentView(live.view) }
            awaitCondition {
                liveProbe.created.get() == 1 && liveProbe.sent.get() == 3 &&
                    liveProbe.entered.get() == 1 && hasRenderedControl(kind, live)
            }

            // A temporary detach must stop the old collector but permit a new one.
            compose.runOnIdle { activity.setContentView(TextView(activity)) }
            awaitCondition { liveProbe.exited.get() == 1 }
            compose.runOnIdle { activity.setContentView(live.view) }
            awaitCondition {
                liveProbe.created.get() == 2 && liveProbe.sent.get() == 6 &&
                    liveProbe.entered.get() == 2 && hasRenderedControl(kind, live)
            }

            // Terminal dispose must cancel that collector and prevent a new processor
            // even if external code makes the view visible and forces composition.
            compose.runOnIdle { live.dispose() }
            awaitCondition { liveProbe.exited.get() == 2 }
            compose.runOnIdle {
                live.view.visibility = View.VISIBLE
                live.view.createComposition()
            }
            compose.waitForIdle()
            assertTrue(live.view.hasComposition)
            assertEquals(2, liveProbe.created.get())
            assertEquals(6, liveProbe.sent.get())
            assertEquals(2, liveProbe.entered.get())
            assertEquals(2, liveProbe.exited.get())
            assertFalse(hasRenderedControl(kind, live))
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            try {
                compose.runOnIdle {
                    cold.dispose()
                    live.dispose()
                    // The test deliberately recreated both disposed views' roots.
                    // Their terminal dispose methods are idempotent and therefore
                    // do not close those subsequently forced empty compositions.
                    cold.view.disposeComposition()
                    live.view.disposeComposition()
                }
            } catch (cleanupFailure: Throwable) {
                val prior = testFailure
                if (prior == null) throw cleanupFailure
                prior.addSuppressed(cleanupFailure)
            }
        }
    }

    @Test fun booleanProcessorDoesNotRestartAfterTerminalDispose() = verify(Kind.BOOLEAN)
    @Test fun networkSourceProcessorDoesNotRestartAfterTerminalDispose() = verify(Kind.SOURCE)
    @Test fun connectionModeProcessorDoesNotRestartAfterTerminalDispose() = verify(Kind.MODE)
    @Test fun frameRateProcessorDoesNotRestartAfterTerminalDispose() = verify(Kind.FRAME_RATE)
}
