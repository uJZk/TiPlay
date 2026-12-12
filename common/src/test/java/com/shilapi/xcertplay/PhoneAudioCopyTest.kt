package com.shilapi.xcertplay

import android.widget.LinearLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class PhoneAudioCopyTest {
    private fun description(): String {
        val context = RuntimeEnvironment.getApplication()
        var copy = ""
        BrowserCarPlayAudioSettings.addControls(context, LinearLayout(context),
            toggle = { _, _, description, _, _ -> copy = description }, changed = {})
        return copy
    }

    @Test fun englishDoesNotPromiseAReconnectWhenCarPlayIsDisabled() {
        val copy = description()
        assertTrue(copy.contains("Bluetooth"))
        assertTrue(copy.contains("does not receive or forward CarPlay audio"))
        assertFalse(copy.contains("reconnect", ignoreCase = true))
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun chineseDoesNotPromiseAReconnectWhenCarPlayIsDisabled() {
        val copy = description()
        assertTrue(copy.contains("蓝牙"))
        assertTrue(copy.contains("不再接收或转发 CarPlay 音频"))
        assertFalse(copy.contains("重连"))
    }
}
