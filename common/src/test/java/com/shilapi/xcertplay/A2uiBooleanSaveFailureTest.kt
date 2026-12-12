package com.shilapi.xcertplay

import android.app.Activity
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.shilapi.xcertplay.host.R
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en")
class A2uiBooleanSaveFailureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: Activity
    private lateinit var setting: A2uiBooleanSettingView
    private val label get() = activity.getString(R.string.settings_airplay_disable)
    private val failure get() = activity.getString(R.string.settings_change_incomplete)

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
    }
    @After fun cleanup() {
        compose.runOnUiThread {
            activity.setContentView(TextView(activity))
            if (::setting.isInitialized) setting.dispose()
            activity.finish()
            controller.pause().stop().destroy()
        }
    }
    private fun attach(read: () -> Boolean, save: (Boolean) -> Unit) {
        setting = A2uiBooleanSettingView(activity, "failure-test", R.string.settings_airplay_disable,
            null, read, save, showChangeFeedback = true)
        compose.runOnIdle { activity.setContentView(setting.view) }
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun savedValueWithFailedApplyIsNotReportedAsSuccessAndNextSuccessClearsFailure() {
        var saved = false
        var fail = true
        attach({ saved }) { saved = it; if (fail) throw IllegalStateException() }
        compose.onNodeWithText(label).performClick().assertIsOn()
        compose.onNodeWithText(failure).assertExists()
        compose.onNodeWithText(activity.getString(R.string.enabled_value)).assertDoesNotExist()
        fail = false
        compose.onNodeWithText(label).performClick().assertIsOff()
        compose.onNodeWithText(failure).assertDoesNotExist()
        compose.onNodeWithText(activity.getString(R.string.disabled_value)).assertExists()
    }

    @Test fun failedSaveReadsBackOldValueWithoutRepeatingTheSave() {
        var saves = 0
        attach({ false }) { saves++; throw IllegalStateException() }
        compose.onNodeWithText(label).performClick().assertIsOff()
        compose.onNodeWithText(failure).assertExists()
        assertEquals(1, saves)
    }

    @Test fun failedReadbackNeverShowsSuccess() {
        var failRead = false
        attach({ if (failRead) throw IllegalStateException() else false }) {
            failRead = true
            throw IllegalStateException()
        }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).assertIsNotEnabled()
        compose.onNodeWithText(activity.getString(R.string.settings_unknown_value)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_change_unknown)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.enabled_value)).assertDoesNotExist()
        compose.runOnIdle { setting.refresh() } // a second unreadable state must stay unknown
        compose.onNodeWithText(label).assertIsNotEnabled()
        failRead = false
        compose.runOnIdle { setting.refresh() }
        compose.onNodeWithText(label).assertIsEnabled().assertIsOff()
    }

    @Test fun failedReentrantRefreshLeavesStateUnknown() {
        var failRead = false
        attach({ if (failRead) throw IllegalStateException() else false }) {
            failRead = true
            setting.refresh()
        }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).assertIsNotEnabled()
        compose.onNodeWithText(activity.getString(R.string.settings_change_unknown)).assertExists()
    }

    @Test fun synchronousRefreshIsPreservedAndFailedOperationIsReported() {
        var saved = false
        attach({ saved }) {
            saved = false
            setting.refresh()
            throw IllegalStateException()
        }
        compose.onNodeWithText(label).performClick().assertIsOff()
        compose.onNodeWithText(failure).assertExists()
    }

    @Test fun failedSaveReadsAgainAfterARefreshThatPrecededAnotherWrite() {
        var saved = false
        attach({ saved }) {
            setting.refresh()
            saved = true
            throw IllegalStateException()
        }
        compose.onNodeWithText(label).performClick().assertIsOn()
        compose.onNodeWithText(failure).assertExists()
        assertTrue(saved)
    }

    @Test fun newerReentrantClickSupersedesFailedOperation() {
        var saved = false
        var outer = true
        lateinit var click: () -> Boolean
        attach({ saved }) { value ->
            if (outer) {
                outer = false
                click()
                throw IllegalStateException()
            }
            saved = value
        }
        click = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.onNodeWithText(label).performClick().assertIsOff()
        compose.onNodeWithText(failure).assertDoesNotExist()
        assertFalse(saved)
    }

    @Test fun disposalDuringSaveSuppressesStaleFailure() {
        attach({ false }) { setting.dispose(); throw IllegalStateException() }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithTag("failure-test-feedback").assertDoesNotExist()
        assertEquals(android.view.View.GONE, setting.view.visibility)
    }

    @Test fun cancellationInterruptionAndErrorsArePropagated() {
        val failures = listOf(CancellationException("cancel"), InterruptedException("interrupt"), AssertionError("fatal"))
        var next: Throwable = failures.first()
        attach({ false }) { throw next }
        compose.runOnIdle {
            val token = A2uiBooleanSettingView::class.java.getDeclaredField("activeToken").apply { isAccessible = true }.get(setting)
            val updater = A2uiBooleanSettingView::class.java.getDeclaredField("activeUpdater").apply { isAccessible = true }.get(setting)
            val toggle = A2uiBooleanSettingView::class.java.getDeclaredMethod("toggle", Any::class.java,
                kotlin.jvm.functions.Function1::class.java, Boolean::class.javaPrimitiveType, android.view.View::class.java)
                .apply { isAccessible = true }
            failures.forEach { expected ->
                next = expected
                try {
                    toggle.invoke(setting, token, updater, false, setting.view)
                    fail("Exception should propagate")
                } catch (wrapped: InvocationTargetException) {
                    assertSame(expected, wrapped.cause)
                    if (expected is InterruptedException) assertTrue(Thread.currentThread().isInterrupted)
                } finally {
                    Thread.interrupted()
                }
            }
        }
    }
}
