package com.shilapi.xcertplay.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UpdateCatalogTest {
    @org.junit.Before fun retainedHeadUnitProfile() { com.shilapi.xcertplay.useHeadUnitMode() }

    private val releaseJson = """
        [
          {
            "tag_name": "v0.2.15",
            "draft": true,
            "prerelease": false,
            "assets": [
              {"name": "DiPlay-0.2.15.apk", "browser_download_url": "https://github.com/uJZk/TiPlay/releases/download/v0.2.15/DiPlay-0.2.15.apk"},
              {"name": "SHA256SUMS.txt", "browser_download_url": "https://github.com/uJZk/TiPlay/releases/download/v0.2.15/SHA256SUMS.txt"}
            ]
          },
          {
            "tag_name": "v0.2.14",
            "draft": false,
            "prerelease": true,
            "assets": [
              {"name": "DiPlay-0.2.14.apk", "browser_download_url": "https://github.com/uJZk/TiPlay/releases/download/v0.2.14/DiPlay-0.2.14.apk"},
              {"name": "SHA256SUMS.txt", "browser_download_url": "https://github.com/uJZk/TiPlay/releases/download/v0.2.14/SHA256SUMS.txt"}
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun skipsDraftsAndReturnsTheFirstPublishedRelease() {
        val release = UpdateCatalog.parse(releaseJson)
        assertEquals("v0.2.14", release?.tagName)
        assertEquals("DiPlay-0.2.14.apk", release?.apkName)
        assertEquals(
            "https://github.com/uJZk/TiPlay/releases/download/v0.2.14/DiPlay-0.2.14.apk",
            release?.apkUrl,
        )
        assertEquals(
            "https://github.com/uJZk/TiPlay/releases/download/v0.2.14/SHA256SUMS.txt",
            release?.checksumsUrl,
        )
    }

    @Test(expected = java.io.IOException::class)
    fun incompleteLatestReleaseFailsWithoutAnApkAsset() {
        val json = """
            [
              {"tag_name": "v0.2.14", "draft": false, "prerelease": false, "assets": [
                {"name": "source.zip", "browser_download_url": "https://example.com/source.zip"}
              ]}
            ]
        """.trimIndent()
        UpdateCatalog.parse(json)
    }

    @Test(expected = java.io.IOException::class)
    fun incompleteLatestReleaseFailsWithoutChecksums() {
        val json = """
            [
              {"tag_name": "v0.2.14", "draft": false, "prerelease": false, "assets": [
                {"name": "DiPlay-0.2.14.apk", "browser_download_url": "https://example.com/DiPlay-0.2.14.apk"}
              ]}
            ]
        """.trimIndent()
        UpdateCatalog.parse(json)
    }

    @Test
    fun returnsNullForAnEmptyReleaseList() {
        assertNull(UpdateCatalog.parse("[]"))
    }

    private fun entry(tag: String, prerelease: Boolean, assets: Boolean = true): String {
        val base = "https://github.com/uJZk/TiPlay/releases/download/$tag"
        val items = if (assets) """[{"name":"TiPlay.apk","browser_download_url":"$base/TiPlay.apk"},{"name":"SHA256SUMS.txt","browser_download_url":"$base/SHA256SUMS.txt"}]""" else "[]"
        return """{"tag_name":"$tag","draft":false,"prerelease":$prerelease,"assets":$items}"""
    }

    @Test fun missingOrMalformedReleaseFlagsCannotBeTreatedAsStable() {
        val valid = org.json.JSONObject(entry("v1.0.0", false))
        for (key in listOf("draft", "prerelease")) {
            for (bad in listOf(null, org.json.JSONObject.NULL, "false", 0)) {
                val altered = org.json.JSONObject(valid.toString())
                if (bad == null) altered.remove(key) else altered.put(key, bad)
                org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                    UpdateCatalog.parse(org.json.JSONArray().put(altered).toString(), UpdateChannel.STABLE)
                }
            }
        }
    }

    @Test fun releaseAssetMustStayWithinTheExpectedGithubRelease() {
        val valid = org.json.JSONObject(entry("v1.0.0", false))
        val cases = listOf(
            "../../outside.apk" to "https://github.com/uJZk/TiPlay/releases/download/v1.0.0/../../outside.apk",
            "subdir/app.apk" to "https://github.com/uJZk/TiPlay/releases/download/v1.0.0/subdir/app.apk",
            "app.apk" to "http://github.com/uJZk/TiPlay/releases/download/v1.0.0/app.apk",
            "app.apk" to "https://evil.example/uJZk/TiPlay/releases/download/v1.0.0/app.apk",
            "app.apk" to "https://github.com/other/TiPlay/releases/download/v1.0.0/app.apk",
            "app.apk" to "https://github.com/uJZk/TiPlay/releases/download/v1.0.1/app.apk",
            "app.apk" to "https://github.com/uJZk/TiPlay/releases/download/v1.0.0/other.apk",
            "app.apk" to "https://github.com/uJZk/TiPlay/releases/download/v1.0.0/app.apk?token=1",
        )
        for ((name, url) in cases) {
            val altered = org.json.JSONObject(valid.toString())
            altered.getJSONArray("assets").getJSONObject(0).put("name", name).put("browser_download_url", url)
            org.junit.Assert.assertThrows("$name: $url", java.io.IOException::class.java) {
                UpdateCatalog.parse(org.json.JSONArray().put(altered).toString())
            }
        }
    }

    @Test fun checksumUrlMustAlsoBelongToTheExpectedRelease() {
        val altered = org.json.JSONObject(entry("v1.0.0", false))
        altered.getJSONArray("assets").getJSONObject(1).put("browser_download_url", "https://example.com/SHA256SUMS.txt")
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            UpdateCatalog.parse(org.json.JSONArray().put(altered).toString())
        }
    }

    @Test fun channelAndSemanticVersionDetermineTheNewestRelease() {
        val json = "[" + listOf(entry("v1.0.0-beta.9", true), entry("v0.9.0", false),
            entry("v1.0.0-beta.10", true), entry("v1.0.0-beta.2", true)).joinToString() + "]"
        assertEquals("v1.0.0-beta.10", UpdateCatalog.parse(json, UpdateChannel.BETA)?.tagName)
        assertEquals("v0.9.0", UpdateCatalog.parse(json, UpdateChannel.STABLE)?.tagName)
    }

    @Test fun incompleteHistoricalReleasesDoNotHideTheNewestUsableRelease() {
        val json = "[" + listOf(entry("v1.0.0", false), entry("v0.9.0", false, false)).joinToString() + "]"
        assertEquals("v1.0.0", UpdateCatalog.parse(json, UpdateChannel.STABLE)?.tagName)
    }

    @Test(expected = java.io.IOException::class)
    fun incompleteNewerReleaseCannotBeReportedAsAnOlderAvailableVersion() {
        val json = "[" + listOf(entry("v0.9.0", false), entry("v1.0.0", false, false)).joinToString() + "]"
        UpdateCatalog.parse(json, UpdateChannel.STABLE)
    }


    @Test fun unrelatedNonSemverPrereleaseDoesNotBlockStableChannel() {
        val json = "[" + listOf(entry("experimental-build", true, false), entry("v1.0.0", false)).joinToString() + "]"
        assertEquals("v1.0.0", UpdateCatalog.parse(json, UpdateChannel.STABLE)?.tagName)
    }

    @Test(expected = java.io.IOException::class)
    fun unorderableReleaseInTheSelectedChannelIsNotAssumedOlder() {
        val json = "[" + listOf(entry("experimental-build", true), entry("v1.0.0", false)).joinToString() + "]"
        UpdateCatalog.parse(json, UpdateChannel.BETA)
    }

}
