package com.shilapi.xcertplay.update

import java.io.IOException
import java.net.URL
import java.net.URLConnection
import org.json.JSONArray

internal object UpdateReleaseLookup {
    private const val PAGE_SIZE = 100
    private const val MAX_PAGES = 5

    fun latest(
        installedVersion: String,
        userAgent: String,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        channel: UpdateChannel = UpdateChannel.BETA,
    ): UpdateRelease? {
        val combined = JSONArray()
        for (page in 1..MAX_PAGES) {
            val json = UpdateClient.fetchText(
                "${UpdateClient.RELEASES_URL}&page=$page", "application/vnd.github+json", userAgent, openConnection,
            )
            val entries = JSONArray(json)
            for (index in 0 until entries.length()) combined.put(entries.get(index))
            if (entries.length() < PAGE_SIZE) {
                val release = UpdateCatalog.parse(combined.toString(), channel) ?: return null
                return release.takeIf { UpdateVersion.isNewer(it.tagName, installedVersion) }
            }
        }
        // A capped response is incomplete, so absence of an update is unknown.
        throw IOException("Release catalog exceeds page limit")
    }
}
