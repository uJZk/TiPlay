package com.shilapi.xcertplay

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class WiredPermissionsTest {
    @Test fun wiredStartsRequestLocalNetworkOnlyWhenItIsEnforced() {
        assertEquals(listOf(Manifest.permission.ACCESS_LOCAL_NETWORK), WiredPermissions.required(37, 37) { true })
        assertEquals(emptyList<String>(), WiredPermissions.required(37, 37) { false })
        assertEquals(emptyList<String>(), WiredPermissions.required(37, 36) { true })
        assertEquals(emptyList<String>(), WiredPermissions.required(36, 37) { true })
        assertEquals(emptyList<String>(), WiredPermissions.required(25, 37) { true })
    }
}
