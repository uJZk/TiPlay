package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Test

class HotspotAutofillFieldsControllerTest {
    private class Fields(var name: String, var secret: String) : HotspotEditableFields {
        override fun ssid() = name
        override fun password() = secret
        override fun setSsid(value: String) { name = value }
        override fun setPassword(value: String) { secret = value }
    }

    @Test fun concurrentFieldEditsArePreservedIndependently() {
        val fields = Fields("initial-name", "initial-pass")
        val controller = HotspotAutofillFieldsController(fields)
        val before = controller.snapshot()
        fields.name = "typed-name"
        controller.applyIfUnchanged(before, LocalHotspotSettings.Credentials("read-name", "read-pass"), replace = true)
        assertEquals("typed-name", fields.name)
        assertEquals("read-pass", fields.secret)

        val second = controller.snapshot()
        fields.secret = "typed-pass"
        controller.applyIfUnchanged(second, LocalHotspotSettings.Credentials("next-name", "next-pass"), replace = true)
        assertEquals("next-name", fields.name)
        assertEquals("typed-pass", fields.secret)
    }

    @Test fun automaticReadsOnlyFillInitiallyBlankFieldsAndPartialReadsKeepPassword() {
        val fields = Fields("saved-name", "")
        val controller = HotspotAutofillFieldsController(fields)
        controller.applyIfUnchanged(controller.snapshot(), LocalHotspotSettings.Credentials("read-name", "read-pass"), replace = false)
        assertEquals("saved-name", fields.name)
        assertEquals("read-pass", fields.secret)
        controller.applyIfUnchanged(controller.snapshot(), LocalHotspotSettings.Credentials("partial-name", null), replace = true)
        assertEquals("partial-name", fields.name)
        assertEquals("read-pass", fields.secret)
    }
}
