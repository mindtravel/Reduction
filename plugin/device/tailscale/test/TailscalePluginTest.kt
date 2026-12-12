package com.mindtravel.reduction.plugin.device.tailscale

import com.mindtravel.reduction.runtime.loading.plugin.Plugin
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.ServiceLoader
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TailscalePluginTest {
    @get:Rule val temporary = TemporaryFolder()

    private val config = TailscaleConfig(
        host = "desktop.tailnet.ts.net", port = 2222,
        user = "owner", hostKey = "SHA256:" + "A".repeat(43) + "="
    )

    @Test fun configRoundTripsWithoutSecrets() {
        val store = TailscaleConfigStore(temporary.newFile("tailscale.json"))
        store.write(config)
        assertEquals(config, store.read())
        assertEquals(setOf("host", "port", "user", "hostKey"), config.json().keys().asSequence().toSet())
    }

    @Test fun invalidRoutesAreRefusedBeforeTheyReachTheTransport() {
        for (value in listOf(
            JSONObject().put("host", "").put("port", 22).put("user", "u").put("hostKey", config.hostKey),
            JSONObject().put("host", "host").put("port", 0).put("user", "u").put("hostKey", config.hostKey),
            JSONObject().put("host", "host").put("port", 22).put("user", "").put("hostKey", config.hostKey),
            JSONObject().put("host", "host").put("port", 22).put("user", "u").put("hostKey", "bad")
        )) {
            var failed = false
            try { TailscaleConfig.parse(value) } catch (_: IllegalArgumentException) { failed = true }
            assertTrue(value.toString(), failed)
        }
    }

    @Test fun thePluginIsDiscoverableThroughThePluginService() {
        assertTrue(ServiceLoader.load(Plugin::class.java).any { it is TailscalePlugin })
    }

    @Test fun configurationToolsWriteAndReadTheSameRoute() {
        val store = TailscaleConfigStore(temporary.newFile("tools-tailscale.json"))
        val tools = TailscaleTools(store)
        val write = tools.tools.single { it.spec.name == "tailscale_config_write" }
        val read = tools.tools.single { it.spec.name == "tailscale_config_read" }
        val saved = write.execute(JSONObject(config.json().toString()).put("summary", "配置 Tailscale").toString())
        assertTrue(saved, saved.contains("\"saved\":true"))
        assertEquals(config.json().toString(), JSONObject(read.execute("{}")).getJSONObject("route").toString())
    }

    @Test fun thePluginDeclaresOnlyConfigurationTools() {
        val plugin = TailscalePlugin()
        assertEquals(setOf("device:tailscale", "transport:tailscale"), plugin.capabilities)
        assertEquals(listOf("tailscale_status", "tailscale_config_read", "tailscale_config_write"), plugin.tools)
        assertFalse(plugin.defaultEnabled)
        assertEquals("tailscale", plugin.id)
    }
}
