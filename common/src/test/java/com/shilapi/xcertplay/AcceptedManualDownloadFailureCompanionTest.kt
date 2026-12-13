package com.shilapi.xcertplay

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.view.View
import android.view.MotionEvent
import android.view.InputDevice
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateChannel
import com.shilapi.xcertplay.update.UpdateChecksums
import com.shilapi.xcertplay.update.UpdateDownloadAttempt
import com.shilapi.xcertplay.update.UpdateRelease
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers

/** A real accepted worker reads only in-memory HTTP responses; no real network or installer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en-w360dp-h640dp")
@LooperMode(LooperMode.Mode.PAUSED)
class AcceptedManualDownloadFailureCompanionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null
    private var flags = 0
    private var previousMode = CarPlayRunMode.PHONE_BROWSER
    private val release = UpdateRelease("v999999.0.0", "fixture.apk",
        "https://example.com/fixture.apk", "https://example.com/SHA256SUMS.txt")
    private val workers = CopyOnWriteArrayList<Runnable>()
    private val checks = CopyOnWriteArrayList<Runnable>()
    private var worker: Thread? = null
    private val workerDone = CountDownLatch(1)
    private val workerEntered = CountDownLatch(1)
    private val workerMayRead = CountDownLatch(1)
    private val directory = AtomicReference<File?>()
    private val opened = CopyOnWriteArrayList<String>()

    @Implements(Network::class)
    class SyntheticNetwork : ShadowNetwork() {
        @Implementation fun openConnection(url: URL): URLConnection = requireNotNull(factory).invoke(url)
        companion object { @Volatile var factory: ((URL) -> URLConnection)? = null }
    }

    @Before fun setup() {
        flags = app.applicationInfo.flags
        app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        previousMode = AirPlayPersistence.loadRunMode(app)
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        UpdateAvailability.clearAllForTest(app)
        UpdateAvailability.setChannel(app, UpdateChannel.STABLE)
        ShadowLog.clear()
    }

    @After fun cleanup() {
        val failures = CopyOnWriteArrayList<String>()
        fun attempt(name: String, block: () -> Unit): Boolean = try { block(); true } catch (error: Throwable) {
            failures.add("$name:${error.javaClass.simpleName}"); false
        }
        fun destroyController() {
            controller?.let { c ->
                if (!c.get().isDestroyed) {
                    attempt("pause") { if (c.get().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) c.pause() }
                    attempt("stop") { if (c.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) c.stop() }
                    attempt("destroy") { if (!c.get().isDestroyed) c.destroy() }
                }
            }
        }
        try {
            attempt("release") { workerMayRead.countDown() }
            attempt("interrupt") { worker?.let { if (it.isAlive) it.interrupt() } }
            attempt("join") { worker?.join(5_000) }
        } finally {
            try {
                val ui = attempt("destroy-ui") { compose.runOnUiThread { destroyController() } }
                if (!ui) attempt("destroy-fallback") { destroyController() }
            } finally {
                attempt("networks") {
                    val connectivity = app.getSystemService(ConnectivityManager::class.java)
                    if (connectivity != null) shadowOf(connectivity).clearAllNetworks()
                }
                attempt("shadow") { ShadowConnectivityManager.reset() }
                attempt("factory") { SyntheticNetwork.factory = null }
                attempt("cache") { UpdateAvailability.clearAllForTest(app) }
                attempt("mode") { AirPlayPersistence.saveRunMode(app, previousMode) }
                attempt("flags") { app.applicationInfo.flags = flags }
            }
        }
        assertTrue("fixture cleanup: workerAlive=${worker?.isAlive == true} failures=$failures",
            worker?.isAlive != true && failures.isEmpty())
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    private fun stage(activity: DiPlayActivity): String =
        (ReflectionHelpers.getField<Any>(activity, "updateStage") as Enum<*>).name

    private fun http(url: URL, bytes: ByteArray): HttpURLConnection = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = HTTP_OK
        override fun getContentLengthLong() = bytes.size.toLong()
        override fun getInputStream() = ByteArrayInputStream(bytes)
    }

    private fun wheel(activity: DiPlayActivity, scroll: ScrollView, direction: Float): Pair<Boolean, Int> {
        var accepted = false
        var after = -1
        compose.runOnUiThread {
            val sl = IntArray(2); val dl = IntArray(2)
            scroll.getLocationInWindow(sl); activity.window.decorView.getLocationInWindow(dl)
            val x = sl[0] - dl[0] + scroll.width * .5f
            val y = sl[1] - dl[1] + scroll.height * .5f
            val now = SystemClock.uptimeMillis()
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
            val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, direction) }
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(props), arrayOf(coords),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            accepted = try { activity.window.decorView.dispatchGenericMotionEvent(event) } finally { event.recycle() }
            after = scroll.scrollY
        }
        compose.waitForIdle()
        return accepted to after
    }

    /** Actual routed mouse wheel in Robolectric; no physical-device claim. */
    private fun wheelToTop(activity: DiPlayActivity, scroll: ScrollView): Int {
        var moves = 0
        while (scroll.scrollY > 0 && moves < 24) {
            val before = scroll.scrollY
            val result = wheel(activity, scroll, 1f)
            assertTrue("decor accepts wheel moving toward top", result.first)
            assertTrue("wheel changes the actual viewport toward top", result.second < before)
            moves++
        }
        assertEquals("wheel reaches the page top", 0, scroll.scrollY)
        return moves
    }

    private fun bothFit(scroll: ScrollView): Boolean {
        val buttons = compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes()
        val errors = compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes()
        val button = buttons.singleOrNull() ?: return false
        val error = errors.singleOrNull() ?: return false
        var result = false
        compose.runOnUiThread {
            val at = IntArray(2)
            scroll.getLocationInWindow(at)
            val visible = Rect()
            if (scroll.getLocalVisibleRect(visible)) {
                visible.offset(at[0] - scroll.scrollX, at[1] - scroll.scrollY)
                val left = maxOf(visible.left, at[0] + scroll.paddingLeft)
                val top = maxOf(visible.top, at[1] + scroll.paddingTop)
                val right = minOf(visible.right, at[0] + scroll.width - scroll.paddingRight)
                val bottom = minOf(visible.bottom, at[1] + scroll.height - scroll.paddingBottom)
                result = listOf(button, error).all { node ->
                    val x = node.positionInWindow.x; val y = node.positionInWindow.y
                    node.size.width > 0 && node.size.height > 0 && x >= left && y >= top &&
                        x + node.size.width <= right && y + node.size.height <= bottom &&
                        node.boundsInWindow.left <= x + .5f && node.boundsInWindow.top <= y + .5f &&
                        node.boundsInWindow.right >= x + node.size.width - .5f &&
                        node.boundsInWindow.bottom >= y + node.size.height - .5f
                }
            }
        }
        return result
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp")
    fun submissionFailureInvalidatesAttemptAndRetryStartsNewWorker() {
        UpdateAvailability.save(app, release)
        val c = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        c.get().scheduleOpenUpdateCheck = {}
        val submitted = AtomicReference<UpdateDownloadAttempt.Token?>()
        c.get().updateDownloadWorker = {
            val attempt = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(c.get(), "updateDownloadAttempt"))
            assertTrue("the submitted attempt was current", UpdateDownloadAttempt.isCurrent(attempt))
            submitted.set(attempt)
            throw java.util.concurrent.RejectedExecutionException("synthetic submission failure")
        }
        controller = c.create().start().resume().visible()
        val activity = c.get()
        compose.runOnUiThread { c.windowFocusChanged(true) }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
        val control = requireNotNull(ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(activity, "updateCheckControl"))
        val window = requireNotNull(activity.window.decorView.windowToken)
        assertTrue("download action is owned by the actual focused window", control.isStableMode() &&
            control.view.isAttachedToWindow && control.view.windowToken === window && control.composeView.windowToken === window)
        val scroll = generateSequence(control.view.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().first()
        val button = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
        compose.runOnUiThread {
            val at = IntArray(2); scroll.getLocationInWindow(at)
            val delta = kotlin.math.ceil(button.positionInWindow.y + button.size.height -
                (at[1] + scroll.height - scroll.paddingBottom - 60f)).toInt()
            if (delta > 0) scroll.scrollBy(0, delta)
        }
        compose.waitForIdle()
        val selectedY = scroll.scrollY
        compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled().performClick()
        await { submitted.get() != null && stage(activity) == "AVAILABLE" &&
            compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val old = requireNotNull(submitted.get())
        assertFalse("failed submission immediately invalidated its attempt", UpdateDownloadAttempt.isCurrent(old))
        assertNull("failed submission cleared the Activity attempt", ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
        val row = ReflectionHelpers.getField<View>(activity, "updateRowHost")
        assertSame("failure retains the same viewport", scroll,
            generateSequence(row.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().first())
        assertEquals("failure does not reset the user's viewport", selectedY, scroll.scrollY)
        var moves = 0
        while (!bothFit(scroll) && moves < 24) {
            val before = scroll.scrollY
            val result = wheel(activity, scroll, -1f)
            assertTrue("decor accepts the wheel", result.first)
            assertTrue("wheel moves toward download", result.second > before)
            moves++
        }
        assertTrue("user can reach the download and feedback", bothFit(scroll))
        val trigger = compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode()
        val error = compose.onNodeWithTag("update_download_feedback", useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(activity.getString(R.string.update_failed)).fetchSemanticsNode()
        assertTrue("feedback appears below its triggering action",
            error.positionInWindow.y >= trigger.positionInWindow.y + trigger.size.height - .5f)
        activity.updateDownloadWorker = { workers.add(it) }
        compose.onNodeWithTag("update_download_action").performClick()
        await { workers.size == 1 && stage(activity) == "DOWNLOADING" }
        val retry = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
        assertNotSame("retry uses a new token", old, retry)
        assertTrue("retry starts exactly one new worker with a current token", UpdateDownloadAttempt.isCurrent(retry))
        assertEquals("old feedback is retired", 0,
            compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test @Config(qualifiers = "en-w320dp-h480dp", shadows = [SyntheticNetwork::class])
    fun acceptedFailureIsManuallyReachableAndRetryThenChannelChangeRetireOldAttempts() {
        val apkBytes = "synthetic apk bytes".toByteArray()
        val wrongDigest = "0".repeat(64)
        assertNotEquals(wrongDigest, UpdateChecksums.sha256Hex(ByteArrayInputStream(apkBytes)))
        val checksumBytes = "$wrongDigest  ${release.apkName}\n".toByteArray()
        assertEquals(wrongDigest, UpdateChecksums.parse(checksumBytes.toString(Charsets.UTF_8))[release.apkName])
        val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val shadowConnectivity = shadowOf(connectivity)
        shadowConnectivity.clearAllNetworks()
        val network = ShadowNetwork.newInstance(9372)
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowConnectivity.addNetwork(network, info)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowConnectivity.setNetworkCapabilities(network, capabilities)
        SyntheticNetwork.factory = { url ->
            when (url.toString()) {
                release.checksumsUrl -> { opened.add("checksums"); http(url, checksumBytes) }
                release.apkUrl -> { opened.add("apk"); http(url, apkBytes) }
                else -> error("unexpected request to synthetic network")
            }
        }
        UpdateAvailability.save(app, release)
        val c = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "about"))
        c.get().scheduleOpenUpdateCheck = {}
        c.get().updateDownloadWorker = { workers.add(it) }
        c.get().updateCheckWorker = { checks.add(it) }
        c.get().beforeUpdateDownload = {
            directory.set(it)
            workerEntered.countDown()
            check(workerMayRead.await(30, TimeUnit.SECONDS)) { "worker gate timed out" }
        }
        controller = c.create().start().resume().visible()
        val activity = c.get()
        compose.runOnUiThread { c.windowFocusChanged(true) }
        await { activity.hasWindowFocus() && compose.onAllNodes(hasTestTag("update_download_action")).fetchSemanticsNodes().size == 1 }
        val control = requireNotNull(ReflectionHelpers.getField<A2uiUpdateCheckActionView?>(activity, "updateCheckControl"))
        val token = requireNotNull(activity.window.decorView.windowToken)
        assertTrue("actual SDK host is stable and shares the focused Activity window", control.isStableMode() &&
            control.view.isAttachedToWindow && control.view.windowToken === token && control.composeView.windowToken === token)
        val scroll = generateSequence(control.view.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().first()
        val node = compose.onNodeWithTag("update_download_action").fetchSemanticsNode()
        compose.runOnUiThread {
            val at = IntArray(2); scroll.getLocationInWindow(at)
            val delta = kotlin.math.ceil(node.positionInWindow.y + node.size.height -
                (at[1] + scroll.height - scroll.paddingBottom - 60f)).toInt()
            if (delta > 0) scroll.scrollBy(0, delta)
        }
        compose.waitForIdle()
        val beforeClick = scroll.scrollY
        assertTrue("fixture: download begins below the top", beforeClick > 0)
        compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled().performClick()
        await { workers.size == 1 && stage(activity) == "DOWNLOADING" }
        val first = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
        assertTrue("accepted first worker owns its token", UpdateDownloadAttempt.isCurrent(first))
        val firstHost = ReflectionHelpers.getField<View>(activity, "updateRowHost")
        val currentScroll = generateSequence(firstHost.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().first()
        assertSame("starting download retains the actual viewport", scroll, currentScroll)
        assertEquals("starting download does not reset the user viewport", beforeClick, scroll.scrollY)
        compose.onNodeWithTag("update-channel-action").assertIsNotEnabled()
        worker = Thread({ try { workers[0].run() } finally { workerDone.countDown() } }, "manual-first-fixture").apply { start() }
        assertTrue("actual first worker reaches its gate", workerEntered.await(5, TimeUnit.SECONDS))
        assertTrue("user moves the real viewport before worker completion", wheelToTop(activity, scroll) > 0)
        val selectedY = scroll.scrollY
        workerMayRead.countDown()
        await { workerDone.count == 0L }
        assertTrue("the first worker finished", workerDone.await(1, TimeUnit.SECONDS))
        assertEquals(listOf("checksums", "apk"), opened.toList())
        assertTrue("the real worker reached a checksum mismatch", ShadowLog.getLogsForTag("DiPlay-Update").any {
            it.msg == "update download failed" && it.throwable?.message?.startsWith("Checksum mismatch") == true
        })
        assertFalse("first failed download removed its partial directory", requireNotNull(directory.get()).exists())
        await { compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val afterHost = ReflectionHelpers.getField<View>(activity, "updateRowHost")
        assertSame("failure preserves the same viewport", scroll,
            generateSequence(afterHost.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().first())
        assertEquals("failure does not undo the user's viewport", selectedY, scroll.scrollY)
        shadowOf(Looper.getMainLooper()).idleFor(1_600, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        assertEquals("late row-height release does not reset the user's viewport", selectedY, scroll.scrollY)
        compose.onNodeWithTag("update-channel-action").assertIsEnabled()

        assertFalse("fixture: the trigger and error require a user scroll", bothFit(scroll))
        var downMoves = 0
        while (!bothFit(scroll) && downMoves < 24) {
            val before = scroll.scrollY
            val result = wheel(activity, scroll, -1f)
            assertTrue("decor accepts wheel toward the download", result.first)
            assertTrue("wheel actually moves toward download", result.second > before)
            downMoves++
        }
        assertTrue("the user actually scrolled toward the failure", downMoves > 0)
        assertTrue("the user can scroll to both the trigger and its error", bothFit(scroll))
        val trigger = compose.onNodeWithTag("update_download_action").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode()
        val error = compose.onNodeWithTag("update_download_feedback", useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(activity.getString(R.string.update_failed)).fetchSemanticsNode()
        assertTrue("failure is below its triggering download action",
            error.positionInWindow.y >= trigger.positionInWindow.y + trigger.size.height - .5f)
        compose.onNodeWithTag("update_download_action").performClick()
        await { workers.size == 2 && stage(activity) == "DOWNLOADING" }
        val second = requireNotNull(ReflectionHelpers.getField<UpdateDownloadAttempt.Token?>(activity, "updateDownloadAttempt"))
        assertNotSame("retry owns a new attempt", first, second)
        assertFalse("retry retired the prior attempt", UpdateDownloadAttempt.isCurrent(first))
        assertTrue("retry attempt is current", UpdateDownloadAttempt.isCurrent(second))
        compose.onNodeWithTag("update-channel-action").assertIsNotEnabled()
        assertEquals("old error is gone while retry runs", 0,
            compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes().size)
        val retryDone = CountDownLatch(1)
        worker = Thread({ try { workers[1].run() } finally { retryDone.countDown() } }, "manual-retry-fixture").apply { start() }
        await { retryDone.count == 0L }
        assertTrue("retry worker finishes", retryDone.await(1, TimeUnit.SECONDS))
        assertEquals("both workers consumed only the synthetic checksum and APK responses",
            listOf("checksums", "apk", "checksums", "apk"), opened.toList())
        assertEquals("both real workers reached checksum mismatch", 2, ShadowLog.getLogsForTag("DiPlay-Update").count {
            it.msg == "update download failed" && it.throwable?.message?.startsWith("Checksum mismatch") == true
        })
        assertFalse("retry failure removed its partial directory", requireNotNull(directory.get()).exists())
        await { compose.onAllNodes(hasTestTag("update_download_feedback"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-action").assertIsEnabled()
        wheelToTop(activity, scroll)
        // The introductory card may put the channel just below a short viewport.
        // Reach it using the same routed wheel that a user can use on the page.
        var moves = 0
        while (!compose.onNodeWithTag("update-channel-action").isDisplayed() && moves++ < 24) {
            val before = scroll.scrollY
            val result = wheel(activity, scroll, -1f)
            assertTrue("decor accepts wheel moving toward the channel", result.first)
            assertTrue("wheel moves the viewport toward the channel", result.second > before)
        }
        compose.onNodeWithTag("update-channel-action").assertIsDisplayed().performClick()
        await { compose.onAllNodes(hasTestTag("update-channel-BETA")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("update-channel-BETA").performClick()
        await { UpdateAvailability.channel(app) == UpdateChannel.BETA && checks.size == 1 }
        assertFalse("switching channel retires the previously accepted attempt", UpdateDownloadAttempt.isCurrent(second))
        assertEquals("no third download worker is started", 2, workers.size)
    }
}
