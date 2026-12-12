package com.shilapi.xcertplay.update

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UpdateReleaseLookupTest {
    private fun connection(url: URL, body: String): HttpURLConnection = object : HttpURLConnection(url) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
    }

    private fun release(tag: String) = """{"tag_name":"$tag","draft":false,"prerelease":false,"assets":[{"name":"TiPlay.apk","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/$tag/TiPlay.apk"},{"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/uJZk/TiPlay/releases/download/$tag/SHA256SUMS.txt"}]}"""

    @Test fun searchesAdditionalPagesBeforePickingTheHighestVersion() {
        val requests = mutableListOf<Int>()
        val result = UpdateReleaseLookup.latest("0.1.0", "test", openConnection = { url ->
            val page = url.query.substringAfterLast("page=").substringBefore('&').toInt()
            requests.add(page)
            val body = if (page == 1) List(100) { release("1.0.0") }.joinToString(",", "[", "]")
                       else "[${release("2.0.0")}]"
            connection(url, body)
        }, channel = UpdateChannel.STABLE)
        assertEquals(listOf(1, 2), requests)
        assertEquals("2.0.0", result?.tagName)
    }

    @Test fun aTruncatedCatalogFailsRatherThanReportingNoUpdate() {
        var pages = 0
        try {
            UpdateReleaseLookup.latest("2.0.0", "test", openConnection = { url ->
                pages++
                connection(url, List(100) { release("1.0.0") }.joinToString(",", "[", "]"))
            })
            throw AssertionError("A full final page is not a complete catalog")
        } catch (_: IOException) {
            assertEquals(5, pages)
        }
    }
}
