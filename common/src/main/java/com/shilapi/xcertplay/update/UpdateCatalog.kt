package com.shilapi.xcertplay.update

import java.io.IOException
import java.net.URI
import org.json.JSONObject
import org.json.JSONArray

internal enum class UpdateChannel { STABLE, BETA }

internal data class UpdateRelease(
    val tagName: String,
    val apkName: String,
    val apkUrl: String,
    val checksumsUrl: String,
)

internal object UpdateCatalog {
    internal const val CHECKSUMS_FILE = "SHA256SUMS.txt"

    /** Select by version, not GitHub publication order. Incomplete releases are not a clean check. */
    internal fun parse(json: String, channel: UpdateChannel = UpdateChannel.BETA): UpdateRelease? {
        val releases = JSONArray(json)
        var newestTag: String? = null
        var newest: UpdateRelease? = null
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: throw IOException("Invalid release entry")
            val draft = release.strictBoolean("draft")
            val prerelease = release.strictBoolean("prerelease")
            if (draft) continue
            // Excluded GitHub prereleases cannot affect the stable-channel result,
            // even if their historical tags are not semantic versions.
            if (channel == UpdateChannel.STABLE && prerelease) continue
            val tag = release.optString("tag_name")
            if (UpdateVersion.compare(tag, tag) == null) throw IOException("Invalid release version")
            if (channel == UpdateChannel.STABLE && UpdateVersion.isPrerelease(tag)) continue
            if (newestTag != null && requireNotNull(UpdateVersion.compare(tag, newestTag)) <= 0) continue
            newestTag = tag
            val assets = release.optJSONArray("assets")
            var apkName = ""
            var apkUrl = ""
            var checksumsUrl = ""
            for (assetIndex in 0 until (assets?.length() ?: 0)) {
                val asset = assets?.optJSONObject(assetIndex) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk")) { apkName = name; apkUrl = url }
                if (name.equals(CHECKSUMS_FILE, ignoreCase = true)) checksumsUrl = url
            }
            newest = if (apkUrl.isEmpty() || checksumsUrl.isEmpty()) null
                else UpdateRelease(tag, apkName, apkUrl, checksumsUrl)
        }
        if (newestTag != null && newest == null) throw IOException("Release assets unavailable")
        newest?.let { selected ->
            if (!safeAssetName(selected.apkName) ||
                !isReleaseAssetUrl(selected.apkUrl, selected.tagName, selected.apkName) ||
                !isReleaseAssetUrl(selected.checksumsUrl, selected.tagName, CHECKSUMS_FILE, ignoreCase = true)) {
                throw IOException("Invalid release asset")
            }
        }
        return newest
    }

    private fun JSONObject.strictBoolean(name: String): Boolean =
        opt(name) as? Boolean ?: throw IOException("Invalid release $name")

    private fun safeAssetName(name: String): Boolean = name.isNotEmpty() && name.length <= 255 &&
        !name.startsWith('.') && name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun isReleaseAssetUrl(value: String, tag: String, name: String, ignoreCase: Boolean = false): Boolean = runCatching {
        val uri = URI(value)
        val prefix = "/uJZk/TiPlay/releases/download/$tag/"
        uri.scheme.equals("https", ignoreCase = true) && uri.host.equals("github.com", ignoreCase = true) &&
            uri.port == -1 && uri.userInfo == null && uri.query == null && uri.fragment == null &&
            uri.path.startsWith(prefix) && uri.path.substring(prefix.length).equals(name, ignoreCase = ignoreCase)
    }.getOrDefault(false)
}
