package com.shilapi.xcertplay.update

import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.core.content.pm.PackageInfoCompat
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.IOException

internal class UpdateApkRejected(@StringRes val reason: Int) : IOException("Update APK is incompatible")

/** Metadata checks only; Android's package installer verifies the APK signature. */
internal object UpdateApkCompatibility {
    fun requireCompatible(packageManager: PackageManager, installedPackage: String, apk: File) {
        val archive = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.path, 0)
        } catch (_: Exception) { null } ?: throw UpdateApkRejected(R.string.settings_update_apk_unreadable)
        if (archive.packageName != installedPackage) throw UpdateApkRejected(R.string.settings_update_apk_wrong_package)
        val installed = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(installedPackage, 0)
        } catch (_: Exception) { throw UpdateApkRejected(R.string.settings_update_apk_unreadable) }
        if (PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
            throw UpdateApkRejected(R.string.settings_update_apk_not_newer)
        }
    }
}
