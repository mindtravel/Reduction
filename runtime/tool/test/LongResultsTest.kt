package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.tool.registry.LongResults
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongResultsTest {

    /** Answers with the text it was made with. */
    private class Says(private val text: String, name: String = "says") : ChatTool {
        override val spec = ToolSpec(name, "says", "x", "x")
        override fun execute(argumentsJson: String): String = text
    }

    /** 400 lines, each telling its own number: about 20 000 characters. */
    private val long = (1..400).joinToString("\n") { "第 $it 行：" + "内容".repeat(20) + if (it == 333) " 暗号" else "" }

    private fun more(tools: ToolRegistry, vararg pairs: Pair<String, String>) = tools.execute("read_more", JSONObject(pairs.toMap()).toString())

    /** What a piece says, without the lines the program puts round it. */
    private fun body(answer: String) = answer.lines().filterNot { it.startsWith("［") || it.startsWith("————") }.joinToString("\n").trim('\n')

    private fun header(number: Int, piece: Any, count: Int) = ModelText.text("tool/read_more/piece_header",
        "number" to number.toString(), "piece" to piece.toString(), "count" to count.toString())

    private fun headerPattern(number: Int, count: Int): Regex {
        val template = ModelText.entry("tool/read_more/piece_header").body
            .replace("{number}", number.toString()).replace("{count}", count.toString())
        val (before, after) = template.split("{piece}")
        return Regex(Regex.escape(before) + "\\d+" + Regex.escape(after))
    }

    @Test
    fun aShortAnswerIsHandedOverAsItIs() {
        val tools = ToolRegistry(listOf(Says("短的")), LongResults())
        assertEquals("短的", tools.execute("says", "{}"))
        assertEquals(ModelText.text("tool/read_more/error/no_results"), more(tools, "piece" to "2"))
    }

    @Test
    fun aLongAnswerComesInPiecesThatTogetherAreTheWholeOfIt() {
        val tools = ToolRegistry(listOf(Says(long)), LongResults())
        val first = tools.execute("says", "{}")
        val count = LongResults.pieces(long).size
        assertTrue(first, count >= 3)
        assertTrue(first, first.contains(ModelText.text("tool/read_more/note",
            "number" to "1", "tool" to "says", "length" to long.length.toString(),
            "pieces" to count.toString(), "piece" to "1")))
        assertTrue(first.length < LongResults.PIECE_CHARS + 400)

        val parts = ArrayList<String>()
        parts += body(first)
        for (piece in 2..count) {
            val answer = more(tools, "result" to "1", "piece" to "$piece")
            assertTrue(answer, answer.startsWith(header(1, piece, count)))
            parts += body(answer)
        }
        // Not a character lost, and every piece ends at the end of a line.
        assertEquals(long, parts.joinToString("\n"))
        assertTrue(parts.all { it.lines().last().matches(Regex("第 \\d+ 行：.*")) && it.lines().first().startsWith("第 ") })
    }

    @Test
    fun piecesAreFetchedByRangeAndByTheWordsTheyHold() {
        val tools = ToolRegistry(listOf(Says(long)), LongResults())
        val count = LongResults.pieces(long).size
        tools.execute("says", "{}")

        val range = more(tools, "piece" to "2-3")
        assertTrue(range, range.contains(header(1, 2, count)) && range.contains(header(1, 3, count)))

        // The one piece that holds the word, wherever it is.
        val found = more(tools, "find" to "暗号")
        assertTrue(found, found.contains("第 333 行："))
        val headerPattern = headerPattern(1, count)
        assertEquals(1, headerPattern.findAll(found).count())
        assertEquals(ModelText.text("tool/read_more/error/no_match",
            "number" to "1", "count" to count.toString(), "words" to "没有这个词"),
            more(tools, "find" to "没有这个词"))

        // More than fits one answer is given as far as it fits, and the rest is named.
        val all = more(tools, "piece" to "1-$count")
        assertTrue(all, headerPattern.findAll(all).count() in 1 until count)
        assertTrue(all, all.contains(header(1, 1, count)))
        assertEquals(ModelText.text("tool/read_more/error/piece_out_of_range",
            "number" to "1", "count" to count.toString(), "from" to "99"),
            more(tools, "piece" to "99"))
        assertEquals(ModelText.text("tool/read_more/error/no_such_result", "result" to "7"),
            more(tools, "result" to "7", "piece" to "1"))
    }

    @Test
    fun theToolIsOnlyThereWhenLongAnswersAreKeptAndItsOwnAnswerIsNeverCutAgain() {
        assertFalse(ToolRegistry(listOf(Says("x"))).specs().any { it.name == "read_more" })
        assertEquals(long, ToolRegistry(listOf(Says(long))).execute("says", "{}"))
        val tools = ToolRegistry(listOf(Says(long)), LongResults())
        assertTrue(tools.specs().any { it.name == "read_more" })
        tools.execute("says", "{}")
        // Two pieces come back whole in one answer, though together they are longer than a piece.
        val count = LongResults.pieces(long).size
        val two = more(tools, "piece" to "1-2")
        assertTrue(two.length > LongResults.PIECE_CHARS)
        assertEquals(2, headerPattern(1, count).findAll(two).count())
    }

}
