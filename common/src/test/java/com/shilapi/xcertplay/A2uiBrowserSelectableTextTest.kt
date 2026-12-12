package com.shilapi.xcertplay

import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiCreateSurfaceMessage
import androidx.a2ui.model.protocol.A2uiServerToClientMessage
import androidx.a2ui.model.protocol.A2uiUpdateComponentsMessage
import androidx.a2ui.model.protocol.A2uiUpdateDataModelMessage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.text.TextLayoutResult
import com.shilapi.xcertplay.host.R
import java.util.concurrent.CopyOnWriteArrayList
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
class A2uiBrowserSelectableTextTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private var previousClip: ClipData? = null
    private var clipboardPrepared = false
    private val activity get() = controller.get()

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup().visible()
        // This Robolectric-only fixture uses a synthetic clipboard value so an
        // earlier test cannot make the copy assertion pass without copying.
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        previousClip = clipboard.primaryClip
        clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "clipboard-before-address-copy"))
        clipboardPrepared = true
    }

    @After fun cleanup() {
        if (clipboardPrepared) {
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            val previous = previousClip
            if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
            previousClip = null
            clipboardPrepared = false
        }
        if (!activity.isDestroyed) controller.pause().stop().destroy()
    }

    @Test fun syntheticAddressRemainsLocalWhileTextCanBeSelectedAndUpdated() {
        val first = "https://private-host.invalid/fixture?token=synthetic-123"
        val second = "https://private-host.invalid/updated?token=synthetic-456"
        val inbound = CopyOnWriteArrayList<A2uiServerToClientMessage>()
        val view = A2uiBrowserSelectableText(activity, "browser-page-address", first) { catalog ->
            val actual = A2uiMessageProcessor(catalogs = listOf(catalog))
            object : Processor by actual {
                override fun processMessage(message: A2uiServerToClientMessage) {
                    inbound.add(message)
                    actual.processMessage(message)
                }
            }
        }
        compose.runOnUiThread {
            activity.setContentView(LinearLayout(activity).apply { addView(view.view) })
            controller.windowFocusChanged(true)
        }
        fun awaitValue(value: String) = compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(hasTestTag("browser-page-address")).fetchSemanticsNodes().size == 1 &&
                runCatching { compose.onNodeWithTag("browser-page-address").assertTextEquals(value) }.isSuccess
        }
        awaitValue(first)
        // SelectionContainer's read-only Text does not expose TextField's
        // SetSelection/CopyText semantics. Exercise its actual selection gesture
        // and copy shortcut, then verify the resulting system clipboard contents.
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("browser-page-address").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        val start = layout.getBoundingBox(0)
        val end = layout.getBoundingBox(first.lastIndex)
        compose.onNodeWithTag("browser-page-address").performTouchInput {
            down(Offset(start.left + 0.1f, start.center.y))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(end.right - 0.1f, end.center.y))
            up()
        }
        compose.onNodeWithTag("browser-page-address").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.C)
            keyUp(Key.CtrlLeft)
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            clipboard.primaryClip?.getItemAt(0)?.text?.toString() == first
        }
        assertEquals(first, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        compose.runOnUiThread { view.update(second) }
        awaitValue(second)
        val create = inbound.filterIsInstance<A2uiCreateSurfaceMessage>().single()
        assertFalse(create.shouldSendDataModel)
        assertTrue(inbound.filterIsInstance<A2uiUpdateDataModelMessage>().isEmpty())
        assertEquals(1, inbound.filterIsInstance<A2uiUpdateComponentsMessage>().size)
        val messages = inbound.joinToString("\n")
        assertFalse(messages.contains(first))
        assertFalse(messages.contains(second))
    }
}
