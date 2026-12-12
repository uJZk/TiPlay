package com.shilapi.xcertplay.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class InternetNetworkSelectorTest {
    @org.junit.Before fun retainedHeadUnitProfile() { com.shilapi.xcertplay.useHeadUnitMode() }

    @Test fun selectsValidatedAlternativeWithoutChangingTheDefaultRoute() {
        val networks = listOf("car-local", "mobile-internet")
        assertEquals("mobile-internet", InternetNetworkSelector.selectCandidate("car-local", networks) { it == "mobile-internet" })
        assertEquals("mobile-internet", InternetNetworkSelector.selectCandidate("mobile-internet", networks) { it == "mobile-internet" })
        assertNull(InternetNetworkSelector.selectCandidate("car-local", networks) { false })
    }

    @Test fun requiresBothInternetAndValidation() {
        assertFalse(InternetNetworkSelector.isValidatedInternet(hasInternet = true, validated = false))
        assertTrue(InternetNetworkSelector.isValidatedInternet(hasInternet = true, validated = true))
    }
}
