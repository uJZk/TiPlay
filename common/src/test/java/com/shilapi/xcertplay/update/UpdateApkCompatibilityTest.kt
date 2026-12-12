package com.shilapi.xcertplay.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.shilapi.xcertplay.host.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33])
class UpdateApkCompatibilityTest {
    private val pm = mock(PackageManager::class.java)
    private val file = File("candidate.apk")
    private val app = "com.example.app"

    @Suppress("DEPRECATION")
    private fun info(name: String, version: Int) = PackageInfo().apply { packageName = name; versionCode = version }

    @Before fun installed() {
        @Suppress("DEPRECATION")
        `when`(pm.getPackageInfo(app, 0)).thenReturn(info(app, 87))
    }

    @Suppress("DEPRECATION")
    private fun candidate(info: PackageInfo?) { `when`(pm.getPackageArchiveInfo(file.path, 0)).thenReturn(info) }

    private fun rejected(expected: Int) {
        val error = assertThrows(UpdateApkRejected::class.java) {
            UpdateApkCompatibility.requireCompatible(pm, app, file)
        }
        assertEquals(expected, error.reason)
    }

    @Test fun newerMatchingPackageIsAccepted() {
        candidate(info(app, 88))
        UpdateApkCompatibility.requireCompatible(pm, app, file)
    }

    @Test fun unparseableAndOtherPackageAreRejected() {
        candidate(null)
        rejected(R.string.settings_update_apk_unreadable)
        candidate(info("com.example.other", 88))
        rejected(R.string.settings_update_apk_wrong_package)
    }

    @Test fun sameOrOlderVersionCodeIsRejected() {
        for (version in listOf(87, 86)) {
            candidate(info(app, version))
            rejected(R.string.settings_update_apk_not_newer)
        }
    }

    @Test fun unavailableInstalledMetadataDoesNotPermitInstall() {
        candidate(info(app, 88))
        @Suppress("DEPRECATION")
        `when`(pm.getPackageInfo(app, 0)).thenThrow(PackageManager.NameNotFoundException())
        rejected(R.string.settings_update_apk_unreadable)
    }
}
