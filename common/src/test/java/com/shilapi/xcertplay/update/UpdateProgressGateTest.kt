package com.shilapi.xcertplay.update

import org.junit.Assert.*
import org.junit.Test

class UpdateProgressGateTest {
    @Test fun duplicateAndOutOfOrderCallbacksDoNotQueueRepeatedUiWork() {
        val gate = UpdateProgressGate()
        for (percent in 0..100) {
            assertTrue(gate.shouldPost(percent))
            repeat(200) { assertFalse(gate.shouldPost(percent)) }
            if (percent > 0) assertFalse(gate.shouldPost(percent - 1))
        }
        assertFalse(gate.shouldPost(100))
    }
}
