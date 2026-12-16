package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelContent
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexPluginTest {
    @Test fun registersOneInstallableSubscriptionPlugin() {
        val plugin = PluginHost.shared().all(SubscriptionModelPlugin::class.java).single { it.id == "codex" }
        assertEquals(PluginKind.MODEL, plugin.kind)
        assertEquals("codex-subscription", plugin.provider)
        assertEquals("Codex", plugin.name)
        assertEquals("gpt-6.3-astra", plugin.defaultModel)
        assertEquals("codex", plugin.agent)
        assertEquals(setOf("codex-subscription"), plugin.capabilities)
    }

    @Test fun reportsReadyLoginModelsCapabilitiesAndLocalAgent() {
        CodexFixture.create().use { fixture ->
            val role = CodexRole("fixture", fixture.executable.path, null)
            assertTrue(role.installed)
            val discovered = role.discover(CancelSignal())
            assertTrue(discovered.available)
            assertEquals("ready", discovered.login)
            assertEquals("", discovered.reason)
            assertEquals(1, discovered.models.size)
            val model = discovered.models.getValue("gpt-6.3-astra")
            assertTrue(ModelContent.IMAGE in model.inputs)
            assertEquals(listOf("exec", "--sandbox", "workspace-write", "--", "task"), role.localAgentArguments("task"))
            assertTrue(role.localAgentReady(fixture.executable))
            val plugin = PluginHost.shared().all(SubscriptionModelPlugin::class.java).single { it.id == "codex" }
            val bound = plugin.bind("fixture", mapOf("REDUCTION_CODEX_EXE" to fixture.executable.path,
                "REDUCTION_LOCAL_AGENT_PROJECT" to "fixture"))
            assertTrue(bound.installed)
            assertTrue(bound.locked)
        }
    }

    @Test fun reportsUnavailableReasonsForLoginVersionInstallAndProject() {
        CodexFixture.create(JSONObject().put("login_fail", true)).use { fixture ->
            val discovered = CodexRole("fixture", fixture.executable.path, null).discover(CancelSignal())
            assertFalse(discovered.available)
            assertEquals("wrong_auth", discovered.login)
            assertTrue(discovered.reason.contains("登录方式"))
        }
        CodexFixture.create(JSONObject().put("user_agent", "codex-cli 0.171.0")).use { fixture ->
            val discovered = CodexRole("fixture", fixture.executable.path, null).discover(CancelSignal())
            assertFalse(discovered.available)
            assertTrue(discovered.reason.contains("版本太旧"))
        }
        val missing = CodexRole("fixture", null, null)
        assertFalse(missing.installed)
        assertTrue(missing.unavailable.contains("未找到"))
        CodexFixture.create().use { fixture ->
            val blocked = CodexRole("other", fixture.executable.path, "fixture")
            assertFalse(blocked.installed)
            assertEquals("此工作区未启用本机订阅", blocked.unavailable)
        }
    }
}
