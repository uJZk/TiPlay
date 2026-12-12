package com.shilapi.xcertplay

import android.app.Activity
import android.app.Dialog
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadow.api.Shadow
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Real saved-result semantics for cross-host tests; no diagnostic contents are read. */
internal class DiagnosticSavedComposeProbe(private val compose: ComposeTestRule) {
    fun startHost(): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        controller.get().setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        compose.runOnUiThread {
            controller.get().setContentView(FrameLayout(controller.get()))
            controller.windowFocusChanged(true)
        }
        return controller
    }

    private fun inDialog(dialog: Dialog) = SemanticsMatcher("belongs to the selected dialog window") { node ->
        val decor = dialog.window?.decorView
        var current = node.root as? View
        var found = false
        while (current != null) {
            if (current === decor) { found = true; break }
            current = current.parent as? View
        }
        found
    }

    private fun count(dialog: Dialog, tag: String) = compose.onAllNodes(
        hasTestTag(tag) and inDialog(dialog), useUnmergedTree = true,
    ).fetchSemanticsNodes().size

    fun await(condition: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    fun savedDialog(): Dialog {
        await { ShadowDialog.getShownDialogs().any { it is ComponentDialog && it.isShowing } }
        val dialog = ShadowDialog.getShownDialogs().last { it is ComponentDialog && it.isShowing }
        focus(dialog)
        await { dialog.isShowing && count(dialog, "diagnostic-result-dialog") == 1 }
        return dialog
    }

    fun focus(dialog: Dialog) {
        val decor = requireNotNull(dialog.window).decorView
        compose.runOnUiThread {
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { dialog.isShowing && decor.hasWindowFocus() }
    }

    fun assertText(dialog: Dialog, value: String) {
        val matcher = hasText(value) and inDialog(dialog)
        await { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(matcher, useUnmergedTree = true).assertExists()
    }

    fun click(dialog: Dialog, action: String) {
        focus(dialog)
        val tag = "diagnostic-result-$action"
        await { count(dialog, tag) == 1 }
        compose.onNode(hasTestTag(tag) and inDialog(dialog), useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed().performClick()
        if (action == "close") await { !dialog.isShowing }
    }

    fun dismiss(dialog: Dialog) { compose.runOnUiThread { dialog.dismiss() } }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticOutcomeRecoveryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val probe by lazy { DiagnosticSavedComposeProbe(compose) }
    private val outcomeProbe by lazy { DiagnosticOutcomeComposeProbe(compose) }
    private lateinit var previousMode: CarPlayRunMode
    @Before fun usePhoneMode() {
        val app = RuntimeEnvironment.getApplication()
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
    }
    private fun buttons(view: View): List<Button> = if (view is Button) listOf(view)
        else if (view is ViewGroup) (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) } else emptyList()
    private fun texts(view: View): List<String> = (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
        (if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList())
    private fun awaitWorker() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (DiagnosticLogActions.busy && System.nanoTime() < deadline) Thread.yield()
        assertFalse("worker must finish", DiagnosticLogActions.busy)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun clearUnacknowledgedResultFromFailedTest() {
        try {
            // A failed assertion must not leave the singleton result blocking later tests.
            // Acknowledgement still follows the same user-visible close path as production.
            awaitWorker()
            val controller = probe.startHost()
            val host = controller.get()
            try {
                if (DiagnosticLogActions.presentPending(host)) {
                    shadowOf(Looper.getMainLooper()).idle()
                    // Successful no-report outcomes are delivered and acknowledged by a toast.
                    if (DiagnosticLogActions.presentPending(host)) {
                        shadowOf(Looper.getMainLooper()).idle()
                        val dialog = requireNotNull(ShadowDialog.getShownDialogs().lastOrNull { it.isShowing })
                        assertTrue("pending result must be visible for cleanup", dialog.isShowing)
                        if (dialog is ComponentDialog) {
                            outcomeProbe.await { outcomeProbe.hasTag(dialog, "diagnostic-error-dialog") || outcomeProbe.hasTag(dialog, "diagnostic-result-dialog") }
                            if (outcomeProbe.hasTag(dialog, "diagnostic-error-dialog")) outcomeProbe.close(dialog)
                            else probe.click(dialog, "close")
                        } else buttons(requireNotNull(dialog.window).decorView).single { it.tag == R.string.close }.performClick()
                        assertFalse("pending result must be acknowledged", DiagnosticLogActions.presentPending(host))
                    }
                }
            } finally {
                DiagnosticLogActions.hostPaused(host)
                controller.pause().stop().destroy()
            }
        } finally {
            if (::previousMode.isInitialized) {
                AirPlayPersistence.saveRunMode(RuntimeEnvironment.getApplication(), previousMode)
            }
        }
    }

    @Test(timeout = 10_000) fun recreatedHostOffersSavedShareWithoutAutomaticallyOpeningChooser() {
        val firstController = probe.startHost()
        val first = firstController.get()
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/report.zip"), mimeType = "application/zip")
        val anotherStarted = AtomicBoolean()
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP_SHARE) { _, _, checkpoint ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                checkpoint(saved)
                throw CancellationException("synthetic cancellation after save")
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
            secondController = probe.startHost()
            val second = secondController.get()
            DiagnosticLogActions.hostResumed(second)
            release.countDown()
            awaitWorker()
            val dialog = probe.savedDialog()
            assertTrue(dialog.isShowing)
            probe.assertText(dialog, second.getString(R.string.settings_report_saved_cancelled))
            probe.assertText(dialog, saved.uri.toString())
            assertNull("a recreated host must not auto-launch share", shadowOf(second).nextStartedActivity)
            DiagnosticLogActions.performForTest(second, DiagnosticLogAction.STOP, execute = { _, _ -> anotherStarted.set(true); null })
            assertFalse("pending result cannot be overwritten", anotherStarted.get())
            probe.click(dialog, "share")
            probe.await { shadowOf(second).peekNextStartedActivity() != null }
            assertEquals(Intent.ACTION_CHOOSER, shadowOf(second).nextStartedActivity.action)
            probe.click(dialog, "close")
            assertFalse(dialog.isShowing)
        } finally {
            release.countDown()
            awaitWorker()
            secondController?.let {
                DiagnosticLogActions.hostPaused(it.get())
                if (!it.get().isDestroyed) it.pause().stop().destroy()
            }
            if (!first.isDestroyed) firstController.pause().stop().destroy()
        }
    }

    @Test(timeout = 10_000) fun failedStagingCleanupAfterSaveRetainsTheSameUriAcrossHosts() {
        val firstController = probe.startHost()
        val first = firstController.get()
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/saved.zip"), mimeType = "application/zip")
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP_EXPORT) { _, _, checkpoint ->
                checkpoint(saved)
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                throw DiagnosticCleanupAfterExportFailed(saved, java.io.IOException("synthetic staging cleanup failure"))
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
            secondController = probe.startHost()
            val second = secondController.get()
            DiagnosticLogActions.hostResumed(second)
            release.countDown()
            awaitWorker()
            val dialog = probe.savedDialog()
            probe.assertText(dialog, saved.uri.toString())
            probe.assertText(dialog, second.getString(R.string.settings_report_cleanup_failed))
            assertNull(shadowOf(second).nextStartedActivity)
            probe.click(dialog, "close")
        } finally {
            release.countDown()
            awaitWorker()
            secondController?.let {
                DiagnosticLogActions.hostPaused(it.get())
                if (!it.get().isDestroyed) it.pause().stop().destroy()
            }
            if (!first.isDestroyed) firstController.pause().stop().destroy()
        }
    }

    @Test(timeout = 10_000) fun dismissedResultReappearsAfterRotationUntilExplicitAcknowledgement() {
        val firstController = probe.startHost()
        val first = firstController.get()
        var secondController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/persisted.zip"), mimeType = "application/zip")
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP_EXPORT) { _, _, checkpoint ->
                checkpoint(saved)
                saved
            }
            awaitWorker()
            val before = probe.savedDialog()
            probe.assertText(before, saved.uri.toString())
            // System dismissal/recreation must release the presentation lease, not acknowledge it.
            probe.dismiss(before)
            DiagnosticLogActions.hostPaused(first)
            firstController.pause().stop().destroy()
            secondController = probe.startHost()
            val second = secondController.get()
            DiagnosticLogActions.hostResumed(second)
            shadowOf(Looper.getMainLooper()).idle()
            val after = probe.savedDialog()
            assertTrue(after.isShowing)
            probe.assertText(after, saved.uri.toString())
            assertNull(shadowOf(second).nextStartedActivity)
            probe.click(after, "close")
        } finally {
            awaitWorker()
            secondController?.let {
                DiagnosticLogActions.hostPaused(it.get())
                if (!it.get().isDestroyed) it.pause().stop().destroy()
            }
            if (!first.isDestroyed) firstController.pause().stop().destroy()
        }
    }


    @Test(timeout = 10_000) fun cancellationAfterSaveNeverAutoSharesEvenOnOriginalHost() {
        val controller = probe.startHost()
        val activity = controller.get()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/cancelled.zip"), mimeType = "application/zip")
        var cancelled = false
        val callback: (Result<DiagnosticExportStore.SavedReport?>) -> Unit = {
            cancelled = it.exceptionOrNull() is CancellationException
        }
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_SHARE, sharePrepared = callback) { _, _, checkpoint ->
                checkpoint(saved)
                throw CancellationException("synthetic cancellation")
            }
            awaitWorker()
            val dialog = probe.savedDialog()
            assertTrue(cancelled)
            probe.assertText(dialog, saved.uri.toString())
            assertNull("cancelled operation must not auto-share", shadowOf(activity).nextStartedActivity)
            probe.click(dialog, "share")
            probe.await { shadowOf(activity).peekNextStartedActivity() != null }
            assertEquals(Intent.ACTION_CHOOSER, shadowOf(activity).nextStartedActivity.action)
            probe.click(dialog, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }


    @Test(timeout = 10_000) fun activeOriginStillStartsShareOnceAfterSuccessfulSave() {
        val controller = probe.startHost()
        val activity = controller.get()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/live.zip"), mimeType = "application/zip")
        var delivered = false
        val callback: (Result<DiagnosticExportStore.SavedReport?>) -> Unit = { delivered = it.getOrNull() == saved }
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_SHARE, sharePrepared = callback) { _, _, checkpoint ->
                checkpoint(saved)
                saved
            }
            awaitWorker()
            assertTrue(delivered)
            assertEquals(Intent.ACTION_CHOOSER, shadowOf(activity).nextStartedActivity.action)
            val dialog = probe.savedDialog()
            assertTrue(dialog.isShowing)
            probe.click(dialog, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10_000) fun noReportBackReleasesAndCloseAcknowledgesTheSameOutcome() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            DiagnosticLogActions.hostResumed(activity)
            assertTrue(DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_EXPORT) { _, _, _ ->
                throw CancellationException("synthetic cancellation")
            })
            awaitWorker()
            val first = outcomeProbe.dialog()
            outcomeProbe.assertMessage(first, activity.getString(R.string.settings_report_cancelled))
            assertFalse("An unacknowledged outcome blocks new work", DiagnosticLogActions.runWhenIdle {})
            compose.runOnUiThread { first.onBackPressedDispatcher.onBackPressed() }
            outcomeProbe.await { !first.isShowing }
            assertTrue("Back releases the presentation but must not acknowledge it", DiagnosticLogActions.presentPending(activity))
            val restored = outcomeProbe.dialog()
            assertNotSame(first, restored)
            outcomeProbe.assertMessage(restored, activity.getString(R.string.settings_report_cancelled))
            outcomeProbe.close(restored)
            assertFalse("Explicit close acknowledges the outcome", DiagnosticLogActions.presentPending(activity))
            assertTrue(DiagnosticLogActions.runWhenIdle {})
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10_000) fun cancellationBeforeSaveIsVisibleAndDoesNotClaimSuccess() {
        val controller = probe.startHost()
        val activity = controller.get()
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_EXPORT) { _, _, _ ->
                throw CancellationException("synthetic cancellation")
            }
            awaitWorker()
            val dialog = outcomeProbe.dialog()
            assertTrue(dialog.isShowing)
            outcomeProbe.assertMessage(dialog, activity.getString(R.string.settings_report_cancelled))
            assertNull(shadowOf(activity).nextStartedActivity)
            outcomeProbe.close(dialog)
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }


    @Test(timeout = 10_000) fun fatalErrorIsRethrownAfterPublishingSavedCheckpointAndReleasingBusy() {
        val controller = probe.startHost()
        val activity = controller.get()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/error.zip"), mimeType = "application/zip")
        val error = AssertionError("synthetic fatal error")
        val caught = AtomicReference<Throwable>()
        val uncaught = CountDownLatch(1)
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_EXPORT,
                uncaught = Thread.UncaughtExceptionHandler { _, failure -> caught.set(failure); uncaught.countDown() },
            ) { _, _, checkpoint -> checkpoint(saved); throw error }
            assertTrue(uncaught.await(3, TimeUnit.SECONDS))
            assertSame(error, caught.get())
            awaitWorker()
            val dialog = probe.savedDialog()
            probe.assertText(dialog, saved.uri.toString())
            probe.assertText(dialog, activity.getString(R.string.settings_report_saved_incomplete))
            assertFalse(DiagnosticLogActions.busy)
            probe.click(dialog, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test(timeout = 10_000) fun interruptionRetainsSavedReportAndNeverStartsShareAutomatically() {
        val controller = probe.startHost()
        val activity = controller.get()
        val worker = AtomicReference<Thread>()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/interrupted.zip"), mimeType = "application/zip")
        try {
            DiagnosticLogActions.hostResumed(activity)
            DiagnosticLogActions.performTrackedForTest(activity, DiagnosticLogAction.STOP_SHARE) { _, _, checkpoint ->
                worker.set(Thread.currentThread())
                checkpoint(saved)
                throw InterruptedException("synthetic interruption")
            }
            awaitWorker()
            worker.get().join(2_000)
            assertTrue(worker.get().isInterrupted)
            val dialog = probe.savedDialog()
            probe.assertText(dialog, saved.uri.toString())
            probe.assertText(dialog, activity.getString(R.string.settings_report_saved_cancelled))
            assertNull(shadowOf(activity).nextStartedActivity)
            probe.click(dialog, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(activity)
            controller.pause().stop().destroy()
        }
    }


    @Test(timeout = 10_000) fun simultaneousResumedHostDoesNotStealVisibleOutcome() {
        val firstController = probe.startHost()
        val secondController = probe.startHost()
        val first = firstController.get()
        val second = secondController.get()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/multiwindow.zip"), mimeType = "application/zip")
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP_EXPORT) { _, _, checkpoint ->
                checkpoint(saved); saved
            }
            awaitWorker()
            val original = probe.savedDialog()
            assertTrue(original.isShowing)
            DiagnosticLogActions.hostResumed(second)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame("a second resumed host must not steal a visible result", original, probe.savedDialog())
            assertTrue(original.isShowing)
            assertTrue(DiagnosticLogActions.presentPending(second))
            shadowOf(Looper.getMainLooper()).idle()
            val moved = probe.savedDialog()
            assertNotSame(original, moved)
            probe.assertText(moved, saved.uri.toString())
            probe.click(moved, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(first)
            DiagnosticLogActions.hostPaused(second)
            firstController.pause().stop().destroy()
            secondController.pause().stop().destroy()
        }
    }


    @Test(timeout = 10_000) fun pausedPresenterHandsPendingResultToAnAlreadyResumedWindow() {
        val firstController = probe.startHost()
        val secondController = probe.startHost()
        val first = firstController.get()
        val second = secondController.get()
        val saved = DiagnosticExportStore.SavedReport(Uri.parse("content://test/other-window.zip"), mimeType = "application/zip")
        try {
            DiagnosticLogActions.hostResumed(first)
            DiagnosticLogActions.performTrackedForTest(first, DiagnosticLogAction.STOP_EXPORT) { _, _, checkpoint ->
                checkpoint(saved); saved
            }
            awaitWorker()
            val original = probe.savedDialog()
            assertTrue(original.isShowing)
            DiagnosticLogActions.hostResumed(second) // Both windows are already resumed.
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(original, probe.savedDialog())
            DiagnosticLogActions.hostPaused(first)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("paused window must release its result dialog", original.isShowing)
            val moved = probe.savedDialog()
            assertNotSame(original, moved)
            assertTrue(moved.isShowing)
            probe.assertText(moved, saved.uri.toString())
            assertNull(shadowOf(second).nextStartedActivity)
            probe.click(moved, "close")
        } finally {
            awaitWorker()
            DiagnosticLogActions.hostPaused(first)
            DiagnosticLogActions.hostPaused(second)
            firstController.pause().stop().destroy()
            secondController.pause().stop().destroy()
        }
    }

}
