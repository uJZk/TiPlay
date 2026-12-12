package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.JUnitCore

/** Different shadows of the same Kotlin singleton must not reuse an incompatible instance. */
class HotspotShadowIsolationTest {
    @Test fun addressSettingsThenPhoneMethodsUseTheirOwnKeeperShadows() {
        val address = JUnitCore.runClasses(HotspotExtraAddressSettingsTest::class.java)
        assertEquals(32, address.runCount)
        assertTrue("address settings failed: ${address.failures}", address.wasSuccessful())
        val methods = JUnitCore.runClasses(HotspotMethodPhoneIntegrationTest::class.java)
        assertEquals(11, methods.runCount)
        assertTrue("phone methods failed after address settings: ${methods.failures}", methods.wasSuccessful())
    }
}
