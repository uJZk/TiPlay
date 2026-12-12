package com.shilapi.xcertplay.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDownloadAttemptTest {
    @Test fun retiringOldAttemptCannotInvalidateNewAttempt() {
        val old = UpdateDownloadAttempt.begin()
        val current = UpdateDownloadAttempt.begin()
        try {
            assertFalse(UpdateDownloadAttempt.isCurrent(old))
            UpdateDownloadAttempt.invalidate(old)
            assertTrue(UpdateDownloadAttempt.isCurrent(current))
        } finally { UpdateDownloadAttempt.invalidate(current) }
    }
}
