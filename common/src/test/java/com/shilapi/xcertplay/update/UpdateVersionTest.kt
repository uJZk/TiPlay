package com.shilapi.xcertplay.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVersionTest {
    @Test
    fun newerTagIsAnUpdate() {
        assertTrue(UpdateVersion.isNewer("v0.2.15", "0.2.14"))
    }

    @Test
    fun sameVersionIsNotAnUpdate() {
        assertFalse(UpdateVersion.isNewer("0.2.14", "0.2.14"))
    }

    @Test
    fun olderTagIsIgnored() {
        assertFalse(UpdateVersion.isNewer("v0.2.13", "0.2.14"))
    }

    @Test
    fun numericFieldsCompareLeftToRight() {
        assertTrue(UpdateVersion.isNewer("0.3.0", "0.2.14"))
        assertFalse(UpdateVersion.isNewer("0.2.9", "0.2.14"))
    }

    @Test
    fun preReleaseSuffixStillComparesByNumbers() {
        assertTrue(UpdateVersion.isNewer("0.2.15-beta.1", "0.2.14"))
        assertFalse(UpdateVersion.isNewer("0.2.14-rc.1", "0.2.14"))
    }

    @Test
    fun unparseableRemoteVersionIsNeverAnUpdate() {
        assertFalse(UpdateVersion.isNewer("public-preview", "0.2.14"))
    }

    @Test
    fun unparseableInstalledVersionAcceptsAnyParseableRemote() {
        assertTrue(UpdateVersion.isNewer("0.2.15", "psa.2"))
        assertFalse(UpdateVersion.isNewer("public-preview", "psa.2"))
    }

    @Test fun comparesPrereleaseNumbersAndFinalRelease() {
        assertTrue(UpdateVersion.isNewer("v0.2.20-beta.46", "0.2.20-beta.45"))
        assertFalse(UpdateVersion.isNewer("0.2.20-beta.9", "0.2.20-beta.10"))
        assertTrue(UpdateVersion.isNewer("0.2.20", "0.2.20-rc.1"))
        assertFalse(UpdateVersion.isNewer("0.2.20-beta.99", "0.2.20"))
        assertTrue(UpdateVersion.isPrerelease("v0.2.20-beta.45"))
        assertFalse(UpdateVersion.isPrerelease("0.2.20+build.1"))
    }

    @Test fun followsSemverPrecedenceRules() {
        val chain = listOf("1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
            "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0")
        chain.zipWithNext().forEach { (lower, higher) ->
            assertTrue("$lower < $higher", requireNotNull(UpdateVersion.compare(lower, higher)) < 0)
            assertTrue("$higher > $lower", requireNotNull(UpdateVersion.compare(higher, lower)) > 0)
        }
        assertEquals(0, UpdateVersion.compare("v1.0.0+first", "1.0.0+second"))
    }

    @Test fun rejectsMalformedVersionsAndNeverOverflows() {
        for (invalid in listOf("1.02.3", "1.2.3-rc.01", "1.2", "release-1.2.3", "1.2.3-", "1.2.3+")) {
            assertNull(invalid, UpdateVersion.compare(invalid, "1.2.3"))
        }
        assertNull(UpdateVersion.compare("1".repeat(513) + ".0.0", "1.0.0"))
        assertTrue(requireNotNull(UpdateVersion.compare("999999999999999999.0.0", "2147483647.0.0")) > 0)
        assertTrue(requireNotNull(UpdateVersion.compare("1.0.0-beta.999999999999999999", "1.0.0-beta.9")) > 0)
        assertNull(UpdateVersion.parse("999999999999999999.0.0"))
    }

}
