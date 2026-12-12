package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import java.util.Calendar
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class ForegroundUpdateResumeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var flags = 0
    private val date = Calendar.getInstance().apply {
        set(2026, Calendar.NOVEMBER, 30, 12, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }
    private var checks = 0
    private var schedules = 0

    @Before fun setup() {
        flags = app.applicationInfo.flags
        app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        app.getSharedPreferences("tiplay_first_use", 0).edit().clear().commit()
        resetChecks()
    }

    @After fun cleanup() {
        UpdateAvailability.clearAllForTest(app)
        app.applicationInfo.flags = flags
    }

    private fun resetChecks() {
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
        checks = 0
        schedules = 0
    }

    // Simulates a successful worker using the real daily gate; no network or WorkManager runs.
    private fun schedule(context: Context) {
        schedules++
        val ticket = UpdateAvailability.beginCheck(context, date.timeInMillis, force = false) ?: return
        assertTrue(UpdateAvailability.finishCheck(context, ticket, date.timeInMillis, null, false))
        checks++
    }

    @Test fun setupAndReviewCheckAgainAfterAChangeOfLocalDay() {
        for (review in listOf(false, true)) {
            resetChecks()
            val intent = Intent(app, FirstUseActivity::class.java).putExtra(FirstUseActivity.REVIEW, review)
            val controller = Robolectric.buildActivity(FirstUseActivity::class.java, intent)
            controller.get().scheduleOpenUpdateCheck = ::schedule
            try {
                compose.runOnIdle { controller.create() }
                assertEquals(0, schedules)
                compose.runOnIdle { controller.start().resume() }
                assertEquals(1, checks)
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(2, schedules)
                assertEquals(1, checks)
                date.add(Calendar.DAY_OF_YEAR, 1)
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(2, checks)
            } finally {
                compose.runOnIdle { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun phonePagesCheckAgainOnResume() {
        for ((mode, intent) in listOf(
            CarPlayRunMode.PHONE_BROWSER to Intent().putExtra("page", "about"),
            CarPlayRunMode.PHONE_BROWSER to Intent().putExtra("page", "settings")
                .putExtra(CarPlaySettingsNavigation.MENU, true)
        )) {
            resetChecks()
            AirPlayPersistence.saveRunMode(app, mode)
            val controller = Robolectric.buildActivity(DiPlayActivity::class.java, intent)
            controller.get().scheduleOpenUpdateCheck = ::schedule
            try {
                compose.runOnIdle { controller.create() }
                assertEquals(0, schedules)
                compose.runOnIdle { controller.start().resume().visible() }
                assertEquals(1, checks)
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(2, schedules)
                assertEquals(1, checks)
                date.add(Calendar.DAY_OF_YEAR, 1)
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(2, checks)
                date.add(Calendar.DAY_OF_YEAR, 1)
                app.applicationInfo.flags = flags or ApplicationInfo.FLAG_DEBUGGABLE
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(2, checks)
                app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
                compose.runOnIdle { controller.pause().stop().restart().start().resume() }
                assertEquals(3, checks)
            } finally {
                app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
                compose.runOnIdle { controller.pause().stop().destroy() }
            }
        }
    }
}
