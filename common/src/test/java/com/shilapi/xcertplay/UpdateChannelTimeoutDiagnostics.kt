package com.shilapi.xcertplay

import android.content.pm.ApplicationInfo
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateAvailability
import org.robolectric.util.ReflectionHelpers

/** Counts and layout state only; never include arbitrary UI text, paths or model data. */
internal object UpdateChannelTimeoutDiagnostics {
    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(descendants(root.getChildAt(index)))
    }

    private fun state(view: View): String = buildString {
        append(view.javaClass.simpleName)
        append("(attached=").append(view.isAttachedToWindow)
        append(",shown=").append(view.isShown)
        append(",visibility=").append(view.visibility)
        append(",size=").append(view.width).append('x').append(view.height)
        if (view is ViewGroup) append(",children=").append(view.childCount)
        if (view is ComposeView) append(",composed=").append(view.hasComposition)
        append(')')
    }

    fun describe(activity: DiPlayActivity, compose: ComposeTestRule): String {
        val root = activity.window.decorView
        val control = ReflectionHelpers.getField<A2uiUpdateChannelView?>(activity, "updateChannelControl")
        val title = activity.getString(R.string.settings_update_channel)
        val elements = descendants(root).toList()
        val composeNodes = elements.filterIsInstance<ComposeView>().map(::state)
        val buttons = elements.filterIsInstance<Button>()
        val actionMatches = runCatching {
            compose.onAllNodes(hasTestTag("update-channel-action"), useUnmergedTree = true).fetchSemanticsNodes().size
        }.getOrElse { -1 }
        val surface = control?.view
        val ancestors = surface?.let { generateSequence(it as View) { node -> node.parent as? View }.map(::state).toList() }
        val matchingSemantics = runCatching {
            compose.onAllNodes(hasText(title, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size
        }.getOrElse { -1 }
        val page = ReflectionHelpers.getField<String>(activity, "page")
        val debug = (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return "about=${page == "about"} phone=${AirPlayPersistence.isPhoneBrowserMode(activity)} " +
            "debug=$debug updatesSupported=${UpdateAvailability.updatesSupported(activity)} " +
            "finishing=${activity.isFinishing} destroyed=${activity.isDestroyed} " +
            "surfacePresent=${surface != null} channelActionMatches=$actionMatches " +
            "nativeButtonCount=${buttons.size} matchingSemantics=$matchingSemantics " +
            "decor=${state(root)} surfaceAncestors=$ancestors composeViews=$composeNodes"
    }
}
