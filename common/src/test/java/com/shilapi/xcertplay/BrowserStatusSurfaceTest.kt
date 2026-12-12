package com.shilapi.xcertplay

import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w390dp-h844dp")
class BrowserStatusSurfaceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: ComponentActivity
    private lateinit var page: BrowserMainSettingsMenu

    @Before fun setup() {
        // A real ComponentActivity must reach CREATED before ComposeView can attach.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get().apply { setTheme(R.style.Theme_TiPlayNative) }
        controller.setup()
        for (name in listOf("tiplay_carplay", "tiplay_airplay_receiver", "xcertplay_airplay", "diplay"))
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        AirPlayReceiverService.publish("stopped")
        page = BrowserMainSettingsMenu(activity, BrowserConnectionDraft.load(activity), {}, {}, {})
        activity.setContentView(page.view)
    }

    @After fun cleanup() {
        page.dispose()
        AirPlayReceiverService.publish("stopped")
        activity.finish()
    }

    private fun awaitStatus(expected: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(expected, page.status.text)
    }

    @Test fun readinessAndBothReceiverSettingsProjectTheAlreadyResolvedStatus() {
        val airPrefs = activity.getSharedPreferences("tiplay_airplay_receiver", 0)
        val carPrefs = activity.getSharedPreferences("tiplay_carplay", 0)
        for (carDisabled in listOf(false, true)) for (airDisabled in listOf(false, true)) {
            carPrefs.edit().putBoolean("disabled", carDisabled).commit()
            airPrefs.edit().putBoolean("disabled", airDisabled).commit()
            val car = if (carDisabled) "CarPlay disabled" else "CarPlay preparing"
            val air = if (airDisabled) "AirPlay disabled" else "AirPlay stopped"
            for (state in BrowserCarPlayReadiness.State.entries) {
                page.update("CarPlay preparing", false,
                    browserReady = state == BrowserCarPlayReadiness.State.READY, browserState = state)
                val prefix = when (state) {
                    BrowserCarPlayReadiness.State.DISCONNECTED -> "Waiting for browser connection | "
                    BrowserCarPlayReadiness.State.PROBING -> "Browser connected, checking video | "
                    BrowserCarPlayReadiness.State.UNSUPPORTED -> if (carDisabled) "Browser connected | "
                        else "Browser connected, CarPlay video unavailable | "
                    BrowserCarPlayReadiness.State.READY -> ""
                }
                awaitStatus(prefix + car + " | " + air)
            }
        }
    }

    @Test fun actualA2uiModelUpdatesRenderedTextWithoutChangingHostState() {
        val hostStatus = page.status.text
        val catalog = receiverStatusCatalog(activity)
        val processor = A2uiMessageProcessor(catalogs = listOf(catalog))
        activity.setContentView(ComposeView(activity).apply {
            setContent {
                LaunchedEffect(processor) {
                    launch(Dispatchers.Default) { processor.collectMessages() }
                    processor.processMessage(A2uiCreateSurfaceMessage("test-model", catalog.id))
                    processor.processMessage(A2uiUpdateDataModelMessage("test-model", "/status", "model initial"))
                    processor.processMessage(A2uiUpdateComponentsMessage("test-model", listOf(
                        A2uiComponentPayload("root", "Text", mapOf("text" to mapOf("path" to "/status")))
                    )))
                }
                val surfaces by processor.activeSurfaces.collectAsState()
                surfaces.firstOrNull()?.let { A2uiSurface(it) }
            }
        })
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("model initial")).fetchSemanticsNodes().isNotEmpty() }
        // Update the A2UI model directly, without using the host status property.
        compose.runOnIdle {
            repeat(20) { processor.processMessage(A2uiUpdateDataModelMessage("test-model", "/status", "model $it")) }
        }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("model 19")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(hostStatus, page.status.text)
    }

    @Test fun latestStatusSurvivesRapidUpdatesAndReattachmentAndRemainsReadOnly() {
        compose.runOnIdle {
            repeat(20) { index ->
                page.update("CarPlay $index", false, browserState = BrowserCarPlayReadiness.State.READY)
            }
            activity.setContentView(TextView(activity))
            activity.setContentView(page.view)
        }
        val expected = "CarPlay 19 | AirPlay stopped"
        awaitStatus(expected)
        val node = compose.onNodeWithText(expected).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
        assertTrue(node.config.contains(SemanticsProperties.Heading))
        assertFalse(node.config.contains(SemanticsActions.OnClick))
    }
}
