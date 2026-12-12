package com.mindtravel.reduction.plugin.standard.chat.model

import com.mindtravel.reduction.plugin.standard.chat.reply.SpeechResponseSplitter

import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** The parser may recognize legacy input; that never grants permission to auto-speak it. */
class SpeechResponseSplitterContractTest {
    private data class Observed(val speech: String, val response: String, val contract: Boolean)

    private fun observe(parts: List<String>, label: String): Observed {
        val parser = SpeechResponseSplitter()
        val spoken = StringBuilder()
        val shown = StringBuilder()
        fun collect(chunk: SpeechResponseSplitter.Chunk) {
            spoken.append(chunk.speech)
            shown.append(chunk.response)
            assertEquals(label + ": cumulative speech differs from emitted chunks", spoken.toString(), parser.speech)
            assertEquals(label + ": cumulative response differs from emitted chunks", shown.toString(), parser.response)
        }
        parts.forEach { collect(parser.push(it)) }
        collect(parser.finish())
        val observed = Observed(parser.speech, parser.response, parser.isContract)
        repeat(3) {
            val again = parser.finish()
            assertEquals(label + ": finish repeats speech", "", again.speech)
            assertEquals(label + ": finish repeats response", "", again.response)
            collect(again)
            assertEquals(observed, Observed(parser.speech, parser.response, parser.isContract))
        }
        return observed
    }

    private fun allBoundaries(raw: String, expected: Observed) {
        val failures = mutableListOf<String>()
        fun check(parts: List<String>, label: String) {
            try {
                val actual = observe(parts, label)
                if (actual != expected) failures.add(label + ": expected=" + expected + ", actual=" + actual)
            } catch (failure: AssertionError) { failures.add(label + ": " + failure.message) }
        }
        check(listOf(raw), "single chunk")
        for (cut in 0..raw.length) {
            check(listOf(raw.substring(0, cut), raw.substring(cut)), "cut=" + cut)
        }
        check(raw.map { it.toString() }, "characters")
        assertTrue("All " + (raw.length + 3) + " partitions were checked; mismatches=" + failures.size +
            "\n" + failures.take(8).joinToString("\n"), failures.isEmpty())
    }

    @Test fun everyTwoWayAndCharacterBoundaryPreservesMarkersAndBodyBytes() {
        val fence = 96.toChar().toString().repeat(3)
        val body = "正文 🧪\n" + 36.toChar() + "x^2 + y^2" + 36.toChar() +
            "\n" + fence + "kotlin\nval x = 1\n" + fence + "\n[资料](https://example.test/source)"
        allBoundaries("【口播】简短结论。\n【正文】" + body, Observed("简短结论。\n", body, true))
    }

    @Test fun whitespaceAfterTheResponseMarkerHasTheSameMeaningAcrossChunks() {
        allBoundaries(" \r\n\t【口播】一句结论。\n【正文】 \r\n\t正文保留。\n  后续缩进。",
            Observed("一句结论。\n", "正文保留。\n  后续缩进。", true))
    }

    @Test fun deterministicRandomPartitionsAndEmptyChunksEqualTheWholeMessage() {
        val raw = "\t【口播】先说结论，然后查看正文。\n【正文】\n\t正文含【口播】与【正文】字面量。\n  保留缩进 🧪。"
        val expected = Observed("先说结论，然后查看正文。\n", "正文含【口播】与【正文】字面量。\n  保留缩进 🧪。", true)
        val random = Random(20261129L)
        val failures = mutableListOf<String>()
        repeat(128) { sample ->
            val parts = mutableListOf<String>()
            var offset = 0
            while (offset < raw.length) {
                if (random.nextBoolean()) parts.add("")
                val end = minOf(raw.length, offset + 1 + random.nextInt(9))
                parts.add(raw.substring(offset, end))
                offset = end
            }
            parts.add("")
            try {
                val actual = observe(parts, "random=" + sample)
                if (actual != expected) failures.add("partition=" + sample + ", expected=" + expected + ", actual=" + actual)
            } catch (failure: AssertionError) { failures.add("partition=" + sample + ": " + failure.message) }
        }
        assertTrue("All 128 partitions with seed=20261129 were checked; mismatches=" + failures.size +
            "\n" + failures.take(8).joinToString("\n"), failures.isEmpty())
    }

    @Test fun aMissingResponseNeverDropsTheOnlyContentOrAnUnfinishedMarker() {
        for (speech in listOf("只给了结论。", "结论后有未完成的标记【正", "逐字保留\n  原缩进。")) {
            allBoundaries("【口播】" + speech, Observed(speech, speech, true))
            allBoundaries("【口播】" + speech + "【正文】", Observed(speech, speech, true))
        }
    }

    @Test fun emptyAndWhitespaceFieldsFinishIdempotentlyWithoutInventingContent() {
        allBoundaries("", Observed("", "", false))
        allBoundaries("【口播】", Observed("", "", true))
        allBoundaries("【口播】【正文】", Observed("", "", true))
        allBoundaries("【口播】 \t【正文】正文。", Observed(" \t", "正文。", true))
        val whitespace = " \r\n\t"
        val result = observe(whitespace.map { it.toString() }, "whitespace only")
        assertFalse(result.contract)
        assertEquals(whitespace, result.response)
    }

    @Test fun legacyOrIncompleteOpeningMarkersRemainVisibleAndAreNotAContract() {
        for (raw in listOf("旧式正文。", "【正文】只有正文。", "【口", "【口播", "说明在前【口播】不能冒充头标记。")) {
            for (cut in 0..raw.length) {
                val result = observe(listOf(raw.substring(0, cut), raw.substring(cut)), "legacy=" + cut)
                assertFalse("legacy recognition is not permission to speak", result.contract)
                assertEquals(raw, result.response)
            }
        }
    }
}
