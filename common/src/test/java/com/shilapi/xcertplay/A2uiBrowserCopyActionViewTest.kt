package com.shilapi.xcertplay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ClipDescription
import android.os.Build
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.protocol.A2uiUserAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertTextEquals
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.network.HotspotAddresses
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], qualifiers = "en-w390dp-h844dp")
class A2uiBrowserCopyActionViewTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private lateinit var parent: LinearLayout
    private lateinit var previousKeeperState: HotspotExtraAddressKeeper.State

    @Before fun setup() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        controller.windowFocusChanged(true)
        // Synthetic-only pairing, endpoint and keeper state avoid reading any real host data.
        TeslaBrowserLink.resetForTest()
        activity.getSharedPreferences("tiplay_browser_link", 0).edit().clear()
            .putString("pairing_code", "1234").commit()
        activity.getSharedPreferences("tiplay_hotspot_address", 0).edit().clear().commit()
        previousKeeperState = HotspotExtraAddressKeeper.state
        HotspotExtraAddressKeeper::class.java.getDeclaredField("state").apply { isAccessible = true }
            .set(null, HotspotExtraAddressKeeper.State.Added("fixture0"))
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        HotspotExtraAddressSettings.saveAddress(activity, address("100.64.0.9"))
        BrowserEndpointSettings.savePort(activity, 8088)
        assertTrue(TeslaBrowserLink.savePageAddress(activity, "https://car.example/tiplay/"))
        parent = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        activity.setContentView(parent)
    }

    @After fun cleanup() {
        compose.runOnUiThread {
            activity.setContentView(View(activity))
            activity.finish()
            controller.pause().stop().destroy()
        }
        assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
        shadowOf(Looper.getMainLooper()).idle()
        HotspotExtraAddressKeeper::class.java.getDeclaredField("state").apply { isAccessible = true }
            .set(null, previousKeeperState)
        TeslaBrowserLink.resetForTest()
    }

    private fun address(value: String) = InetAddress.getByName(value) as Inet4Address

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        // A2UI event delivery and LifecycleOwner transitions resume on Android's main looper.
        shadowOf(Looper.getMainLooper()).idle()
        // Synchronize Compose recomposition as well as Android main-loop work.
        runCatching { compose.onAllNodes(hasTestTag("__await_compose_frame__")).fetchSemanticsNodes() }
        condition()
    }

    private fun awaitTag(tag: String) = await {
        runCatching { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }.getOrDefault(false)
    }

    @Test fun copyUsesRealA2uiMaterialButtonAndShowsPoliteFeedbackBelowIt() {
        val refresh = BrowserSettingsMenu.addBrowserLink(parent, activity,
            newHintReporter = { { _, _ -> } }, requestLocalNetwork = {})
        awaitTag("browser-link-copy-action")
        val button = compose.onNodeWithTag("browser-link-copy-action").fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue(button.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        compose.runOnUiThread { clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "fixture clipboard")) }
        compose.onNodeWithTag("browser-link-copy-action").performClick()
        await { clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.contains("100.64.0.9:8088") == true }
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals("https://car.example/tiplay/?t=100.64.0.9:8088#c=1234", clip.getItemAt(0).text.toString())
        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        if (Build.VERSION.SDK_INT < 33) {
            awaitTag("browser-link-copy-feedback")
            compose.onNodeWithText(activity.getString(R.string.settings_browser_link_copied)).assertExists()
            val feedback = compose.onNodeWithTag("browser-link-copy-feedback").fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, feedback.config[SemanticsProperties.LiveRegion])
            val currentButton = compose.onNodeWithTag("browser-link-copy-action").fetchSemanticsNode()
            assertTrue("Feedback is below the action", feedback.boundsInWindow.top >= currentButton.boundsInWindow.bottom)
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5)) }
        }
        compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
        compose.runOnUiThread {
            HotspotExtraAddressSettings.saveAddress(activity, address("100.64.0.10"))
            refresh()
        }
        awaitTag("browser-link-copy-action")
        compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
        compose.onNodeWithTag("browser-link-copy-action").performClick()
        await { clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.contains("100.64.0.10:8088") == true }
        if (Build.VERSION.SDK_INT < 33) awaitTag("browser-link-copy-feedback")
        else compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
        val updated = requireNotNull(clipboard.primaryClip)
        assertEquals("https://car.example/tiplay/?t=100.64.0.10:8088#c=1234", updated.getItemAt(0).text.toString())
        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue(updated.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
    }

    @Test fun completedAsyncProbeUpdatesCopiedEndpointOnTheSameVisibleCard() {
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.NORMAL)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val mainThread = Looper.getMainLooper().thread
        val fakeReader: (Context) -> HotspotAddresses.Current? = { context ->
            assertSame(activity.applicationContext, context)
            assertNotSame("The probe must run away from the UI thread", mainThread, Thread.currentThread())
            entered.countDown()
            // The test always releases this gate in finally. A slow Compose frame must
            // not silently turn a valid probe into null via the production runCatching.
            release.await()
            completed.set(true)
            HotspotAddresses.Current("fixture0", listOf(address("192.168.43.22")))
        }
        fun button(target: LinearLayout, text: String, click: () -> Unit) {
            target.addView(Button(activity).apply { this.text = text; setOnClickListener { click() } })
        }
        val card = TeslaBrowserLinkCard(activity, indexing = false,
            colors = HotspotExtraAddressCard.Colors(0, 0, 0),
            note = { TextView(activity).apply { text = it } },
            settingRow = ::button, actionRow = ::button,
            requestLocalNetwork = {}, rerender = {}, compactEndpoint = true,
            hintReporter = { _, _ -> }, hotspotReader = fakeReader)
        try {
            compose.runOnUiThread { card.build(parent) }
            assertTrue("The controlled probe must start", entered.await(5, TimeUnit.SECONDS))
            awaitTag("browser-link-copy-action")
            awaitTag("browser-page-address")
            compose.onNodeWithTag("browser-page-address").assertTextEquals("https://car.example/tiplay")
            awaitTag("browser-local-endpoint")
            compose.onNodeWithTag("browser-local-endpoint").assertTextEquals(
                activity.getString(R.string.settings_browser_hotspot_endpoint, "169.254.111.111:8088"))
            val originalAction = parent.findViewWithTag<View>("browser_link_copy_action")
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            await { clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.contains("169.254.111.111:8088") == true }
            if (Build.VERSION.SDK_INT < 33) awaitTag("browser-link-copy-feedback")
            else compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
            assertEquals("https://car.example/tiplay/?t=169.254.111.111:8088#c=1234",
                clipboard.primaryClip!!.getItemAt(0).text.toString())

            release.countDown()
            assertTrue("The controlled probe must finish", TeslaBrowserLinkCard.awaitProbesForTest())
            assertTrue("The controlled reader must return its fixture", completed.get())
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
            await {
                runCatching {
                    compose.onNodeWithTag("browser-local-endpoint").assertTextEquals(
                        activity.getString(R.string.settings_browser_hotspot_endpoint, "192.168.43.22:8088"))
                }.isSuccess
            }
            assertSame("The card and its action must not be rebuilt", originalAction,
                parent.findViewWithTag<View>("browser_link_copy_action"))
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            val expected = "https://car.example/tiplay/?t=192.168.43.22:8088#c=1234"
            await { clipboard.primaryClip?.getItemAt(0)?.text.toString() == expected }
            assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
            if (Build.VERSION.SDK_INT >= 33) {
                assertTrue(clipboard.primaryClip!!.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            }
        } finally {
            release.countDown()
            assertTrue(TeslaBrowserLinkCard.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private class DelayedAction {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = AtomicInteger()
        val processors = AtomicInteger()
        fun create(catalog: A2uiCatalog, receiver: A2uiActionInterceptor): Processor {
            processors.incrementAndGet()
            val gate = object : A2uiActionInterceptor {
                override suspend fun onInterceptAction(action: A2uiUserAction): A2uiUserAction? =
                    withContext(NonCancellable) {
                        // Signal only after entering the non-cancellable section. Otherwise
                        // pause/detach can cancel the processor between signal and await.
                        entered.complete(Unit)
                        release.await()
                        receiver.onInterceptAction(action).also { delivered.incrementAndGet() }
                    }
            }
            return A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(gate))
        }
    }

    @Test fun oldQueuedActionCannotCopyAcrossPauseAndResume() {
        val gate = DelayedAction()
        var copies = 0
        val action = A2uiBrowserCopyActionView(activity, onCopy = { copies++; true }, processorFactory = gate::create)
        compose.runOnUiThread { parent.addView(action.view, LinearLayout.LayoutParams(-1, -2)) }
        try {
            awaitTag("browser-link-copy-action")
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            await { gate.entered.isCompleted }
            val previousProcessors = gate.processors.get()
            compose.runOnUiThread { controller.pause(); controller.resume() }
            await { gate.processors.get() > previousProcessors }
            awaitTag("browser-link-copy-action")
            gate.release.complete(Unit)
            await { gate.delivered.get() >= 1 }
            assertEquals("An action queued before pause must not copy", 0, copies)
            compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            awaitTag("browser-link-copy-feedback")
            assertEquals("A fresh action after resume is available", 1, copies)
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread { action.dispose() }
        }
    }

    @Test fun oldQueuedActionCannotCopyAcrossHiddenAndVisiblePeriods() {
        val gate = DelayedAction()
        var copies = 0
        val action = A2uiBrowserCopyActionView(activity, onCopy = { copies++; true }, processorFactory = gate::create)
        compose.runOnUiThread { parent.addView(action.view, LinearLayout.LayoutParams(-1, -2)) }
        try {
            awaitTag("browser-link-copy-action")
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            await { gate.entered.isCompleted }
            val previousProcessors = gate.processors.get()
            compose.runOnUiThread { parent.visibility = View.GONE; parent.visibility = View.VISIBLE }
            await { gate.processors.get() > previousProcessors }
            awaitTag("browser-link-copy-action")
            gate.release.complete(Unit)
            await { gate.delivered.get() >= 1 }
            assertEquals(0, copies)
            compose.onNodeWithTag("browser-link-copy-feedback").assertDoesNotExist()
            compose.onNodeWithTag("browser-link-copy-action").performClick()
            awaitTag("browser-link-copy-feedback")
            assertEquals(1, copies)
        } finally {
            gate.release.complete(Unit)
            compose.runOnUiThread { action.dispose() }
        }
    }
}
