package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.tool.registry.Capability
import com.mindtravel.reduction.runtime.tool.registry.CapabilityAuthorizer
import com.mindtravel.reduction.runtime.tool.registry.CapabilityDispatcher
import com.mindtravel.reduction.runtime.tool.registry.CapabilityProvider
import com.mindtravel.reduction.runtime.tool.registry.CapabilityRegistry
import com.mindtravel.reduction.runtime.tool.registry.CapabilityResource
import com.mindtravel.reduction.runtime.tool.registry.CapabilityRisk
import com.mindtravel.reduction.runtime.tool.registry.CapabilitySource
import com.mindtravel.reduction.runtime.tool.registry.ConfirmationGate
import com.mindtravel.reduction.runtime.tool.registry.LongResults
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityDispatcherTest {
    private fun capability(
        name: String,
        required: List<String> = emptyList(),
        risk: CapabilityRisk = CapabilityRisk.READ,
        resources: Set<CapabilityResource> = emptySet(),
        provider: CapabilityProvider = CapabilityProvider.PLUGIN,
        timeoutMillis: Long? = null,
        keepsWholeResult: Boolean = false,
        execute: (String) -> ToolExecution
    ) = Capability(
        ToolSpec(name, "test $name", required.map { ToolParam(it, it) }),
        risk = risk,
        resources = resources,
        provider = provider,
        timeoutMillis = timeoutMillis,
        keepsWholeResult = keepsWholeResult,
        execute = execute
    )

    private fun dispatcher(
        vararg capabilities: Capability,
        long: LongResults? = null,
        authorizer: CapabilityAuthorizer = CapabilityAuthorizer.ALLOW,
        confirmation: ConfirmationGate = ConfirmationGate.ALLOW
    ) = CapabilityDispatcher(CapabilityRegistry(capabilities.toList()), long, authorizer, confirmation)

    @Test fun anUnknownToolComesBackAsAModelReadableFailure() {
        val result = dispatcher(capability("known") { ToolExecution("ok") }).dispatch("missing", "{}")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("unknown_tool", result.errorCode)
        assertTrue(result.text.contains("missing"))
    }

    @Test fun malformedArgumentsAreAFailureInsteadOfACrash() {
        val result = dispatcher(capability("known") { ToolExecution("must not run") }).dispatch("known", "{")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("invalid_arguments", result.errorCode)
        assertTrue(result.text.contains("known"))
    }

    @Test fun anInvalidArgumentBatchIsReportedPerCallForTheModelLoop() {
        val call = ToolCall("call-1", "needs", "{}")
        val invalid = dispatcher(capability("needs", required = listOf("value")) { ToolExecution("ok") })
            .inspect(listOf(call))
        assertEquals(1, invalid.size)
        assertEquals("call-1", invalid.single().call.id)
        assertEquals(ModelFailureKind.INVALID_OUTPUT, invalid.single().failure.kind)
        val readable = ToolExecution(invalid.single().failure.message.orEmpty(), status = ToolExecution.Status.FAILED,
            errorCode = "invalid_arguments")
        assertEquals("invalid_arguments", readable.errorCode)
        assertTrue(readable.text.contains("needs"))
    }

    @Test fun aValidArgumentBatchPassesValidation() {
        val call = ToolCall("call-1", "needs", """{"value":"x"}""")
        assertTrue(dispatcher(capability("needs", required = listOf("value")) { ToolExecution("ok") })
            .inspect(listOf(call)).isEmpty())
    }

    @Test fun anAuthorizationDenialBecomesAFailureTheModelCanReadAndTheToolDoesNotRun() {
        var executions = 0
        val tools = dispatcher(
            capability("guarded") { executions++; ToolExecution("ran") },
            authorizer = CapabilityAuthorizer { _, _ -> throw ToolProblem("permission", "工作区未授权") }
        )
        val result = tools.dispatch("guarded", "{}")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("permission", result.errorCode)
        assertTrue(result.text.contains("工作区未授权"))
        assertEquals(0, executions)

        val refused = dispatcher(
            capability("guarded") { executions++; ToolExecution("ran") },
            authorizer = CapabilityAuthorizer { _, _ -> false }
        ).dispatch("guarded", "{}")
        assertEquals("permission", refused.errorCode)
        assertEquals(0, executions)
    }

    @Test fun anIrreversibleCapabilityMustPassTheConfirmationGate() {
        var executions = 0
        val seen = mutableListOf<String>()
        val blocked = dispatcher(
            capability("delete_everything", risk = CapabilityRisk.IRREVERSIBLE) {
                executions++; ToolExecution("deleted")
            },
            confirmation = ConfirmationGate { capability, _ -> seen += capability.name; false }
        )
        val denied = blocked.dispatch("delete_everything", "{}")
        assertEquals(ToolExecution.Status.FAILED, denied.status)
        assertEquals("denied", denied.errorCode)
        assertEquals(0, executions)
        assertEquals(listOf("delete_everything"), seen)

        val allowed = dispatcher(
            capability("delete_everything", risk = CapabilityRisk.IRREVERSIBLE) {
                executions++; ToolExecution("deleted")
            },
            confirmation = ConfirmationGate { _, _ -> true }
        ).dispatch("delete_everything", "{}")
        assertEquals(ToolExecution.Status.SUCCEEDED, allowed.status)
        assertEquals("deleted", allowed.text)
        assertEquals(1, executions)
    }

    @Test fun aReversibleCapabilityNeverAsksForConfirmation() {
        var asked = 0
        val result = dispatcher(
            capability("read_something", risk = CapabilityRisk.READ) { ToolExecution("read") },
            confirmation = ConfirmationGate { _, _ -> asked++; true }
        ).dispatch("read_something", "{}")
        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals(0, asked)
    }

    @Test fun duplicateCapabilityNamesAreRejected() {
        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            CapabilityRegistry(listOf(capability("same") { ToolExecution("a") }, capability("same") { ToolExecution("b") }))
        }
        assertTrue(duplicate.message.orEmpty().contains("same"))
    }

    @Test fun cancellationEndsTheTurnInsteadOfBecomingAToolFailure() {
        val failure = assertThrows(CancellationException::class.java) {
            dispatcher(capability("slow") { throw CancellationException("已取消") }).dispatch("slow", "{}")
        }
        assertEquals("已取消", failure.message)
    }

    @Test fun aTimeoutIsAToolFailureWithItsOwnCode() {
        val release = CountDownLatch(1)
        try {
            val result = dispatcher(capability("slow", timeoutMillis = 50) {
                release.await(5, TimeUnit.SECONDS)
                ToolExecution("late")
            }).dispatch("slow", "{}")
            assertEquals(ToolExecution.Status.FAILED, result.status)
            assertEquals("timeout", result.errorCode)
            assertTrue(result.text.contains("slow"))
        } finally {
            release.countDown()
        }
    }

    @Test fun aLongResultStillGoesThroughLongResults() {
        val long = (1..400).joinToString("\n") { "第 $it 行：" + "内容".repeat(20) }
        val tools = dispatcher(capability("says") { ToolExecution(long) }, long = LongResults())
        val first = tools.dispatch("says", "{}")
        assertTrue(first.text.contains("长结果 1（says）"))
        assertTrue(first.text.contains("这是第 1 片"))
        assertFalse(first.text.contains(long))
    }

    @Test fun aCapabilityThatKeepsItsWholeResultIsNotCutAgain() {
        val long = (1..400).joinToString("\n") { "第 $it 行：" + "内容".repeat(20) }
        val tools = dispatcher(capability("card", keepsWholeResult = true) { ToolExecution(long) }, long = LongResults())
        assertEquals(long, tools.dispatch("card", "{}").text)
    }

    @Test fun providerRiskResourcesAndOrderAreCarriedByTheRegistry() {
        val read = capability("read", provider = CapabilityProvider.WORKSPACE, resources = setOf(CapabilityResource.PATHS)) {
            ToolExecution("read")
        }
        val irreversible = capability("send", risk = CapabilityRisk.IRREVERSIBLE,
            resources = setOf(CapabilityResource.NETWORK), provider = CapabilityProvider.MCP) { ToolExecution("sent") }
        val registry = CapabilityRegistry(listOf(read, irreversible))
        assertEquals(listOf("read", "send"), registry.specs().map { it.name })
        assertEquals(CapabilityProvider.WORKSPACE, registry.find("read")!!.provider)
        assertEquals(setOf(CapabilityResource.PATHS), registry.find("read")!!.resources)
        assertEquals(CapabilityRisk.IRREVERSIBLE, registry.find("send")!!.risk)
        assertEquals(setOf(CapabilityResource.NETWORK), registry.find("send")!!.resources)
    }

    @Test fun aCapabilitySourceCanSupplyCapabilitiesWithoutANewDispatchPath() {
        val source = CapabilitySource {
            listOf(capability("mcp__browser__open", provider = CapabilityProvider.MCP,
                resources = setOf(CapabilityResource.NETWORK)) { ToolExecution("opened") })
        }
        val tools = CapabilityDispatcher(CapabilityRegistry(source.capabilities()))
        assertEquals(listOf("mcp__browser__open"), tools.specs().map { it.name })
        assertEquals("opened", tools.dispatch("mcp__browser__open", "{}").text)
    }
}
