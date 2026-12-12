package com.shilapi.xcertplay

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en", shadows = [FileProviderPathTestShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticExportUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun missingPickerSavesAReportWithPathAndFolderActions() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "settings").putExtra(CarPlaySettingsNavigation.MENU, true)).setup().visible()
        val activity = controller.get()
        val context = activity.applicationContext
        val authority = "${context.packageName}.diagnostic-reports"
        val info = context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        ShadowContentResolver.registerProviderInternal(authority, DiagnosticReportProvider().apply { attachInfo(context, info) })
        val missingPicker = object : ActivityResultLauncher<String>() {
            override fun launch(input: String, options: ActivityOptionsCompat?) { throw ActivityNotFoundException("No DocumentsUI") }
            override fun unregister() = Unit
            override fun getContract() = androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
        }
        ReflectionHelpers.setField(activity, "export", missingPicker)
        try {
            compose.runOnUiThread { ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseReportDestination") }
            compose.waitUntil(8_000) { shadowOf(Looper.getMainLooper()).idle(); ShadowDialog.getShownDialogs().any { it.isShowing } }
            val saved = ShadowDialog.getShownDialogs().last { it.isShowing }
            val decor = requireNotNull(saved.window).decorView
            compose.runOnUiThread {
                val root = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(decor, "getViewRootImpl"))
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
            compose.waitUntil(8_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("diagnostic-result-path"), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            val reports = File(context.getExternalFilesDir(null)!!, "diagnostic-reports")
            val file = reports.listFiles()!!.single()
            assertTrue(file.name.endsWith(".txt"))
            val path = compose.onNodeWithTag("diagnostic-result-path", useUnmergedTree = true).fetchSemanticsNode()
            assertTrue(path.config.toString().contains(file.absolutePath))
            assertTrue(file.readText().contains("Android 9 / API 28"))
            for (action in listOf("copy", "folder", "close"))
                assertEquals(1, compose.onAllNodes(hasTestTag("diagnostic-result-$action"), useUnmergedTree = true).fetchSemanticsNodes().size)
            compose.onNodeWithTag("diagnostic-result-close", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(8_000) { shadowOf(Looper.getMainLooper()).idle(); !saved.isShowing }
        } finally { compose.runOnUiThread { controller.pause().stop().destroy() } }
    }
}
