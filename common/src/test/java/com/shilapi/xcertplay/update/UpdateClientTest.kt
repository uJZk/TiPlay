package com.shilapi.xcertplay.update

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateClientTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var root: String

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        root = "http://${server.address.hostString}:${server.address.port}"
        server.executor = Executors.newSingleThreadExecutor()
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun fetchTextReturnsTheBody() {
        val body = "[{\"tag_name\": \"v0.2.14\"}]"
        server.createContext("/releases") { exchange ->
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        assertEquals(body, UpdateClient.fetchText("$root/releases", "application/vnd.github+json", "DiPlay/test"))
    }

    @Test
    fun fetchTextUsesTheSuppliedNetworkConnectionFactory() {
        server.createContext("/selected-network") { exchange ->
            val bytes = "[]".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val selected = AtomicBoolean()

        UpdateClient.fetchText("$root/selected-network", null, "DiPlay/test") { url ->
            selected.set(true)
            url.openConnection()
        }

        assertTrue(selected.get())
    }

    @Test
    fun fetchTextFailsOnHttpErrors() {
        server.createContext("/releases") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        try {
            UpdateClient.fetchText("$root/releases", null, "DiPlay/test")
            throw AssertionError("expected an IOException")
        } catch (expected: java.io.IOException) {
            assertTrue(expected.message!!.contains("403"))
        }
    }

    @Test
    fun downloadWritesTheFileAndReportsProgress() {
        val payload = ByteArray(200 * 1024) { (it % 251).toByte() }
        server.createContext("/apk") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        val destination = File(temporaryFolder.root, "update/DiPlay.apk")
        val reports = mutableListOf<Pair<Long, Long?>>()
        UpdateClient.download("$root/apk", destination) { written, total -> reports.add(written to total) }
        assertEquals(payload.toList(), destination.readBytes().toList())
        assertEquals(payload.size.toLong(), reports.last().first)
        assertEquals(payload.size.toLong(), reports.last().second)
    }

    @Test
    fun downloadUsesTheSuppliedNetworkConnectionFactory() {
        val payload = "download through selected network".toByteArray()
        server.createContext("/selected-download") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        val selected = AtomicBoolean()
        val destination = File(temporaryFolder.root, "selected.apk")
        UpdateClient.download("$root/selected-download", destination, { url ->
            selected.set(true)
            url.openConnection()
        }) { _, _ -> }
        assertTrue(selected.get())
        assertEquals(payload.toList(), destination.readBytes().toList())
    }

    @Test
    fun failedDownloadsLeaveNoPartialFile() {
        server.createContext("/apk") { exchange ->
            exchange.sendResponseHeaders(200, 1024L)
            exchange.responseBody.use { it.write(ByteArray(16)) }
            exchange.close()
        }
        val destination = File(temporaryFolder.root, "update/DiPlay.apk")
        try {
            UpdateClient.download("$root/apk", destination) { _, _ -> }
            throw AssertionError("expected an IOException")
        } catch (expected: java.io.IOException) {
            assertTrue(!destination.exists())
        }
    }

    @Test
    fun downloadLimitAllowsExactBoundaryWithUnknownLength() {
        val destination = File(temporaryFolder.root, "exact.apk")
        val payload = ByteArray(16) { it.toByte() }
        val connection = syntheticConnection(payload, -1)
        UpdateClient.download("https://example.test/apk", destination, { connection }, 16) { _, _ -> }
        assertEquals(payload.toList(), destination.readBytes().toList())
    }

    @Test
    fun downloadLimitRejectsUnknownAndUnderreportedLengthAndDeletesPartialFile() {
        for (declared in listOf(-1L, 8L)) {
            val destination = File(temporaryFolder.root, "over-$declared.apk")
            val connection = syntheticConnection(ByteArray(17), declared)
            try {
                UpdateClient.download("https://example.test/apk", destination, { connection }, 16) { _, _ -> }
                throw AssertionError("expected oversized download to fail")
            } catch (expected: java.io.IOException) {
                assertTrue(expected.message!!.contains("too large"))
                assertTrue(!destination.exists())
            }
        }
    }

    @Test
    fun downloadLimitRejectsOversizedDeclaredLengthBeforeOpeningBody() {
        val destination = File(temporaryFolder.root, "declared-oversized.apk")
        val bodyOpened = AtomicBoolean()
        val connection = syntheticConnection(ByteArray(1), 17, bodyOpened)
        try {
            UpdateClient.download("https://example.test/apk", destination, { connection }, 16) { _, _ -> }
            throw AssertionError("expected oversized declared length to fail")
        } catch (expected: java.io.IOException) {
            assertTrue(expected.message!!.contains("too large"))
            assertTrue(!bodyOpened.get())
            assertTrue(!destination.exists())
        }
    }

    @Test
    fun downloadLimitReadsAtMostOneByteBeyondTheLimit() {
        val destination = File(temporaryFolder.root, "bounded-read.apk")
        val bytesRead = java.util.concurrent.atomic.AtomicInteger()
        val connection = syntheticConnection(ByteArray(200), -1, bytesRead = bytesRead)
        try {
            UpdateClient.download("https://example.test/apk", destination, { connection }, 16) { _, _ -> }
            throw AssertionError("expected oversized body to fail")
        } catch (expected: java.io.IOException) {
            assertEquals(17, bytesRead.get())
            assertTrue(!destination.exists())
        }
    }

    private fun syntheticConnection(payload: ByteArray, declared: Long,
                                    bodyOpened: AtomicBoolean = AtomicBoolean(),
                                    bytesRead: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger()): java.net.HttpURLConnection =
        object : java.net.HttpURLConnection(java.net.URL("https://example.test/apk")) {
            override fun getResponseCode() = 200
            override fun getContentLengthLong() = declared
            override fun getInputStream(): java.io.InputStream {
                bodyOpened.set(true)
                return object : java.io.ByteArrayInputStream(payload) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val read = super.read(buffer, offset, length)
                        if (read > 0) bytesRead.addAndGet(read)
                        return read
                    }
                }
            }
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun connect() = Unit
        }
}
