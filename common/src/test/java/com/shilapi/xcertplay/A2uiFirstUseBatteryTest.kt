package com.shilapi.xcertplay

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w320dp-h480dp")
class A2uiFirstUseBatteryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<FirstUseActivity>? = null
    private val activity get() = requireNotNull(controller).get()

    @Before fun setup() {
        for (name in listOf("tiplay_first_use", "xcertplay_airplay", "tiplay_carplay", "diplay",
            "tiplay_browser_network", "tiplay_permission_requests", "tiplay_browser_audio", "tiplay_airplay_receiver"))
            app.getSharedPreferences(name, 0).edit().clear().commit()
        BrowserCarPlaySettings.saveMode(app, BrowserCarPlaySettings.Mode.USB)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, false)
    }

    @After fun cleanup() {
        controller?.pause()?.stop()?.destroy()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, false)
    }

    private fun open(configure: (FirstUseActivity) -> Unit) {
        controller = Robolectric.buildActivity(FirstUseActivity::class.java).also {
            it.get().scheduleOpenUpdateCheck = {}
            configure(it.get())
        }.setup()
    }
    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        // Synchronize Compose recomposition as well as Android main-loop work.
        runCatching { compose.onAllNodes(hasText("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }
    private fun label(granted: Boolean = false) = activity.getString(R.string.settings_ignore_battery_optimization) + if (granted) " ✓" else " ✕"
    private fun awaitButton(granted: Boolean = false) = await {
        compose.onAllNodes(hasText(label(granted))).fetchSemanticsNodes().size == 1
    }
    private fun click(granted: Boolean = false) {
        awaitButton(granted)
        compose.onNodeWithText(label(granted)).performClick()
    }
    private fun errorVisible() = compose.onAllNodes(hasText(activity.getString(R.string.settings_battery_settings_unavailable)))
        .fetchSemanticsNodes().size == 1

    @Test fun preferredSettingsThenFallbackOpenOnlyWhenRequested() {
        val attempts = mutableListOf<String?>()
        var failPreferred = false
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (failPreferred && intent.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                throw ActivityNotFoundException()
        } }
        awaitButton()
        val button = compose.onNodeWithText(label()).fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue(button.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        assertTrue(attempts.isEmpty())
        click()
        await { attempts.size == 1 }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), attempts)
        failPreferred = true
        click()
        await { attempts.size == 3 }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        assertFalse(errorVisible())
    }

    @Test fun bothDestinationsFailShowsErrorBelowButtonAndRetryClearsIt() {
        val attempts = mutableListOf<String?>()
        var fail = true
        open { host -> host.openPermissionSettings = { intent ->
            attempts += intent.action
            if (fail) throw ActivityNotFoundException()
        } }
        click()
        await { attempts.size == 2 && errorVisible() }
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_SETTINGS), attempts)
        val button = compose.onNodeWithText(label()).fetchSemanticsNode()
        val error = compose.onNodeWithText(activity.getString(R.string.settings_battery_settings_unavailable)).fetchSemanticsNode()
        assertTrue("Failure belongs below its action", error.boundsInWindow.top >= button.boundsInWindow.bottom)
        assertFalse(activity.isFinishing)
        fail = false
        click()
        await { attempts.size == 3 && !errorVisible() }
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, attempts.last())
        awaitButton(granted = false) // Opening settings is not itself a grant.
    }

    @Test fun settingsFailureIsShownEvenWhenBatteryExemptionAlreadyGranted() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { attempts += it.action; throw ActivityNotFoundException() } }
        click(granted = true)
        await { attempts.size == 2 && errorVisible() }
        awaitButton(granted = true)
    }

    @Test fun resumeReadsTheActualBatteryPermission() {
        val attempts = mutableListOf<String?>()
        open { host -> host.openPermissionSettings = { attempts += it.action } }
        click()
        await { attempts.size == 1 }
        awaitButton(granted = false)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        compose.runOnIdle { requireNotNull(controller).pause().resume() }
        awaitButton(granted = true)
        assertFalse(activity.isFinishing)
    }

    private class DelayedAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val created = AtomicInteger()
        fun create(catalog: A2uiCatalog, handler: A2uiActionInterceptor): Processor {
            created.incrementAndGet()
            val delay = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? = withContext(NonCancellable) {
                    if (!entered.isCompleted) { entered.complete(Unit); release.await() }
                    handler.onInterceptAction(action).also { processed.incrementAndGet() }
                }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(delay))
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun delayedActionCannotCrossVisibilityChange(change: () -> Unit) {
        val delayed = DelayedAction()
        val attempts = mutableListOf<String?>()
        open { host ->
            host.openPermissionSettings = { attempts += it.action }
            host.batteryProcessorFactory = delayed::create
        }
        try {
            click()
            await { delayed.entered.isCompleted }
            compose.runOnIdle(change)
            delayed.release.complete(Unit)
            await { delayed.processed.get() == 1 }
            assertTrue(attempts.isEmpty())
            await { delayed.created.get() >= 2 }
            click()
            await { attempts.size == 1 }
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, attempts.single())
        } finally { delayed.release.complete(Unit) }
    }

    @Test fun queuedClickCannotCrossPauseAndResume() = delayedActionCannotCrossVisibilityChange {
        requireNotNull(controller).pause().resume()
    }

    @Test fun queuedClickCannotCrossHiddenAndVisiblePage() = delayedActionCannotCrossVisibilityChange {
        val scroll = descendants(activity.window.decorView).filterIsInstance<ScrollView>().single()
        scroll.visibility = View.GONE
        scroll.visibility = View.VISIBLE
    }
}
