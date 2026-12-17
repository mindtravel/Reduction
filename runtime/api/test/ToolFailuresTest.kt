package com.mindtravel.reduction.runtime.api.model

import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolFailuresTest {
    private val prefix = ModelText.text("runtime/tool/failure/prefix")

    private fun schema(vararg fields: Pair<String, Pair<Boolean, JsonType>>): JSONObject =
        ToolSpec("sample", "sample", fields.map { (name, spec) ->
            ToolParam(name, name, required = spec.first, jsonType = spec.second)
        }).toJson().getJSONObject("function").getJSONObject("parameters")

    private fun chinese(text: String) = text.count { it in '一'..'鿿' }

    private class Problem(code: String, message: String, effect: ToolFailureEffect = ToolFailureEffect.fromCode(code),
                          problem: ToolFailureCause? = null) : IllegalStateException(message), ToolFailureProblem {
        override val code = code
        override val effect = effect
        override val problem = problem
    }

    @Test fun aMissingRequiredFieldNamesTheFieldAndSaysNothingRan() {
        ToolFailures.resetAll()
        val spec = ToolSpec("run_steps", "run", listOf(
            ToolParam("steps", "steps", jsonType = JsonType.Array, items = JsonType.Object),
            ToolParam("commits", "commits", jsonType = JsonType.Integer)
        ))
        val text = ToolFailures.text("run_steps",
            ToolFailureCause.MissingRequired("commits"), ToolFailureEffect.NOT_EXECUTED, ToolFailures.schemaOf(spec))
        assertTrue(text, text.startsWith(prefix))
        assertTrue(text, text.contains("commits"))
        assertTrue(text, text.contains("没有执行"))
        assertFalse(text, text.contains("请"))
        assertTrue(text, chinese(text) <= 40)
    }

    @Test fun anUnknownFieldListsTheFieldsTheToolKnows() {
        ToolFailures.resetAll()
        val spec = ToolSpec("do", "do", listOf(
            ToolParam("id", "id"), ToolParam("title", "title"), ToolParam("count", "count", jsonType = JsonType.Integer)
        ))
        val text = ToolFailures.text("do",
            ToolFailureCause.UnknownField(listOf("revision", "target", "text")), ToolFailureEffect.NOT_EXECUTED,
            ToolFailures.schemaOf(spec))
        assertTrue(text, text.startsWith(prefix))
        for (field in listOf("revision", "target", "text")) assertTrue(text, text.contains(field))
        assertTrue(text, text.contains("可用字段"))
        for (field in listOf("id", "title", "count")) assertTrue(text, text.contains(field))
        assertTrue(text, text.contains("没有执行"))
        assertTrue(text, chinese(text) <= 40)
    }

    @Test fun moreThanTwelveFieldsListOnlyTheRequiredOnesAsAvailable() {
        ToolFailures.resetAll()
        val fields = (1..13).map { ToolParam("f$it", "f$it", required = it <= 2) }
        val schema = ToolFailures.schemaOf(ToolSpec("many", "many", fields))
        val text = ToolFailures.text("many", ToolFailureCause.UnknownField(listOf("bogus")),
            ToolFailureEffect.NOT_EXECUTED, schema)
        assertTrue(text, text.contains("f1") && text.contains("f2"))
        assertFalse(text, text.contains("f3"))
        assertTrue(text, text.contains("可用字段"))
    }

    @Test fun aWrongTypeNamesTheFieldAndExpectedType() {
        ToolFailures.resetAll()
        val text = ToolFailures.text("lookup", ToolFailureCause.WrongType("topic", "string"),
            ToolFailureEffect.NOT_EXECUTED, null)
        assertTrue(text, text.contains("topic") && text.contains("string"))
        assertTrue(text, text.contains("没有执行"))
        assertTrue(text, chinese(text) <= 40)
    }

    @Test fun theServicesOwnWordsAreKeptWithTheEffectAnswer() {
        ToolFailures.resetAll()
        val stopped = ToolFailures.text("read", ToolFailureCause.Reason("目标不存在"), ToolFailureEffect.NOT_EXECUTED)
        assertTrue(stopped, stopped.startsWith(prefix))
        assertTrue(stopped, stopped.contains("目标不存在"))
        assertTrue(stopped, stopped.contains("没有执行"))

        val partial = ToolFailures.text("write", ToolFailureCause.Reason("写入中断"), ToolFailureEffect.POSSIBLY_PARTIAL)
        assertTrue(partial, partial.contains("写入中断"))
        assertTrue(partial, partial.contains("可能已部分执行"))
        assertTrue(partial, chinese(partial.replace("写入中断", "")) <= 40)
    }

    @Test fun secretsInAThrowersMessageAreRedacted() {
        ToolFailures.resetAll()
        val problem = Problem("unavailable", "request failed authorization: Bearer abc.def api_key=sk-live-1")
        val text = ToolFailures.textFor(problem, "write", null)
        assertFalse(text, text.contains("abc.def"))
        assertFalse(text, text.contains("sk-live-1"))
        assertTrue(text, text.contains("<redacted>"))
    }

    @Test fun theSecondConsecutiveSameFailureAddsTheDeclarationOnce() {
        ToolFailures.resetAll()
        val spec = ToolSpec("write", "write", listOf(
            ToolParam("note", "note"), ToolParam("commits", "commits", jsonType = JsonType.Boolean),
            ToolParam("extra", "extra", required = false, jsonType = JsonType.Integer)
        ))
        val schema = ToolFailures.schemaOf(spec)
        val first = ToolFailures.text("write", ToolFailureCause.Reason("boom"), ToolFailureEffect.NOT_EXECUTED, schema)
        assertFalse(first, first.contains("必填字段"))
        val second = ToolFailures.text("write", ToolFailureCause.Reason("boom"), ToolFailureEffect.NOT_EXECUTED, schema)
        assertTrue(second, second.contains("必填字段：note、commits"))
        assertTrue(second, second.contains("note=string"))
        assertTrue(second, second.contains("commits=boolean"))
        assertTrue(second, second.contains("extra=integer"))
        assertTrue(second, chinese(second.replace("boom", "")) <= 40)
        val third = ToolFailures.text("write", ToolFailureCause.Reason("boom"), ToolFailureEffect.NOT_EXECUTED, schema)
        assertFalse(third, third.contains("必填字段"))
        val other = ToolFailures.text("write", ToolFailureCause.Reason("different"), ToolFailureEffect.NOT_EXECUTED, schema)
        assertFalse(other, other.contains("必填字段"))
        val afterReset = ToolFailures.text("write", ToolFailureCause.Reason("different"), ToolFailureEffect.NOT_EXECUTED, schema)
        assertTrue(afterReset, afterReset.contains("必填字段"))
    }

    @Test fun errorCodesAndEffectsKeepTheirExistingMeaning() {
        assertEquals("permission", ToolFailures.codeFor(Problem("permission", "x")))
        assertEquals("not_found", ToolFailures.codeFor(java.nio.file.NoSuchFileException("missing")))
        assertEquals("network", ToolFailures.codeFor(com.mindtravel.reduction.runtime.api.NetworkException("reset")))
        assertEquals("invalid_arguments", ToolFailures.codeFor(IllegalArgumentException("bad")))
        assertEquals("tool_failure", ToolFailures.codeFor(IllegalStateException("boom")))
        val invalid = InvalidToolArguments("bad", ToolFailureCause.MissingRequired("topic"))
        assertEquals("invalid_arguments", invalid.code)
        assertEquals(ToolFailureEffect.NOT_EXECUTED, invalid.effect)
        for (code in listOf("permission", "denied", "invalid_arguments", "not_found")) {
            assertEquals(code, ToolFailureEffect.NOT_EXECUTED, ToolFailureEffect.fromCode(code))
        }
        for (code in listOf("unavailable", "timeout", "network")) {
            assertEquals(code, ToolFailureEffect.POSSIBLY_PARTIAL, ToolFailureEffect.fromCode(code))
        }
    }
}
