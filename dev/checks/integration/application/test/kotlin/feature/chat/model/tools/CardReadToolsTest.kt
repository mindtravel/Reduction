package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.checks.application.testLibrary
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class CardReadToolsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun discoveryAndStableIdReadingFollowDocumentedStatesWithoutWriting() {
        val folder = temporary.newFolder()
        val repository = CardRepository(testLibrary(folder), File(folder, "render"))
        val name = "Reduction/需求·短期"
        val first = repository.create(name, "FIRST_BODY", "首份需求记录").value
        val second = repository.create(name, "SECOND_BODY", "另一份需求记录").value
        val unrelated = repository.create("私人/其他", "UNREAD_BODY", "无关资料").value
        val original = repository.list()
        var active = true
        val registry = ToolRegistry(CardReadTools({ repository }, checkAccess = {
            if (!active) throw ToolProblem("permission", "测试读取授权已撤销")
        }).tools())
        fun call(tool: String, field: String, value: String) = registry.executeWithOutcome(tool, JSONObject().put(field, value).toString())
        fun read(ref: String) = JSONObject(call("read_card", "card_ref", ref).text)
        fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)
        val traces = JSONArray()

        val search = call("search_cards", "query", "Reduction 短期")
        assertEquals(ToolExecution.Status.SUCCEEDED, search.status)
        val found = JSONObject(search.text)
        assertEquals("matches", found.getString("status"))
        assertEquals(2, found.getInt("total"))
        val candidates = found.getJSONArray("cards")
        assertEquals(setOf(first, second), (0 until candidates.length()).map { candidates.getJSONObject(it).getString("id") }.toSet())
        for (index in 0 until candidates.length()) {
            val candidate = candidates.getJSONObject(index)
            assertEquals(name, candidate.getString("name"))
            assertTrue(candidate.has("purpose") && candidate.has("updatedAt"))
        }
        assertFalse(search.text.contains("FIRST_BODY") || search.text.contains("SECOND_BODY") || search.text.contains(unrelated))
        assertFalse(search.text.contains("#card="))
        val selected = read(second)
        assertEquals("found", selected.getString("status"))
        assertEquals(second, selected.getJSONObject("card").getString("id"))
        assertFalse(selected.toString().contains("#card="))
        assertEquals("SECOND_BODY", selected.getString("text"))
        assertEquals(repository.lifecycleRevision(second), selected.getString("revision"))
        assertTrue(selected.getString("sha256").matches(Regex("[a-f0-9]{64}")))
        val sourceReceipt = call("read_card", "card_ref", second).receipts.single()
        assertEquals(selected.getString("sha256"), sourceReceipt.revision)
        traces.put(JSONArray().put(step("CL01", "Candidates")).put(step("CL04", "Read")))

        val ambiguous = read(name)
        assertEquals("choose", ambiguous.getString("status"))
        assertEquals(2, ambiguous.getInt("total"))
        assertFalse(ambiguous.has("text"))
        assertEquals("FIRST_BODY", read(first).getString("text"))
        traces.put(JSONArray().put(step("CL03", "Candidates")).put(step("CL04", "Read")))
        assertNull(repository.resolve("短期"))
        assertEquals(original, repository.list())

        assertEquals("FIRST_BODY", read("#card=" + first).getString("text"))
        assertEquals("renamed", repository.rename(first, "Reduction/归档/短期需求", repository.lifecycleRevision(first)).status)
        repository.create(name, "REPLACEMENT_BODY")
        assertEquals("FIRST_BODY", read(first).getString("text"))
        assertEquals("Reduction/归档/短期需求", read(first).getJSONObject("card").getString("name"))
        traces.put(JSONArray().put(step("CL02", "Read")).put(step("CL07", "Read")))

        val historic = repository.create("历史/旧名", "HISTORY_BODY").value
        assertEquals("renamed", repository.rename(historic, "历史/新名", repository.lifecycleRevision(historic)).status)
        val renamedRead = read("历史/旧名")
        assertEquals("renamed", renamedRead.getString("status"))
        assertEquals("历史/新名", renamedRead.getString("renamedTo"))
        traces.put(JSONArray().put(step("CL08", "Renamed")))

        val missing = read("完全不存在的卡片")
        assertEquals("not_found", missing.getString("status"))
        assertEquals(0, missing.getInt("total"))
        assertEquals(0, missing.getJSONArray("cards").length())
        assertFalse(missing.has("text"))
        traces.put(JSONArray().put(step("CL05", "Missing")))

        assertEquals("matches", JSONObject(call("search_cards", "query", "短期").text).getString("status"))
        active = false
        val denied = call("read_card", "card_ref", second)
        assertEquals(ToolExecution.Status.FAILED, denied.status)
        assertEquals("permission", denied.errorCode)
        assertFalse(denied.text.contains("SECOND_BODY"))
        traces.put(JSONArray().put(step("CL01", "Candidates")).put(step("CL06", "Denied")))

        val observations = temporary.newFile("card-lookup-traces.json").apply { writeText(traces.toString()) }
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }.first {
            File(it, "dev/checks/integration/application/card-lookup.mjs").isFile
        }
        val output = temporary.newFile("card-lookup-check.txt")
        val process = ProcessBuilder("node", File(root, "dev/checks/integration/application/card-lookup.mjs").path, observations.path)
            .directory(root).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Card lookup state verification timed out", process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, process.exitValue())
            print(output.readText())
        } finally { process.destroyForcibly() }
    }

    @Test fun searchPagesAndProgramLabelsUseOnlyTheHostLibraryScope() {
        val folder = temporary.newFolder()
        val repository = CardRepository(testLibrary(folder), File(folder, "render"))
        repeat(45) { repository.create("可读/笔记$it", "BODY_$it", "查询范围") }
        repository.create("其他/隐藏", "HIDDEN_BODY", "查询范围")
        repository.publishTaskLedger("<p>PROGRAM_BODY</p>", "任务状态")
        val registry = ToolRegistry(CardReadTools({ repository }, mayRead = { it.startsWith("可读/") || it == CardRepository.TASK_LEDGER_ID }).tools())
        val first = JSONObject(registry.execute("search_cards", """{"query":"查询范围"}"""))
        assertEquals(45, first.getInt("total"))
        assertEquals(40, first.getJSONArray("cards").length())
        val second = JSONObject(registry.execute("search_cards", JSONObject().put("query", "查询范围").put("offset", first.getInt("nextOffset")).toString()))
        assertEquals(5, second.getJSONArray("cards").length())
        val ledger = JSONObject(registry.execute("read_card", """{"card_ref":"任务账本"}"""))
        assertEquals(CardRepository.TASK_LEDGER_ID, ledger.getJSONObject("card").getString("id"))
        assertEquals("<p>PROGRAM_BODY</p>", ledger.getString("text"))
        assertEquals("not_found", JSONObject(registry.execute("read_card", """{"card_ref":"隐藏"}""")).getString("status"))
        val before = repository.list()
        assertEquals(ToolExecution.Status.FAILED, registry.executeWithOutcome("read_card", """{"card_ref":"任务账本","replace":"changed"}""").status)
        assertEquals(before, repository.list())
    }

    @Test fun historicLinksAndMissingIdsNeverSelectKeywordOrReplacementCards() {
        val folder = temporary.newFolder()
        val repository = CardRepository(testLibrary(folder), File(folder, "render"))
        val original = repository.create("原目录/需求", "ORIGINAL_BODY").value
        val registry = ToolRegistry(CardReadTools({ repository }).tools())
        fun read(ref: String) = JSONObject(registry.execute("read_card", JSONObject().put("card_ref", ref).toString()))
        assertEquals("renamed", repository.rename(original, "归档/原需求", repository.lifecycleRevision(original)).status)
        val oldName = read("原目录/需求")
        assertEquals("renamed", oldName.getString("status"))
        assertEquals("归档/原需求", oldName.getString("renamedTo"))
        repository.create("原目录/需求", "REPLACEMENT_BODY", original)
        assertEquals("ORIGINAL_BODY", read("#card=原目录%2F需求").getString("text"))
        assertTrue(repository.delete(original, repository.lifecycleRevision(original)))
        assertEquals("not_found", read(original).getString("status"))
        assertEquals("not_found", read("#card=" + original).getString("status"))
        assertEquals("not_found", read("#card=原目录%2F需求").getString("status"))
        assertEquals("not_found", read("#card=REPLACEMENT_BODY").getString("status"))
        assertEquals("REPLACEMENT_BODY", read("原目录/需求").getString("text"))
        val legacy = repository.create("旧格式身份", "LEGACY_BODY", id = com.mindtravel.reduction.runtime.api.materials.CardId("legacy-card")).value
        assertTrue(repository.delete(legacy, repository.lifecycleRevision(legacy)))
        repository.create("其他候选", "OTHER_BODY", legacy)
        assertEquals("not_found", read(legacy).getString("status"))
    }
}
