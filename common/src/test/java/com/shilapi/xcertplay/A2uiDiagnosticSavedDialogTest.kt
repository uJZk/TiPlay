package com.shilapi.xcertplay

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.FrameLayout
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
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Uses synthetic reports and window focus; no real diagnostic contents are read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiDiagnosticSavedDialogTest {
    class Host : ComponentActivity() {
        var rejectLaunch = false
        override fun startActivity(intent: Intent) {
            if (rejectLaunch) throw ActivityNotFoundException()
            super.startActivity(intent)
        }
    }
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var previousMode: CarPlayRunMode
    private lateinit var controller: ActivityController<Host>
    private val activity get() = controller.get()
    private val dialogs = mutableListOf<Dialog>()
    private val acknowledged = AtomicInteger()
    private val dismissed = AtomicInteger()
    private val syntheticUri = Uri.parse("content://fixture.invalid/report")
    private val path get() = File(Environment.getExternalStorageDirectory(), "Download/SyntheticFixture/report.txt").path
    private fun report(savedPath: String? = path) = DiagnosticExportStore.SavedReport(syntheticUri, savedPath = savedPath, mimeType = "text/plain")

    @Before fun setup() {
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        controller = Robolectric.buildActivity(Host::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        compose.runOnUiThread { activity.setContentView(FrameLayout(activity)); controller.windowFocusChanged(true) }
        await { activity.window.decorView.hasWindowFocus() }
    }
    @After fun cleanup() {
        try {
            compose.runOnUiThread {
                dialogs.asReversed().forEach { if (it.isShowing) it.dismiss() }
                if (!activity.isDestroyed) {
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) controller.destroy()
                }
            }
        } finally { AirPlayPersistence.saveRunMode(app, previousMode) }
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun await(condition: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun show(
        saved: DiagnosticExportStore.SavedReport = report(), offerShare: Boolean = true,
        factory: ((androidx.a2ui.compose.ui.A2uiCatalog, A2uiActionInterceptor) -> androidx.a2ui.model.processor.A2uiMessageProcessor)? = null,
    ): Dialog {
        lateinit var created: Dialog
        compose.runOnUiThread {
            val make = factory ?: { catalog, interceptor -> A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor)) }
            created = BrowserDiagnosticResultUi.saved(activity, saved, offerShare = offerShare,
                onAcknowledged = { acknowledged.incrementAndGet() }, onDismissed = { dismissed.incrementAndGet() }, processorFactory = make)
            dialogs += created
        }
        val decor = requireNotNull(created.window).decorView
        compose.runOnUiThread {
            controller.windowFocusChanged(false)
            val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
        }
        await { created.isShowing && decor.hasWindowFocus() && count("diagnostic-result-dialog") == 1 }
        return created
    }
    private fun click(tag: String) {
        await { count(tag) == 1 }
        compose.onNodeWithTag(tag, useUnmergedTree = true).performScrollTo().performClick()
    }
    private fun feedbackBelow(action: String) {
        val button = "diagnostic-result-$action"
        val feedback = "$button-feedback"
        await { count(feedback) == 1 }
        compose.onNodeWithTag(feedback, useUnmergedTree = true).performScrollTo()
        val a = compose.onNodeWithTag(button, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val b = compose.onNodeWithTag(feedback, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        assertTrue("feedback must follow the action", b.top >= a.bottom - 1f)
    }

    @Test fun copyUsesSdkKeepsDataLocalAndCloseAcknowledges() {
        val event = AtomicReference<A2uiEventAction>()
        val dialog = show(factory = { catalog, handler ->
            val observer = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction) event.set(action)
                    return handler.onInterceptAction(action)
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(observer))
        })
        click("diagnostic-result-copy")
        feedbackBelow("copy")
        assertTrue(activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString() == path)
        assertNotNull(event.get())
        assertFalse(event.get().context.toString().contains(path))
        assertFalse(event.get().context.toString().contains(syntheticUri.toString()))
        assertEquals(0, acknowledged.get())
        assertTrue(dialog.isShowing)
        click("diagnostic-result-close")
        await { !dialog.isShowing && acknowledged.get() == 1 && dismissed.get() == 1 }
    }

    @Test fun folderFailureAndShareFailureStayUnderTheirButtonsAndCanRetry() {
        val dialog = show(report(File(activity.filesDir, "private-report.txt").path))
        click("diagnostic-result-folder")
        feedbackBelow("folder")
        assertTrue(dialog.isShowing)
        assertEquals(0, acknowledged.get())
        compose.runOnUiThread { activity.rejectLaunch = true }
        click("diagnostic-result-share")
        feedbackBelow("share")
        assertTrue(dialog.isShowing)
        assertEquals(0, acknowledged.get())
        compose.runOnUiThread { activity.rejectLaunch = false }
        click("diagnostic-result-share")
        await { shadowOf(activity).peekNextStartedActivity() != null }
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertTrue(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) == syntheticUri)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, acknowledged.get())
    }

    @Test fun folderSuccessAcknowledgesAndSystemDismissDoesNot() {
        val original = show()
        assertNull(shadowOf(activity).nextStartedActivity)
        compose.runOnUiThread { original.dismiss() }
        await { dismissed.get() == 1 }
        assertEquals(0, acknowledged.get())
        val next = show()
        click("diagnostic-result-folder")
        await { !next.isShowing && acknowledged.get() == 1 && dismissed.get() == 2 }
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, opened.type)
        assertTrue(DocumentsContract.getDocumentId(opened.data!!) == "primary:Download/SyntheticFixture")
    }

    @Test fun actionDelayedPastDismissCannotCopyOrAcknowledge() {
        val gate = CompletableDeferred<Unit>()
        val captured = AtomicInteger()
        val delivered = AtomicInteger()
        val dialog = show(factory = { catalog, handler ->
            val hold = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (action is A2uiEventAction) withContext(NonCancellable) {
                        captured.incrementAndGet()
                        gate.await()
                        handler.onInterceptAction(action)
                        delivered.incrementAndGet()
                    }
                    return null
                }
            }
            A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(hold))
        })
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        compose.runOnUiThread { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("fixture", "before")) }
        click("diagnostic-result-copy")
        await { captured.get() == 1 }
        compose.runOnUiThread { dialog.dismiss() }
        gate.complete(Unit)
        await { delivered.get() == 1 }
        assertTrue(clipboard.primaryClip!!.getItemAt(0).text.toString() == "before")
        assertEquals(0, acknowledged.get())
        assertEquals(1, dismissed.get())
    }

    @Test fun longPathAndActionsRemainReachableAndCopiedUnchanged() {
        val longPath = "/synthetic/\n" + "segment/\n".repeat(80) + "report.txt"
        val dialog = show(report(longPath))
        await { count("diagnostic-result-path") == 1 }
        compose.onNodeWithTag("diagnostic-result-path", useUnmergedTree = true).performScrollTo()
        click("diagnostic-result-copy")
        feedbackBelow("copy")
        assertTrue(activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString() == longPath)
        assertTrue(dialog.isShowing)
        click("diagnostic-result-close")
        await { !dialog.isShowing && acknowledged.get() == 1 }
    }
}
