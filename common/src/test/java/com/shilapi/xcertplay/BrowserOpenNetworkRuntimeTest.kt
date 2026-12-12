package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.orchestration.CarPlayRunMode
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BrowserOpenNetworkRuntimeTest {
    private lateinit var host: CarPlayHostActivity

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        for (name in listOf("xcertplay_airplay", "tiplay_browser_network", "tiplay_carplay")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        CarPlayBackgroundSession.clear()
        AirPlayPersistence.saveRunMode(app, CarPlayRunMode.PHONE_BROWSER)
        host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        setField("airPlayIdentity", AirPlayIdentity(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "synthetic"))
        setField("wirelessEnabled", true)
        setField("manualHotspotSsid", "synthetic-local")
        setField("manualHotspotPassphrase", "synthetic-local-password")
        setField("manualHotspotSecurity", ManualHotspotSecurity.OPEN)
        setField("existingWifiSsid", "synthetic-lan")
        setField("existingWifiPassphrase", "synthetic-lan-password")
        AirPlayPersistence.saveManualHotspotPassphrase(host, "synthetic-local-password")
        AirPlayPersistence.saveExistingWifiCredentials(host, "synthetic-lan", "synthetic-lan-password")
        BrowserExistingWifiSettings.saveSecurity(host, ManualHotspotSecurity.OPEN)
    }

    @After fun cleanup() {
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
        CarPlayBackgroundSession.clear()
    }

    @Test fun manualOpenRuntimeUsesEmptyPasswordWithoutErasingStoredValue() {
        setField("wirelessHotspotMode", WirelessHotspotMode.MANUAL)
        val config = runtimeConfig()
        assertFalse(config.headUnitIntegrations)
        assertEquals("", config.manualHotspotPassphrase)
        assertEquals("synthetic-local-password", AirPlayPersistence.loadManualHotspotPassphrase(host))
    }

    @Test fun existingWifiOpenRuntimeUsesEmptyPasswordWithoutErasingStoredValue() {
        setField("wirelessHotspotMode", WirelessHotspotMode.EXISTING_WIFI)
        val config = runtimeConfig()
        assertFalse(config.headUnitIntegrations)
        assertEquals("", config.existingWifiPassphrase)
        assertEquals("synthetic-lan-password", AirPlayPersistence.loadExistingWifiPassphrase(host))
    }

    @Test fun securedNetworksKeepTheirPasswordsInRuntime() {
        setField("manualHotspotSecurity", ManualHotspotSecurity.WPA2)
        BrowserExistingWifiSettings.saveSecurity(host, ManualHotspotSecurity.WPA2)
        setField("wirelessHotspotMode", WirelessHotspotMode.MANUAL)
        val manual = runtimeConfig()
        assertEquals("synthetic-local-password", manual.manualHotspotPassphrase)
        setField("wirelessHotspotMode", WirelessHotspotMode.EXISTING_WIFI)
        val lan = runtimeConfig()
        assertEquals("synthetic-lan-password", lan.existingWifiPassphrase)
    }

    private fun field(name: String): Any? = host.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(host)

    private fun setField(name: String, value: Any?) {
        host.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(host, value)
    }

    private fun runtimeConfig(): CarPlayRuntimeConfig = host.javaClass.getDeclaredMethod("createRuntimeConfig")
        .apply { isAccessible = true }.invoke(host) as CarPlayRuntimeConfig
}
