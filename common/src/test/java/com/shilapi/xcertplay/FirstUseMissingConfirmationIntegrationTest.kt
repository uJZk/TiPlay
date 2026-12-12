package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Real first-use host and Compose actions; Android permissions and VPN are local fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class FirstUseMissingConfirmationIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()
    private val completed get() = app.getSharedPreferences("tiplay_first_use", 0).getBoolean("setup_completed", false)

    @Before fun setup() {
        AppLocale.save(app, AppLocale.SYSTEM)
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        BrowserCarPlaySettings.setDisabled(app, false)
        AirPlayReceiverSettings.setDisabled(app, false)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        val required = BrowserPermissionStatus.runtimeGroups(app).flatMap { it.permissions }.distinct()
        shadowOf(app).grantPermissions(*required.toTypedArray())
    }

    @After fun cleanup() {
        controller?.let { current ->
            val a = current.get()
            if (!a.isDestroyed) {
                if (a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) current.pause()
                if (a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) current.stop()
                if (a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) current.destroy()
            }
        }
    }

    private fun open(vpnMissing: Boolean = false, vpnThrows: Boolean = false, review: Boolean = false,
        factory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        continueFactory: ((A2uiCatalog, A2uiActionInterceptor) -> Processor)? = null,
        continueDispatchObserved: (() -> Unit)? = null) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java,
            Intent(app, FirstUseActivity::class.java).putExtra(FirstUseActivity.REVIEW, review)).also {
            it.get().scheduleOpenUpdateCheck = {}
            it.get().prepareVpn = {
                if (vpnThrows) throw IllegalStateException("synthetic VPN failure")
                if (vpnMissing) Intent("synthetic.VPN") else null
            }
            if (factory != null) it.get().missingConfirmationProcessorFactory = factory
            if (continueFactory != null) it.get().continueActionProcessorFactory = continueFactory
            if (continueDispatchObserved != null) it.get().continueDispatchObserved = continueDispatchObserved
        }.setup().visible()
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
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun awaitTag(tag: String) = await { count(tag) == 1 }
    private fun clickContinue() {
        val text = activity.getString(R.string.onboarding_continue)
        await { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(text).performClick()
    }
    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(all(view.getChildAt(i)))
    }
    private fun clickFinish() {
        val text = activity.getString(R.string.onboarding_finish)
        await { compose.onAllNodes(hasTestTag("onboarding-primary-action") and hasText(text)).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("onboarding-primary-action").performClick()
        await { activity.isFinishing || count("onboarding-missing-dialog") == 1 }
    }
    private fun currentDialog(): android.app.Dialog = ShadowDialog.getShownDialogs().single { it.isShowing }
    private fun dialogRoot(decor: View): ShadowViewRootImpl {
        val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
        return Shadow.extract(root)
    }
    private fun dialog(hostFocusTransition: Boolean = false) {
        awaitTag("onboarding-missing-dialog")
        awaitTag("onboarding-missing-confirm")
        awaitTag("onboarding-missing-cancel")
        await { ShadowDialog.getShownDialogs().count { it.isShowing } == 1 }
        val decor = requireNotNull(currentDialog().window).decorView
        if (hostFocusTransition) {
            // Model the real Activity -> Dialog window handoff in order. Losing
            // host focus must revoke page clicks without dismissing this dialog.
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            assertEquals("Dialog must survive host window focus loss", 1, count("onboarding-missing-dialog"))
            compose.runOnUiThread { dialogRoot(decor).callWindowFocusChanged(true) }
        } else if (!decor.hasWindowFocus()) {
            compose.runOnUiThread { dialogRoot(decor).callWindowFocusChanged(true) }
        }
        await { decor.hasWindowFocus() }
        await { !compose.onNodeWithTag("onboarding-missing-confirm").fetchSemanticsNode()
            .config.contains(SemanticsProperties.Disabled) }
        assertFalse(completed)
        assertFalse(activity.isFinishing)
    }
    private fun cancel() {
        compose.onNodeWithTag("onboarding-missing-cancel").performClick()
        await { count("onboarding-missing-dialog") == 0 }
        focusHost()
        assertFalse(completed)
        assertFalse(activity.isFinishing)
    }
    private fun confirm() = compose.onNodeWithTag("onboarding-missing-confirm").performClick()
    private fun assertCompletedOnce() {
        await { completed && activity.isFinishing }
        assertNotNull(shadowOf(activity).nextStartedActivity)
        assertNull("A confirmed choice must navigate once", shadowOf(activity).nextStartedActivity)
    }

    @Test fun ordinaryHostFocusDoesNotDismissAnOpenConfirmation() {
        AirPlayReceiverSettings.setDisabled(app, true)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue(); dialog()
        compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(true) }
        compose.waitForIdle()
        assertEquals("an unrelated host focus event must not dismiss the confirmation", 1, count("onboarding-missing-dialog"))
        dialog(); cancel()
    }

    @Test fun carPlayMissingRuntimeAllowsCancelThenExplicitConfirmation() {
        AirPlayReceiverSettings.setDisabled(app, true)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue(); dialog(); cancel()
        clickContinue(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun airPlayOnlyMissingRuntimeAllowsCancelThenExplicitConfirmation() {
        BrowserCarPlaySettings.setDisabled(app, true)
        AirPlayReceiverSettings.setDisabled(app, false)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
        open()
        clickContinue(); dialog(); cancel()
        clickContinue(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun noReceiversMissingNotificationsStillRequiresConfirmation() {
        BrowserCarPlaySettings.setDisabled(app, true)
        AirPlayReceiverSettings.setDisabled(app, true)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        open(vpnMissing = true)
        clickContinue(); dialog(); cancel()
        clickContinue(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun noReceiversAndAllPermissionsGrantedFinishesDirectly() {
        BrowserCarPlaySettings.setDisabled(app, true)
        AirPlayReceiverSettings.setDisabled(app, true)
        open(vpnMissing = true)
        clickFinish(); assertCompletedOnce()
        compose.onNodeWithTag("onboarding-missing-dialog").assertDoesNotExist()
    }

    @Test fun usbCarPlayMissingVpnFromFinishRequiresExplicitConfirmation() {
        AirPlayReceiverSettings.setDisabled(app, true)
        open(vpnMissing = true)
        clickFinish(); dialog(); cancel()
        clickFinish(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun normalHostToDialogFocusHandoffKeepsConfirmationUsable() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue()
        dialog(hostFocusTransition = true)
        assertFalse(activity.window.decorView.hasWindowFocus())
        assertTrue(requireNotNull(currentDialog().window).decorView.hasWindowFocus())
        confirm()
        assertCompletedOnce()
    }

    @Test fun vpnPreparationFailureStillRequiresConfirmation() {
        AirPlayReceiverSettings.setDisabled(app, true)
        open(vpnThrows = true)
        clickFinish(); dialog(); cancel()
        clickFinish(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun realSystemBackDismissesConfirmationWithoutCompleting() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue(); dialog()
        // Route the Android Back key through the dialog window, including the
        // normal key-down/key-up pair rather than a Compose-only focus event.
        val decor = requireNotNull(currentDialog().window).decorView
        compose.runOnUiThread {
            val downTime = android.os.SystemClock.uptimeMillis()
            decor.dispatchKeyEvent(android.view.KeyEvent(downTime, downTime, android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_BACK, 0))
            decor.dispatchKeyEvent(android.view.KeyEvent(downTime, downTime, android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_BACK, 0))
        }
        await { count("onboarding-missing-dialog") == 0 }
        focusHost()
        assertFalse(completed)
        assertFalse(activity.isFinishing)
        clickContinue(); dialog(); cancel()
    }

    @Test fun airPlayOnlyAllGrantedFinishesWithoutMissingConfirmation() {
        BrowserCarPlaySettings.setDisabled(app, true)
        AirPlayReceiverSettings.setDisabled(app, false)
        open(vpnMissing = true) // VPN is irrelevant when CarPlay is disabled.
        clickFinish()
        assertCompletedOnce()
        compose.onNodeWithTag("onboarding-missing-dialog").assertDoesNotExist()
    }

    @Test fun batteryRestrictionWithRuntimeGrantedStillRequiresConfirmation() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, false)
        open()
        clickFinish(); dialog(); cancel()
        clickFinish(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun bluetoothDisabledWithRuntimeGrantedStillRequiresConfirmation() {
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        open()
        clickFinish(); dialog(); cancel()
        clickFinish(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test fun reviewConfirmationFinishesWithoutLaunchingAnotherActivity() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open(review = true)
        clickContinue(); dialog(); confirm()
        await { completed && activity.isFinishing }
        assertNull("Review must close rather than launch the main activity", shadowOf(activity).nextStartedActivity)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "ar-rSA-ldrtl-w320dp-h480dp")
    fun arabicRtlLargeFontDialogFitsAndBothActionsWork() {
        val original = Configuration(app.resources.configuration)
        val metrics = app.resources.displayMetrics
        val originalScaledDensity = metrics.scaledDensity
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(original).apply { fontScale = 1.5f }, metrics)
        metrics.scaledDensity = metrics.density * 1.5f
        try {
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            open()
            assertEquals("ar", activity.resources.configuration.locales[0].language)
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
            assertEquals(1.5f, activity.resources.configuration.fontScale, 0.001f)
            clickContinue(); dialog()
            val decor = requireNotNull(currentDialog().window).decorView
            await { decor.width > 0 && decor.height > 0 }
            val density = activity.resources.displayMetrics.density
            assertTrue("Dialog window must model a narrow screen", decor.width / density <= 330f)
            assertTrue("Dialog window must model a short screen", decor.height / density <= 490f)
            val message = activity.getString(R.string.onboarding_missing_confirmation)
            await { compose.onAllNodes(hasText(message), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(message, useUnmergedTree = true).assertIsDisplayed()
            val body = compose.onNodeWithText(message, useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(body.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue("Localized body must wrap in the fixture", layout.lineCount > 1)
            assertFalse("Localized body must fit without overflow", layout.hasVisualOverflow)
            assertTrue("No localized line may be ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized))
            assertEquals("The complete localized message must be laid out", message.length,
                layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
            val last = layout.getBoundingBox(message.lastIndex)
            assertTrue("The final glyph must fit within the text layout",
                last.left >= 0f && last.right <= layout.size.width && last.top >= 0f && last.bottom <= layout.size.height)
            val root = compose.onNodeWithTag("onboarding-missing-dialog").fetchSemanticsNode().boundsInWindow
            val bodyBounds = body.boundsInWindow
            assertTrue("Localized body must remain inside the dialog", bodyBounds.left >= root.left &&
                bodyBounds.right <= root.right && bodyBounds.top >= root.top && bodyBounds.bottom <= root.bottom)
            for (tag in listOf("onboarding-missing-confirm", "onboarding-missing-cancel")) {
                val action = compose.onNodeWithTag(tag)
                action.assertIsDisplayed()
                action.assertIsEnabled()
                val bounds = action.fetchSemanticsNode().boundsInWindow
                assertTrue("$tag must fit completely inside the dialog", bounds.width > 0 && bounds.height > 0 &&
                    bounds.left >= root.left && bounds.right <= root.right && bounds.top >= root.top && bounds.bottom <= root.bottom)
            }
            cancel()
            clickContinue(); dialog(); confirm(); assertCompletedOnce()
        } finally {
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(original, metrics)
            metrics.scaledDensity = originalScaledDensity
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp-night")
    fun confirmationRemainsOperableInDarkConfiguration() {
        assertEquals(Configuration.UI_MODE_NIGHT_YES,
            app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue(); dialog(); cancel()
        clickContinue(); dialog(); confirm(); assertCompletedOnce()
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp-notnight")
    fun confirmationRemainsOperableInLightConfiguration() {
        assertEquals(Configuration.UI_MODE_NIGHT_NO,
            app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open()
        clickContinue(); dialog(); cancel()
    }

    private class HoldFirst {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? {
                    if (entered.complete(Unit)) return withContext(NonCancellable) {
                        release.await()
                        handler.onInterceptAction(action).also { processed.incrementAndGet() }
                    }
                    return handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }

    @Test fun duplicateConfirmationWhilePendingStartsOnlyOnce() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            await { count("onboarding-missing-confirm") == 1 &&
                compose.onNodeWithTag("onboarding-missing-confirm").fetchSemanticsNode()
                    .config.contains(SemanticsProperties.Disabled) }
            compose.onNodeWithTag("onboarding-missing-confirm").assertIsNotEnabled()
            val node = compose.onNodeWithTag("onboarding-missing-confirm").fetchSemanticsNode()
            if (node.config.contains(SemanticsActions.OnClick)) {
                compose.onNodeWithTag("onboarding-missing-confirm")
                    .performSemanticsAction(SemanticsActions.OnClick) { it() }
            } else assertFalse(node.config.contains(SemanticsActions.OnClick))
            gate.release.complete(Unit)
            assertCompletedOnce()
            await { gate.processed.get() >= 1 }
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun cancelledDialogRetiresHeldConfirmationAndNewConfirmationWorks() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            cancel()
            clickContinue(); dialog(); confirm()
            assertCompletedOnce()
            gate.release.complete(Unit)
            await { gate.processed.get() >= 2 }
            assertNull("Old confirmation must not navigate a second time", shadowOf(activity).nextStartedActivity)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun secondRealContinueClickCannotReopenCancelledConfirmation() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        val dispatches = AtomicInteger()
        open(continueFactory = gate::create, continueDispatchObserved = { dispatches.incrementAndGet() })
        try {
            clickContinue()
            await { gate.entered.isCompleted }
            assertEquals(1, dispatches.get())
            // The first real dispatch remains held in the A2UI interceptor.
            // This second real click must be rejected synchronously before a
            // second dispatchAction reaches the processor.
            clickContinue()
            assertEquals("A duplicate click must not enter the A2UI queue", 1, dispatches.get())
            gate.release.complete(Unit)
            dialog(); cancel()
            compose.onNodeWithTag("onboarding-missing-dialog").assertDoesNotExist()
            assertFalse(completed)
            clickContinue()
            await { dispatches.get() == 2 }
            dialog(); cancel()
        } finally { gate.release.complete(Unit) }
    }

    @Test fun delayedContinueCannotCrossHostFocusLossAndRegain() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(continueFactory = gate::create)
        try {
            clickContinue()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).windowFocusChanged(false) }
            await { !activity.window.decorView.hasWindowFocus() }
            focusHost()
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            compose.onNodeWithTag("onboarding-missing-dialog").assertDoesNotExist()
            assertFalse(completed)
            clickContinue(); dialog(); cancel()
        } finally { gate.release.complete(Unit) }
    }

    @Test fun delayedContinueBeforePauseCannotOpenAfterResumeButNewClickWorks() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(continueFactory = gate::create)
        try {
            clickContinue()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().resume() }
            focusHost()
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            compose.onNodeWithTag("onboarding-missing-dialog").assertDoesNotExist()
            assertFalse(completed)
            clickContinue(); dialog(); cancel()
        } finally { gate.release.complete(Unit) }
    }

    @Test fun permissionChangeBeforeHeldConfirmationIsRecheckedAtDelivery() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            // No pause/resume: the confirmation handler must compare live state.
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            assertFalse("An obsolete confirmation must not finish setup", completed)
            assertFalse(activity.isFinishing)
            val summary = ReflectionHelpers.getField<A2uiPermissionSummaryView>(activity, "permissionStatus")
            await { summary.text == activity.getString(R.string.onboarding_permissions_ready) }
            val continueHost = activity.window.decorView.findViewWithTag<View>("onboarding_continue_action")
            assertEquals("Updated permissions must be reflected on the checklist", View.GONE, continueHost.visibility)
        } finally { gate.release.complete(Unit) }
    }

    @Test fun changedPermissionRetiresHeldConfirmationEvenIfPermissionLaterRevoked() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            compose.runOnUiThread { requireNotNull(controller).pause().resume() }
            focusHost()
            await { count("onboarding-missing-dialog") == 0 }
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            compose.runOnUiThread { requireNotNull(controller).pause().resume() }
            focusHost()
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            assertFalse(completed)
            assertFalse(activity.isFinishing)
            clickContinue(); dialog(); confirm(); assertCompletedOnce()
        } finally { gate.release.complete(Unit) }
    }

    @Test fun dialogWindowFocusLossRetiresPendingConfirmation() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            val decor = requireNotNull(currentDialog().window).decorView
            val root = dialogRoot(decor)
            compose.runOnUiThread { root.callWindowFocusChanged(false) }
            await { count("onboarding-missing-dialog") == 0 }
            // Deliver the regain event to the original root, retained before
            // detach; the retired session must not be resurrected.
            compose.runOnUiThread { root.callWindowFocusChanged(true) }
            focusHost()
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            assertFalse(completed)
            assertFalse(activity.isFinishing)
            clickContinue(); dialog(); cancel()
        } finally { gate.release.complete(Unit) }
    }

    @Test fun pausedPageRetiresHeldConfirmationEvenAfterResume() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val gate = HoldFirst()
        open(factory = gate::create)
        try {
            clickContinue(); dialog(); confirm()
            await { gate.entered.isCompleted }
            compose.runOnUiThread { requireNotNull(controller).pause().resume() }
            focusHost()
            await { count("onboarding-missing-dialog") == 0 }
            gate.release.complete(Unit)
            await { gate.processed.get() >= 1 }
            assertFalse(completed)
            assertFalse(activity.isFinishing)
            clickContinue(); dialog(); confirm(); assertCompletedOnce()
        } finally { gate.release.complete(Unit) }
    }
}
