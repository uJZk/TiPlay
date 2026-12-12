package com.shilapi.xcertplay

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.snapshots.Snapshot
import com.shilapi.xcertplay.host.R
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

/** Real SDK lifetime checks; holds its processor strongly even after the dialog goes away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class A2uiIphonePickerLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun exercise(dispose: Boolean) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val ended = AtomicBoolean(false)
        class CollectorObservation {
            val started = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)
            val ended = AtomicBoolean(false)
        }
        val processorCount = AtomicInteger()
        val latestProcessor = AtomicReference<Processor?>()
        val latestCollector = AtomicReference<CollectorObservation?>()
        lateinit var actual: Processor
        lateinit var catalog: A2uiCatalog
        lateinit var capturedInterceptor: A2uiActionInterceptor
        val hostMarker = Any()
        val cancelCount = AtomicInteger()
        val optionId = UUID.randomUUID().toString()
        val selectedCallback: (String) -> Unit = { hostMarker.hashCode() }
        val settingsCallback: () -> Unit = { hostMarker.hashCode() }
        val cancelledCallback: () -> Unit = { hostMarker.hashCode(); cancelCount.incrementAndGet() }
        val dismissedCallback: () -> Unit = { hostMarker.hashCode() }
        val picker = A2uiIphonePickerView(activity) { supplied, interceptor: A2uiActionInterceptor ->
            catalog = supplied
            capturedInterceptor = interceptor
            actual = A2uiMessageProcessor(catalogs = listOf(supplied), interceptors = listOf(interceptor))
            val observation = CollectorObservation()
            latestProcessor.set(actual)
            latestCollector.set(observation)
            processorCount.incrementAndGet()
            object : Processor by actual {
                override suspend fun collectMessages() {
                    observation.started.set(true)
                    started.set(true)
                    try { actual.collectMessages() }
                    catch (e: CancellationException) { observation.cancelled.set(true); cancelled.set(true); throw e }
                    finally { observation.ended.set(true); ended.set(true) }
                }
            }
        }
        fun await(predicate: () -> Boolean) = compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            predicate()
        }
        try {
            compose.runOnUiThread { activity.setContentView(picker.view); controller.windowFocusChanged(true) }
            await { activity.window.decorView.hasWindowFocus() && picker.view.isAttachedToWindow }
            compose.runOnUiThread {
                assertTrue(picker.open(listOf(IphoneDeviceOption(optionId, "Synthetic phone")), selectedId = optionId,
                    onSelected = selectedCallback, onSettings = settingsCallback,
                    onCancelled = cancelledCallback, onDismissed = dismissedCallback))
            }
            var lastSurfaceCount = -1
            var lastDialogSemanticsCount = -1
            try {
                await { started.get() && actual.activeSurfaces.value.size.also { lastSurfaceCount = it } == 1 &&
                    compose.onAllNodes(hasTestTag("iphone-picker-dialog")).fetchSemanticsNodes().size.also {
                        lastDialogSemanticsCount = it
                    } == 1 }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                // No new Compose semantics query or SDK subscription after failure. Counts of -1
                // indicate that short-circuiting prevented the original predicate from sampling.
                val diagnostic = AtomicReference("unavailable")
                val sampled = runCatching {
                    compose.runOnUiThread {
                        diagnostic.set(runCatching {
                            val latest = latestProcessor.get()
                            val observation = latestCollector.get()
                            val latestStarted = observation?.started?.get()
                            val latestEnded = observation?.ended?.get()
                            val latestActive = if (observation == null) null else latestStarted == true && latestEnded == false
                            val surfaceCount = latest?.activeSurfaces?.value?.size ?: -1
                            val dialogs = ShadowDialog.getShownDialogs().filter { it.isShowing }
                            val focusedDialogs = dialogs.count { it.window?.decorView?.hasWindowFocus() == true }
                            val child = (0 until picker.view.childCount)
                                .map { picker.view.getChildAt(it) }
                                .filterIsInstance<androidx.compose.ui.platform.ComposeView>()
                                .singleOrNull()
                            val session = runCatching {
                                picker.javaClass.getDeclaredMethod("getSession").apply { isAccessible = true }.invoke(picker)
                            }
                            "disposeMode=$dispose processorFactoryCount=${processorCount.get()}" +
                                " anyCollectorStarted=${started.get()} anyCollectorCancelled=${cancelled.get()} anyCollectorEnded=${ended.get()}" +
                                " latestFactoryCollectorStarted=$latestStarted latestFactoryCollectorCancelled=${observation?.cancelled?.get()}" +
                                " latestFactoryCollectorPresent=${observation != null}" +
                                " latestFactoryCollectorEnded=$latestEnded latestFactoryCollectorActive=$latestActive" +
                                " latestProcessorPresent=${latest != null} latestProcessorSurfaceCount=$surfaceCount" +
                                " lastPredicateSurfaceCount=$lastSurfaceCount lastPredicateDialogSemanticsCount=$lastDialogSemanticsCount" +
                                " shownDialogCount=${dialogs.size} focusedDialogCount=$focusedDialogs" +
                                " hostWindowFocused=${activity.hasWindowFocus()} hostDecorFocused=${activity.window.decorView.hasWindowFocus()}" +
                                " pickerAttached=${picker.view.isAttachedToWindow} pickerShown=${picker.view.isShown}" +
                                " pickerChildCount=${picker.view.childCount} composeChildPresent=${child != null}" +
                                " composeAttached=${child?.isAttachedToWindow} composeShown=${child?.isShown}" +
                                " composeHasComposition=${child?.hasComposition} composeLayoutRequested=${child?.isLayoutRequested}" +
                                " composeWidth=${child?.width} composeHeight=${child?.height}" +
                                " activityResumed=${activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)}" +
                                " activityFinishing=${activity.isFinishing} activityDestroyed=${activity.isDestroyed}" +
                                " sessionReadOk=${session.isSuccess} sessionPresent=${session.getOrNull() != null}"
                        }.getOrElse { "sampleError=${it.javaClass.simpleName}" })
                    }
                }
                if (sampled.isFailure) diagnostic.set("sampleError=${sampled.exceptionOrNull()?.javaClass?.simpleName}")
                throw AssertionError("iPhone picker readiness timeout ${diagnostic.get()}", failure)
            }
            val component = requireNotNull(catalog.components["LocalIphonePicker"])
            val fields = component.javaClass.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            fields.forEach { it.isAccessible = true }
            // Structural proof checks the actual registered component, not an inferred GC outcome.
            assertFalse(fields.any { it.get(component) === picker || it.get(component) === activity })
            assertFalse(fields.any { A2uiIphonePickerView::class.java.isAssignableFrom(it.type) })
            val interceptorFields = capturedInterceptor.javaClass.declaredFields.filterNot {
                java.lang.reflect.Modifier.isStatic(it.modifiers)
            }.onEach { it.isAccessible = true }
            assertFalse(interceptorFields.any { it.get(capturedInterceptor) === picker || it.get(capturedInterceptor) === activity })
            assertFalse(interceptorFields.any { A2uiIphonePickerView::class.java.isAssignableFrom(it.type) })
            val heldSession = requireNotNull(fields.singleOrNull { it.type.simpleName == "Session" }?.get(component))
            val sessionFields = heldSession.javaClass.declaredFields.associateBy { it.name }
            fun sessionValue(name: String): Any? = requireNotNull(sessionFields[name]).let { it.isAccessible = true; it.get(heldSession) }
            assertEquals(optionId, sessionValue("selectedId"))
            val callbacks = mapOf("selected" to selectedCallback, "settings" to settingsCallback,
                "cancelled" to cancelledCallback, "dismissed" to dismissedCallback)
            callbacks.forEach { (name, callback) -> assertSame(callback, sessionValue(name)) }
            if (dispose) compose.runOnUiThread { picker.dispose() }
            else compose.onNodeWithTag("iphone-picker-cancel").performClick()
            await { ended.get() && actual.activeSurfaces.value.isEmpty() }
            assertTrue("Collection must actually be cancelled, not just lose its UI", cancelled.get())
            assertTrue((sessionValue("items") as List<*>).isEmpty())
            assertNull(sessionValue("selectedId"))
            assertNull(sessionValue("pendingId"))
            callbacks.forEach { (name, callback) -> assertNotSame(callback, sessionValue(name)) }
            assertEquals(1, cancelCount.get())
            assertTrue("The real processor is still held by this test", actual.activeSurfaces.value.isEmpty())
        } finally {
            compose.runOnUiThread { picker.dispose() }
            controller.pause().stop().destroy()
        }
    }

    @Test fun cancelledDialogReleasesRealSdkCollectorAndDoesNotCaptureOwner() = exercise(false)
    @Test fun disposedPickerReleasesRealSdkCollectorAndDoesNotCaptureOwner() = exercise(true)
}
