package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.tool.registry.Capability
import com.mindtravel.reduction.runtime.tool.registry.CapabilityAuthorizer
import com.mindtravel.reduction.runtime.tool.registry.CapabilityDispatcher
import com.mindtravel.reduction.runtime.tool.registry.ConfirmationGate
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolFailureExitsTest {
    private val prefix = ModelText.text("runtime/tool/failure/prefix")
    private fun chinese(text: String) = text.count { it in '一'..'鿿' }

    @Before fun reset() = ToolFailures.resetAll()

    private fun capability(
        name: String,
        spec: ToolSpec = ToolSpec(name, "test $name", listOf(ToolParam("value", "value"))),
        risk: CapabilityRisk = CapabilityRisk.READ,
        timeoutMillis: Long? = null,
        execute: (String) -> ToolExecution
    ): Capability = Capability(name, { spec }, risk, emptySet<CapabilityResource>(), CapabilityProvider.PLUGIN,
        timeoutMillis, false, execute = { arguments, _ -> execute(arguments) })

    private fun declaration(name: String, schema: String): ToolSpec =
        ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"$name","parameters":$schema}"""))

    @Test fun missingRequiredFieldNamesTheFieldAndSaysNothingRan() {
        val spec = declaration("run_steps",
            """{"type":"object","properties":{"commits":{"type":"integer"},"steps":{"type":"array","items":{"type":"object"}}},"required":["commits"],"additionalProperties":false}""")
        val invalid = CapabilityDispatcher(listOf(capability("run_steps", spec) { ToolExecution("ok") }))
            .inspect(listOf(ToolCall("call-1", "run_steps", "{}")))
        val text = invalid.single().failure.message.orEmpty()
        assertTrue(text, text.startsWith(prefix))
        assertTrue(text, text.contains("commits"))
        assertTrue(text, text.contains("没有执行"))
        assertTrue(text, chinese(text) <= 40)
    }

    @Test fun unknownFieldsAreNamedWithTheFieldsTheToolKnows() {
        val spec = declaration("do",
            """{"type":"object","properties":{"id":{"type":"string"},"title":{"type":"string"},"count":{"type":"integer"}},"additionalProperties":false}""")
        val invalid = CapabilityDispatcher(listOf(capability("do", spec) { ToolExecution("ok") }))
            .inspect(listOf(ToolCall("call-1", "do", """{"id":"x","revision":2,"target":"a","text":"b"}""")))
        val text = invalid.single().failure.message.orEmpty()
        assertTrue(text, text.startsWith(prefix))
        for (field in listOf("revision", "target", "text")) assertTrue(text, text.contains(field))
        assertTrue(text, text.contains("可用字段"))
        for (field in listOf("id", "title", "count")) assertTrue(text, text.contains(field))
        assertTrue(text, text.contains("没有执行"))
        assertTrue(text, chinese(text) <= 40)
    }

    @Test fun aMissingTargetKeepsTheServicesWordsAndSaysNothingRan() {
        val result = CapabilityDispatcher(listOf(capability("write") {
            throw ToolProblem("not_found", "目标不存在")
        })).dispatch("write", """{"value":"x"}""")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("not_found", result.errorCode)
        assertTrue(result.text, result.text.startsWith(prefix))
        assertTrue(result.text, result.text.contains("目标不存在"))
        assertTrue(result.text, result.text.contains("没有执行"))
        assertTrue(result.text, chinese(result.text) <= 40)
    }

    @Test fun aFailureDuringExecutionSaysItMayHavePartlyRun() {
        val result = CapabilityDispatcher(listOf(capability("write") {
            throw ToolProblem("unavailable", "写入中断")
        })).dispatch("write", """{"value":"x"}""")
        assertEquals("unavailable", result.errorCode)
        assertTrue(result.text, result.text.startsWith(prefix))
        assertTrue(result.text, result.text.contains("写入中断"))
        assertTrue(result.text, result.text.contains("可能已部分执行"))
    }

    @Test fun everyDispatcherExitUsesTheSharedComponent() {
        val ok = capability("ok") { ToolExecution("ok") }

        val unauthorized = CapabilityDispatcher(listOf(ok),
            authorizer = CapabilityAuthorizer { _, _ -> false }).dispatch("ok", "{}")
        assertEquals("permission", unauthorized.errorCode)
        assertTrue(unauthorized.text, unauthorized.text.startsWith(prefix))
        assertTrue(unauthorized.text, unauthorized.text.contains("没有执行"))

        val denied = CapabilityDispatcher(listOf(capability("danger", risk = CapabilityRisk.IRREVERSIBLE) { ToolExecution("ok") }),
            confirmation = ConfirmationGate { _, _ -> false }).dispatch("danger", "{}")
        assertEquals("denied", denied.errorCode)
        assertTrue(denied.text, denied.text.startsWith(prefix))
        assertTrue(denied.text, denied.text.contains("没有执行"))

        val malformed = CapabilityDispatcher(listOf(ok)).dispatch("ok", "{")
        assertEquals("invalid_arguments", malformed.errorCode)
        assertTrue(malformed.text, malformed.text.startsWith(prefix))
        assertTrue(malformed.text, malformed.text.contains("没有执行"))

        val unknown = CapabilityDispatcher(listOf(ok)).dispatch("missing", "{}")
        assertEquals("unknown_tool", unknown.errorCode)
        assertTrue(unknown.text, unknown.text.startsWith(prefix))
        assertTrue(unknown.text, unknown.text.contains("没有执行"))

        val release = CountDownLatch(1)
        try {
            val timeout = CapabilityDispatcher(listOf(capability("slow", timeoutMillis = 30) {
                release.await(5, TimeUnit.SECONDS); ToolExecution("late")
            })).dispatch("slow", "{}")
            assertEquals("timeout", timeout.errorCode)
            assertTrue(timeout.text, timeout.text.startsWith(prefix))
            assertTrue(timeout.text, timeout.text.contains("可能已部分执行"))
        } finally { release.countDown() }
    }

    @Test fun theRegistryExitUsesTheSharedComponentAndRedactsSecrets() {
        val tool = object : ChatTool {
            override val spec = ToolSpec("probe", "probe", listOf(ToolParam("value", "value")))
            override val metadata = CapabilityMetadata()
            override fun execute(argumentsJson: String): String =
                throw ToolProblem("unavailable", "request failed token=secret-value")
        }
        val result = ToolRegistry(listOf(tool)).executeWithOutcome("probe", """{"value":"x"}""")
        assertEquals("unavailable", result.errorCode)
        assertTrue(result.text, result.text.startsWith(prefix))
        assertTrue(result.text, result.text.contains("可能已部分执行"))
        assertFalse(result.text, result.text.contains("secret-value"))
        assertTrue(result.text, result.text.contains("<redacted>"))

        val crashing = object : ChatTool {
            override val spec = ToolSpec("crash", "crash", listOf(ToolParam("value", "value")))
            override val metadata = CapabilityMetadata()
            override fun execute(argumentsJson: String): String = error("内部状态错误")
        }
        val failed = ToolRegistry(listOf(crashing)).executeWithOutcome("crash", """{"value":"x"}""")
        assertEquals("tool_failure", failed.errorCode)
        assertTrue(failed.text, failed.text.startsWith(prefix))
        assertTrue(failed.text, failed.text.contains("内部状态错误"))
        assertTrue(failed.text, failed.text.contains("可能已部分执行"))
    }

    @Test fun aSuccessfulCallResetsTheConsecutiveFailureDeclaration() {
        var calls = 0
        val spec = ToolSpec("write", "write", listOf(ToolParam("note", "note")))
        val tools = CapabilityDispatcher(listOf(capability("write", spec) {
            if (++calls == 2) ToolExecution("ok") else throw ToolProblem("permission", "未授权")
        }))
        val first = tools.dispatch("write", """{"note":"a"}""").text
        val ok = tools.dispatch("write", """{"note":"a"}""")
        assertTrue(ok.text, ok.status == ToolExecution.Status.SUCCEEDED)
        val afterSuccess = tools.dispatch("write", """{"note":"a"}""").text
        assertFalse(first, first.contains("必填字段"))
        assertFalse(afterSuccess, afterSuccess.contains("必填字段"))
    }

    @Test fun malformedJsonArgumentsUseTheSharedComponent() {
        val spec = declaration("lookup",
            """{"type":"object","properties":{"topic":{"type":"string"}},"required":["topic"]}""")
        val invalid = CapabilityDispatcher(listOf(capability("lookup", spec) { ToolExecution("ok") }))
            .inspect(listOf(ToolCall("call-1", "lookup", "{broken")))
        val text = invalid.single().failure.message.orEmpty()
        assertTrue(text, text.startsWith(prefix))
        assertTrue(text, text.contains("没有执行"))
        assertTrue(text, text.contains("JSON"))
    }

    @Test fun theSecondConsecutiveSameFailureAddsTheDeclarationAndTheThirdDoesNot() {
        val spec = ToolSpec("write", "write", listOf(
            ToolParam("note", "note"), ToolParam("commits", "commits", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Boolean)
        ))
        val tools = CapabilityDispatcher(listOf(capability("write", spec) {
            throw ToolProblem("permission", "未授权")
        }))
        val first = tools.dispatch("write", """{"note":"a"}""").text
        val second = tools.dispatch("write", """{"note":"a"}""").text
        val third = tools.dispatch("write", """{"note":"a"}""").text
        assertFalse(first, first.contains("必填字段"))
        assertTrue(second, second.contains("必填字段：note、commits"))
        assertTrue(second, second.contains("note=string"))
        assertTrue(second, second.contains("commits=boolean"))
        assertFalse(third, third.contains("必填字段"))
    }
}
