package com.mindtravel.reduction.runtime.api.card

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CardReadOperationTest {
    private val readForm = """{"card":"卡名"}"""
    private val sourceForm = """{"card":"卡名","do":{"source":true}}"""

    private fun refusal(args: JSONObject): String =
        assertThrows(IllegalArgumentException::class.java) { cardOperation(args) }.message.orEmpty()

    @Test fun misplacedTopLevelReadFieldPointsToTheTwoShortestReadForms() {
        val message = refusal(JSONObject("""{"card":"资料/卡片","source":true}"""))
        assertTrue(message, message.startsWith("字段 source 属于 do。"))
        assertTrue(message, message.contains(readForm))
        assertTrue(message, message.contains(sourceForm))
        assertFalse(message, "note" in message || "单行原文" in message)
    }

    @Test fun misplacedTopLevelWriteFieldsStayRejectedWithoutAWriteExampleForReads() {
        val message = refusal(JSONObject("""{"card":"资料/卡片","target":"原文","text":"改文"}"""))
        assertTrue(message, message.startsWith("字段 target, text 属于 do。"))
        assertTrue(message, message.contains(readForm))
        assertTrue(message, message.contains(sourceForm))
        assertFalse(message, "note" in message || "单行原文" in message)
    }

    @Test fun emptyOrMalformedDoPointsToTheTwoShortestReadForms() {
        val empty = JSONObject("""{"card":"资料/卡片","do":{}}""")
        val missing = assertThrows(IllegalArgumentException::class.java) {
            CardAction.decode(requireNotNull(cardOperation(empty)))
        }.message.orEmpty()
        assertTrue(missing, missing.contains(readForm))
        assertTrue(missing, missing.contains(sourceForm))

        val unknown = assertThrows(IllegalArgumentException::class.java) {
            CardAction.decode(JSONObject().put("source", true).put("action", "table.unknown"))
        }.message.orEmpty()
        assertTrue(unknown, unknown.contains(readForm))
        assertTrue(unknown, unknown.contains(sourceForm))

        val malformed = refusal(JSONObject("""{"card":"资料/卡片","do":"source"}"""))
        assertTrue(malformed, malformed.contains(readForm))
        assertTrue(malformed, malformed.contains(sourceForm))
        assertFalse(malformed, "media" in malformed || "caption" in malformed)
    }

    @Test fun legalReadsStillDecodeAndWritesKeepStrictArgumentChecks() {
        assertNull(cardOperation(JSONObject("""{"card":"资料/卡片"}""")))
        val source = requireNotNull(cardOperation(JSONObject("""{"card":"资料/卡片","do":{"source":true}}""")))
        assertEquals(CardAction.SOURCE, CardAction.decode(source))
        val encoded = requireNotNull(cardOperation(JSONObject("""{"card":"资料/卡片","do":"{\"source\":true}"}""")))
        assertEquals(CardAction.SOURCE, CardAction.decode(encoded))

        val extra = assertThrows(IllegalArgumentException::class.java) {
            CardAction.SOURCE.requireArguments(JSONObject().put("source", true).put("text", "改文"))
        }.message.orEmpty()
        assertTrue(extra, extra.contains(readForm))
        assertTrue(extra, extra.contains(sourceForm))

        val mixed = assertThrows(IllegalArgumentException::class.java) {
            CardAction.NOTE.requireArguments(JSONObject().put("note", "原文").put("quote", "原文"))
        }.message.orEmpty()
        assertTrue(mixed, mixed.contains("不接受字段 quote"))

        val misplacedWrite = refusal(JSONObject("""{"card":"资料/卡片","create":"正文"}"""))
        assertTrue(misplacedWrite, misplacedWrite.startsWith("字段 create 属于 do。"))
    }
}
