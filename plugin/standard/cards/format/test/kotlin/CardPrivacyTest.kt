package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Random

class CardPrivacyTest {
    private fun cases(): JSONArray = JSONObject(requireNotNull(javaClass.getResourceAsStream(
        "/com/mindtravel/reduction/plugin/standard/cards/format/privacy-cases.json")).bufferedReader().use { it.readText() }).getJSONArray("cases")

    @Test fun sharedGrammarCasesProduceObservedPublicProjectionStates() {
        val trace = java.nio.file.Files.createTempFile("card-privacy", ".json").toFile().apply { deleteOnExit() }
        val scenarios = JSONArray()
        val fixtures = cases()
        for (index in 0 until fixtures.length()) {
            val case = fixtures.getJSONObject(index)
            val id = case.getString("id")
            val source = case.getString("source")
            val markdown = case.optString("format") == "markdown"
            fun inspect() = if (markdown) CardPrivacy.inspectMarkdown(source) else CardPrivacy.inspectHtml(source)
            fun project(value: String, reject: Boolean = false) =
                if (markdown) CardPrivacy.projectMarkdown(value, reject) else CardPrivacy.projectHtml(value, reject)
            val records = JSONArray()
            fun step(event: String, state: String, evidence: JSONObject) {
                records.put(JSONObject().put("event", event).put("state", state).put("evidence", evidence))
            }
            if (!case.getBoolean("valid")) {
                val failure = runCatching { project(source) }.exceptionOrNull()
                assertTrue("$id must reject invalid privacy syntax; got $failure", failure is IllegalArgumentException)
                assertTrue("$id has no actionable position", failure!!.message.orEmpty().contains("位置"))
                step("PR03", "Rejected", JSONObject().put("exception", failure.javaClass.name).put("message", failure.message))
            } else {
                val result = runCatching { inspect() }
                assertTrue("$id was rejected: ${result.exceptionOrNull()}", result.isSuccess)
                val analysis = result.getOrThrow()
                assertEquals("$id marker classification", case.getBoolean("hasPrivate"), analysis.hasPrivate)
                step(if (analysis.hasPrivate) "PR02" else "PR01", if (analysis.hasPrivate) "Marked" else "Clear",
                    JSONObject().put("containerCount", analysis.ranges.size).put("source", source))
                val projected = project(source)
                assertEquals("$id public bytes", case.getString("public"), projected)
                step(if (analysis.hasPrivate) "PR05" else "PR04", "Public", JSONObject().put("public", projected))
                assertEquals("$id must be idempotent", projected, project(projected))
                step("PR07", "Public", JSONObject().put("repeatedPublic", project(projected)))
                if (analysis.hasPrivate) {
                    val blocked = runCatching { project(source, true) }.exceptionOrNull()
                    assertTrue("$id reject policy allowed a container", blocked is IllegalArgumentException)
                    scenarios.put(JSONObject().put("id", "$id-reject").put("records", JSONArray()
                        .put(JSONObject().put("event", "PR02").put("state", "Marked").put("evidence",
                            JSONObject().put("containerCount", analysis.ranges.size)))
                        .put(JSONObject().put("event", "PR06").put("state", "Rejected").put("evidence",
                            JSONObject().put("message", blocked!!.message)))))
                } else assertEquals("$id unmarked reject-policy bytes", source, project(source, true))
            }
            scenarios.put(JSONObject().put("id", id).put("records", records))
        }
        trace.writeText(JSONObject().put("schema", 1).put("contract", "card-privacy").put("scenarios", scenarios).toString(2))
        val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
        val repository = assets.parentFile.parentFile.parent
        val process = ProcessBuilder("node",
            File(repository, "dev/checks/plugin/standard/cards/format/card-privacy.mjs").path,
            "--trace", trace.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertTrue("CARD privacy state machine check failed:\n$output", process.waitFor() == 0)
    }

    @Test fun nestedRangesRetainTheirAuthoredBoundaries() {
        val source = "🌟<card-private id='outer'>A<card-private>秘密</card-private>B</card-private>终"
        val ranges = CardPrivacy.inspectHtml(source).ranges
        assertEquals(2, ranges.size)
        for (range in ranges) {
            assertTrue(source.substring(range.start, range.opening).startsWith("<card-private"))
            assertEquals("</card-private>", source.substring(range.closing, range.end))
        }
        assertTrue(ranges[0].opening < ranges[1].start && ranges[1].end < ranges[0].closing)
        assertEquals("🌟终", CardPrivacy.projectHtml(source))
    }

    @Test fun projectionPreservesAllPublicBytesAcrossGeneratedNestedComponents() {
        val random = Random(7319)
        repeat(120) { index ->
            val prefix = "<p title='data-card-privacy'>公开 ${random.nextLong()} 🌟</p>\r\n"
            val suffix = "\n<pre>&lt;card-private&gt;示例 $index</pre>"
            val hidden = "<card-private><figure><img data-attachment='media:" + "a".repeat(32) +
                "'><figcaption>秘密$index</figcaption></figure>\n" +
                "<card-private><table><tr><td>${random.nextInt()}</td></tr></table></card-private></card-private>"
            assertEquals(prefix + suffix, CardPrivacy.projectHtml(prefix + hidden + suffix))
        }
        val long = "汉字🌟 data-card-privacy\n".repeat(8000)
        assertEquals("<pre>$long</pre>", CardPrivacy.projectHtml("<pre>$long</pre>"))
    }

    @Test fun malformedPrivacyCannotBeRepairedIntoPublicContent() {
        val valid = "<card-private><p>PRIVATE_SENTINEL</p></card-private>"
        for (source in listOf(valid.replace("</card-private>", ""),
            valid.replace("<card-private>", "<card-private/>"), valid.replace("</card-private>", "</div>"))) {
            assertThrows(source, IllegalArgumentException::class.java) { CardPrivacy.projectHtml(source) }
        }
    }
}

