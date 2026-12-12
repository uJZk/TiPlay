package com.shilapi.xcertplay

import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.UUID
import java.util.concurrent.ExecutorService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RemoteMfiLegacyHostConfigTest {
    @Test fun oldPreferenceKeysStillProduceTheSamePhoneRuntimeConfiguration() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("xcertplay_airplay", 0)
        val keys = listOf("mfi_target", "remote_mfi_server", "remote_mfi_token", "run_mode", "wireless_hotspot_mode")
        val before = keys.associateWith { preferences.getString(it, null) }
        val hadWireless = preferences.contains("wireless_enabled")
        val previousWireless = preferences.getBoolean("wireless_enabled", true)
        val browserPrefs = context.getSharedPreferences("tiplay_carplay", 0)
        val hadAll = browserPrefs.contains("all")
        val previousAll = browserPrefs.getBoolean("all", false)
        val address = "https://synthetic-" + UUID.randomUUID() + ".invalid/path"
        val token = "synthetic-token-" + UUID.randomUUID()
        CarPlayBackgroundSession.clear()
        val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        try {
            preferences.edit().putString("mfi_target", MfiTarget.REMOTE.name)
                .putString("remote_mfi_server", address)
                .putString("remote_mfi_token", token).commit()
            AirPlayPersistence.saveRunMode(host, CarPlayRunMode.PHONE_BROWSER)
            AirPlayPersistence.saveWirelessEnabled(host, true)
            // This unrelated wireless setting must be valid before the Host can build its runtime config.
            AirPlayPersistence.saveWirelessHotspotMode(host, WirelessHotspotMode.WIFI_P2P)
            browserPrefs.edit().putBoolean("all", false).commit()
            ReflectionHelpers.setField(host, "airPlayIdentity", AirPlayIdentity(ByteArray(32), ByteArray(32), "test"))
            ReflectionHelpers.callInstanceMethod<Unit>(host, "loadConnectionSettings")
            val config = ReflectionHelpers.callInstanceMethod<CarPlayRuntimeConfig>(host, "createRuntimeConfig")
            assertTrue("Old target key must select the remote backend", config.mfiTarget == MfiTarget.REMOTE)
            assertTrue("Old address must remain unchanged", config.remoteMfiServer == address)
            assertTrue("Old token must remain unchanged", config.remoteMfiToken == token)
            assertTrue("Phone/browser operation must stay selected", !config.headUnitIntegrations)
            assertTrue("Wireless choice must remain active", config.transport == CarPlayTransport.WIRELESS)
            assertTrue("Wireless fixture must be configured", config.wirelessHotspotMode == WirelessHotspotMode.WIFI_P2P)
        } finally {
            val editor = preferences.edit()
            for (key in keys) {
                val value = before[key]
                if (value == null) editor.remove(key) else editor.putString(key, value)
            }
            if (hadWireless) editor.putBoolean("wireless_enabled", previousWireless) else editor.remove("wireless_enabled")
            editor.commit()
            val browserEditor = browserPrefs.edit()
            if (hadAll) browserEditor.putBoolean("all", previousAll) else browserEditor.remove("all")
            browserEditor.commit()
            CarPlayBackgroundSession.clear()
            (ReflectionHelpers.getField<ExecutorService>(host, "teardownExecutor")).shutdownNow()
            (ReflectionHelpers.getField<ExecutorService>(host, "airPlayCommandExecutor")).shutdownNow()
        }
    }
}
