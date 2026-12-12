package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Exercises the shared hotspot worker through two simultaneously mounted phone-page hosts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w800dp-h900dp")
class A2uiHotspotCompetingPagesTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: Activity
    private lateinit var left: BrowserMainSettingsMenu
    private lateinit var right: BrowserMainSettingsMenu
    private lateinit var leftAction: ComposeLocalHotspotAction
    private lateinit var rightAction: ComposeLocalHotspotAction
    private val leftReader = CompetingHotspotReader()
    private val rightReader = CompetingHotspotReader()

    @Before fun setup() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_TiPlayNative)
        controller.setup()
        for (name in listOf("diplay", "xcertplay_airplay", "tiplay_carplay", "tiplay_airplay_receiver",
            "tiplay_browser_network", "tiplay_hotspot_address", "tiplay_browser_audio")) {
            activity.getSharedPreferences(name, 0).edit().clear().commit()
        }
        BrowserCarPlaySettings.saveMode(activity, BrowserCarPlaySettings.Mode.WIRELESS)
        AirPlayPersistence.saveWirelessHotspotMode(activity, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(activity, "Initial hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(activity, "initial-password")
        AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotSecurity.WPA2)
        HotspotExtraAddressSettings.saveMethod(activity, HotspotAddressMethod.ROOT)
        fun makePage(reader: CompetingHotspotReader, capture: (ComposeLocalHotspotAction) -> Unit) = BrowserMainSettingsMenu(
            activity, BrowserConnectionDraft.load(activity), requestPermissions = {}, advanced = {}, about = {},
            localFieldsFactory = { host, state, action, ready ->
                capture(action)
                A2uiComposeNetworkFields(host, NetworkFieldsRole.LOCAL_FIELDS, state, localAction = action,
                    onReadyChanged = ready)
            }, editScheduler = BrowserEditTestScheduler(), hotspotReader = reader::readExplicit,
        )
        left = makePage(leftReader) { leftAction = it }
        right = makePage(rightReader) { rightAction = it }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(this@A2uiHotspotCompetingPagesTest.left.view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(this@A2uiHotspotCompetingPagesTest.right.view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        activity.setContentView(root)
        // This probe tests request ownership, not the unrelated periodic status refresh.
        // Isolate the two pages from their one-second pollers during synchronization.
        ReflectionHelpers.getField<BrowserSettingsStatusWatch>(left, "statusWatch").close()
        ReflectionHelpers.getField<BrowserSettingsStatusWatch>(right, "statusWatch").close()
        // The real surfaces must be mounted and permitted to accept input. Compose's
        // multi-root Robolectric idler does not settle for two full pages, so this
        // fixture invokes the same host-owned callback used by the Compose button.
        await { surface(left).canAcceptInput() && surface(right).canAcceptInput() }
        assertTrue(left.view.isShown && right.view.isShown)
        assertTrue(LocalHotspotAutofill.awaitProbesForTest())
        assertEquals("ROOT mode must not read before a user action", 0, leftReader.reads.get())
        assertEquals("ROOT mode must not read before a user action", 0, rightReader.reads.get())
    }

    @After fun cleanup() {
        (leftReader.steps + rightReader.steps).forEach { it.gate.countDown() }
        LocalHotspotAutofill.awaitProbesForTest()
        shadowOf(Looper.getMainLooper()).idle()
        if (::left.isInitialized) left.dispose()
        if (::right.isInitialized) right.dispose()
        if (::activity.isInitialized) activity.finish()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun surface(page: BrowserMainSettingsMenu) =
        ReflectionHelpers.getField<A2uiComposeNetworkFields>(page, "localFieldsSurface")
    private fun click(action: ComposeLocalHotspotAction) {
        compose.runOnUiThread { action.onClick() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun hostActionsReplaceFirstReadAndBothPagesRemainUsable() {
        assertNotSame(leftAction, rightAction)
        assertTrue(surface(left).canAcceptInput() && surface(right).canAcceptInput())
        val first = CompetingHotspotRead("Obsolete hotspot", "obsolete-password")
        val second = CompetingHotspotRead("Replacement hotspot", "replacement-password")
        val third = CompetingHotspotRead("First retry", "first-retry-pass")
        val fourth = CompetingHotspotRead("Second retry", "second-retry-pass")
        leftReader.steps = listOf(first, third)
        rightReader.steps = listOf(second, fourth)
        try {
            click(leftAction)
            assertTrue("the first read must reach the real worker", first.entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, leftReader.reads.get())
            assertEquals(0, rightReader.reads.get())
            assertTrue(leftAction.busy)
            assertFalse(rightAction.busy)
            val firstPage = left
            val secondPage = right
            val firstAction = leftAction
            val secondAction = rightAction
            assertTrue(firstAction.busy)
            assertFalse(secondAction.busy)

            click(rightAction)
            await { !firstAction.busy && secondAction.busy }
            assertFalse(firstAction.busy)
            assertTrue(secondAction.busy)
            assertEquals("the first worker is still blocked", 1, leftReader.reads.get())
            assertEquals("the replacement must wait for the shared worker", 0, rightReader.reads.get())

            // The shared worker must finish the obsolete request before it begins request two.
            first.gate.countDown()
            assertTrue("the replacement read must reach the worker", second.entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, leftReader.reads.get())
            assertEquals(1, rightReader.reads.get())
            // Any incorrectly queued first completion must be delivered before we assert.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Initial hotspot", firstPage.draft.localSsid)
            assertEquals("initial-password", firstPage.draft.localPassword)
            assertEquals("Initial hotspot", secondPage.draft.localSsid)
            assertTrue(secondAction.busy)
            second.gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            await { secondPage.draft.localSsid == "Replacement hotspot" && !secondAction.busy }
            assertEquals("replacement-password", secondPage.draft.localPassword)
            assertEquals("Initial hotspot", firstPage.draft.localSsid)
            assertEquals("initial-password", firstPage.draft.localPassword)
            assertFalse(firstAction.busy)
            assertFalse(secondAction.busy)

            fun readAgain(action: ComposeLocalHotspotAction, owner: BrowserMainSettingsMenu,
                step: CompetingHotspotRead, reader: CompetingHotspotReader, expectedReads: Int) {
                click(action)
                assertTrue("retry must reach the worker", step.entered.await(5, TimeUnit.SECONDS))
                assertEquals(expectedReads, reader.reads.get())
                assertTrue(action.busy)
                step.gate.countDown()
                assertTrue(LocalHotspotAutofill.awaitProbesForTest())
                await { owner.draft.localSsid == step.name && !action.busy }
                assertEquals(step.password, owner.draft.localPassword)
                assertFalse(action.busy)
            }
            readAgain(firstAction, firstPage, third, leftReader, 2)
            readAgain(secondAction, secondPage, fourth, rightReader, 2)
            assertEquals("First retry", firstPage.draft.localSsid)
            assertEquals("Second retry", secondPage.draft.localSsid)
        } finally {
            first.gate.countDown()
            second.gate.countDown()
            third.gate.countDown()
            fourth.gate.countDown()
            assertTrue(LocalHotspotAutofill.awaitProbesForTest())
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}

/** Each invocation captures its own immutable step before signalling that it started. */
internal class CompetingHotspotRead(val name: String, val password: String) {
    val entered = CountDownLatch(1)
    val gate = CountDownLatch(1)
}

internal class CompetingHotspotReader {
    fun readExplicit(context: Context): LocalHotspotSettings.Credentials? {
        val step = steps.getOrNull(reads.getAndIncrement()) ?: error("Unexpected hotspot read")
        step.entered.countDown()
        if (!step.gate.await(10, TimeUnit.SECONDS)) return null
        return LocalHotspotSettings.Credentials(step.name, step.password)
    }
    val reads = AtomicInteger()
    @Volatile var steps: List<CompetingHotspotRead> = emptyList()
}
