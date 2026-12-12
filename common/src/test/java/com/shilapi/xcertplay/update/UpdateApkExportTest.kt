package com.shilapi.xcertplay.update

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Android 9 and older have no MediaStore Downloads, so the copy goes to the app's external files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateApkExportTest {
    @org.junit.Before fun retainedHeadUnitProfile() { com.shilapi.xcertplay.useHeadUnitMode() }

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test fun copiesTheApkWithoutRemovingExistingExports() {
        val directory = File(context.getExternalFilesDir(null), "update").apply { mkdirs() }
        File(directory, "DiPlay-0.2.14.apk").writeText("old")
        val apk = File(context.cacheDir, "DiPlay-0.2.15.apk").apply { writeText("new") }

        val saved = UpdateApkExport.copy(context, apk)!!
        val path = saved.path

        assertEquals(directory.canonicalFile, File(path).parentFile.canonicalFile)
        assertTrue(File(path).name.startsWith("DiPlay-0.2.15-"))
        assertEquals("new", File(path).readText())
        assertNull(saved.uri)
        assertTrue(File(directory, "DiPlay-0.2.14.apk").exists())
        assertTrue(apk.exists())
    }
}
