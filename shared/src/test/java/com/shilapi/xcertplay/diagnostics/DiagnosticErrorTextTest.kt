package com.shilapi.xcertplay.diagnostics

import org.junit.Assert.*
import org.junit.Test

class DiagnosticErrorTextTest {
    @Test fun nestedFailuresRetainTheirCauseWithoutResourceSecretsOrUnboundedMessages() {
        val failure = java.io.IOException("resource failed https://private.example/media?token=private-secret",
            java.util.concurrent.ExecutionException(java.net.SocketTimeoutException("read timed out\r\n192.168.49.1:7000")))
        val text = DiagnosticErrorText.describe(failure)
        assertTrue(text, text.contains("IOException:resource failed [url]"))
        assertTrue(text, text.contains("ExecutionException"))
        assertTrue(text, text.contains("SocketTimeoutException:read timed out"))
        assertFalse(text, text.contains("private"))
        assertFalse(text, text.contains("192.168"))
        assertFalse(text, text.contains('\n'))
        assertEquals("IOException<-ExecutionException<-SocketTimeoutException", DiagnosticErrorText.types(failure))
        assertEquals("none", DiagnosticErrorText.describe(null))
        assertTrue(DiagnosticErrorText.describe(RuntimeException("x".repeat(10_000))).length <= 700)
    }

    @Test fun cyclicAndBrokenThrowableAccessorsDoNotBreakDiagnosticCollection() {
        val cyclic = object : RuntimeException() { override val cause: Throwable get() = this }
        assertTrue(DiagnosticErrorText.describe(cyclic).endsWith("[cause-cycle]"))
        val broken = object : RuntimeException() {
            override val message: String get() = error("unavailable")
            override val cause: Throwable get() = error("unavailable")
        }
        assertEquals("OTHER", DiagnosticErrorText.describe(broken))
        assertEquals("OTHER", DiagnosticErrorText.types(broken))
    }

    @Test fun usefulFailureWordingSurvivesAsOneBoundedLine() {
        assertEquals("play() failed because the user did not interact with the document first.",
            DiagnosticErrorText.sanitize("play() failed because the user did not interact with the document first."))
        assertEquals("解码失败：没有可用的视频轨道", DiagnosticErrorText.sanitize("解码失败：没有可用的视频轨道"))
        assertEquals("decode failed next frame", DiagnosticErrorText.sanitize("decode failed\r\n\t next frame"))
        assertEquals("decode failed next frame", DiagnosticErrorText.sanitize("decode failed\u2028next\u2029frame"))
        assertEquals("", DiagnosticErrorText.sanitize(null))
        assertEquals("[message omitted: too long]", DiagnosticErrorText.sanitize("x".repeat(4_097)))
    }

    @Test fun resourceLocationsAndHeadersNeverSurviveIntoTheErrorText() {
        val messages = listOf(
            "Failed to load https://private.example/video?token=credential-one",
            "Failed to load mlhls://private.example/video",
            "Failed to load https%3A%2F%2Fprivate.example%2Fvideo",
            "Failed to load blob:https://private.example/id data:video/mp4;base64,credential-one",
            "Failed to load /airplay-resource?c=credential-one&s=session-one segments/master.m3u8?token=credential-one",
            "Failed request\r\nAuthorization: Bearer credential-one\r\nDecode failed",
            "Failed request Cookie: session=session-one; token=credential-one",
            "Failed request Basic credential-one",
        )
        messages.forEach { message ->
            val filtered = DiagnosticErrorText.sanitize(message)
            assertTrue(filtered, filtered.contains("Failed"))
            listOf("private.example", "credential-one", "session-one", "master.m3u8", "airplay-resource").forEach {
                assertFalse(filtered, filtered.contains(it))
            }
        }
    }

    @Test fun quotedCredentialsAndPairingValuesAreRemovedWithoutDiscardingTheFailure() {
        val filtered = DiagnosticErrorText.sanitize("""Invalid request {"token":"credential one", "sessionID":"session-one", "password":"credential\"tail"} pairing code "123 456" pairing_record='private record'; code=9876""")
        assertTrue(filtered, filtered.startsWith("Invalid request"))
        listOf("credential one", "session-one", "credential", "tail", "123", "456", "private record", "9876").forEach {
            assertFalse(filtered, filtered.contains(it))
        }
        assertFalse(DiagnosticErrorText.sanitize("Invalid token=\"unfinished-secret").contains("unfinished-secret"))
    }

    @Test fun addressesAndPairingIdentifiersAreRemoved() {
        val filtered = DiagnosticErrorText.sanitize("Connection refused 192.168.49.1:7000 [::1]:8080 fe80::1234%wlan0 C0:A6:00:29:58:0A C0-A6-00-29-58-0A 12345678-1234-1234-1234-123456789abc 0123456789abcdef0123456789abcdef")
        assertTrue(filtered.startsWith("Connection refused"))
        listOf("192.168", "::1", "fe80", "C0:A6", "C0-A6", "12345678", "012345").forEach {
            assertFalse(filtered, filtered.contains(it))
        }
    }

    @Test fun nativeWebrtcFailuresNeverExposeIcePasswordsOrDescriptionsOfNetworkCandidates() {
        val values = listOf(
            "Failed to set remote description: invalid a=ice-pwd:short-secret-value",
            "Failed to parse a=ice-ufrag:short-secret-value",
            "Failed to parse a=fingerprint:sha-256 01:23:45:67:89:ab:cd:ef",
            "Failed to parse a=candidate:123 1 udp 99 private-host.local 5000 typ host",
        )
        values.forEach { message ->
            val safe = DiagnosticErrorText.sanitize(message)
            assertTrue(safe, safe.startsWith("Failed"))
            assertTrue(safe, safe.contains("[webrtc-identity]"))
            listOf("short-secret", "01:23", "private-host", "5000").forEach { assertFalse(safe, safe.contains(it)) }
        }
    }

    @Test fun localPathsAreRemovedEvenWhenTheyContainSpacesAndNoQuery() {
        val messages = listOf(
            "open failed /storage/emulated/0/Movies/Alice Private/video.mp4: ENOSPC",
            "open failed /data/user/0/com.example/files/diagnostics.txt",
            "load failed /airplay-resource/AlicePrivate/video.m3u8",
            """open failed C:\Users\Alice Private\video.mp4""",
            "open failed \"/My Documents/private/video.mp4\"",
        )
        for (message in messages) {
            val safe = DiagnosticErrorText.sanitize(message)
            assertTrue(safe, safe.contains("[path]"))
            listOf("Alice", "Private", "private", "video.mp4", "m3u8").forEach { assertFalse(safe, safe.contains(it)) }
        }
    }

    @Test fun pathFilteringPreservesNonPathCodecTimesAndProtocolNames() {
        val safe = "codec=H.264/HEVC at=12:34:56 id=42 airplay /info"
        assertEquals(safe, DiagnosticErrorText.sanitize(safe))
    }


    @Test(timeout = 5_000) fun deeplySegmentedPathsDoNotOverflowTheRegexStack() {
        // This remains below sanitize's 4096-character limit and overflowed Java's
        // recursive matcher with the former path expression on a standard JVM stack.
        val input = "open /" + "a/".repeat(2_000) + "x"
        assertTrue(input.length <= 4_096)
        assertEquals("open [path]", DiagnosticErrorText.sanitize(input))
        val longer = "open /" + "a/".repeat(20_000) + "x"
        assertEquals("open [path]", DiagnosticErrorText.redactLocalPaths(longer))
    }

    @Test(timeout = 5_000) fun unclosedLongQuotedInputDoesNotOverflowOrBacktrackRecursively() {
        val input = "open \"/folder name/" + "a/".repeat(20_000) + "x"
        assertEquals("open [path]", DiagnosticErrorText.redactLocalPaths(input))
        assertEquals("open [path]", DiagnosticErrorText.sanitize("open \"/folder name/file name"))
    }

    @Test fun pathBoundariesPreserveProtocolAndCodecText() {
        assertEquals("codec=H.264/HEVC airplay /info", DiagnosticErrorText.redactLocalPaths("codec=H.264/HEVC airplay /info"))
        assertEquals("open [path]", DiagnosticErrorText.redactLocalPaths("open /a/"))
        assertEquals("open [path]", DiagnosticErrorText.redactLocalPaths("open \"/folder name/file.mp4\""))
        assertEquals("open [path]", DiagnosticErrorText.redactLocalPaths("open C:\\Users\\Alice\\file.mp4"))
    }


    @Test(timeout = 5_000) fun longQuotedValuesAndIpv6LikeInputDoNotOverflowSanitize() {
        val quotedToken = "request token=\"" + "x".repeat(3_000)
        val pairingValue = "request pairing code \"" + "x".repeat(3_000)
        val malformedAddress = "request " + "a:".repeat(1_000) + "z"
        assertTrue(quotedToken.length < 4_096 && pairingValue.length < 4_096 && malformedAddress.length < 4_096)
        val token = DiagnosticErrorText.sanitize(quotedToken)
        assertTrue(token, token.contains("token=[redacted]"))
        assertFalse(token, token.contains("xxxxxxxx"))
        val pairing = DiagnosticErrorText.sanitize(pairingValue)
        assertTrue(pairing, pairing.contains("pairing code=[redacted]"))
        assertFalse(pairing, pairing.contains("xxxxxxxx"))
        assertTrue(DiagnosticErrorText.sanitize(malformedAddress).length <= 240)
    }

    @Test fun ipv6CompressionAndRelativeResourcesRemainRedacted() {
        val line = DiagnosticErrorText.sanitize("failed /media/track?code=sample 2001:db8::1 fe80::1234%wlan0 [::1]:8080")
        assertFalse(line, line.contains("media/track"))
        assertFalse(line, line.contains("2001:db8"))
        assertFalse(line, line.contains("fe80::"))
        assertFalse(line, line.contains("::1"))
    }

}
