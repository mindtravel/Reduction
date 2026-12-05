package com.mindtravel.reduction.checks.deliverybenchmarks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.skill.PromptSources
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

class LiveConversationTest {
    @Test
    fun readsTurnsCardsPromptDraftAndConfirmationTurn() {
        val directory = Files.createTempDirectory("live-case-").toFile()
        try {
            val file = File(directory, "cases.json")
            file.writeText(
                """
                {"cases":[{
                  "id":"05-test",
                  "tier":"small",
                  "turns":[{"say":"问一件旧事"},{"say":"改一条规则"},{"say":"卡好了吗","after":"delivered"}],
                  "confirmationTurn":2,
                  "liveTurnBudgetSeconds":7,
                  "cards":[{"title":"报销流程","document":"<p>旧流程</p>"}],
                  "promptDraft":"cases/drafts/assistant-dialogue.draft.txt",
                  "persona":"想记一张卡",
                  "note":"说明"
                }]}
                """.trimIndent(),
            )
            val cases = BenchmarkCases.read(file)
            assertEquals(1, cases.size)
            val case = cases.single()
            assertNull(case.request)
            assertEquals(listOf("问一件旧事", "改一条规则", "卡好了吗"), case.turns.map { it.say })
            assertNull(case.turns[0].after)
            assertEquals("delivered", case.turns[2].after)
            assertEquals(2, case.confirmationTurn)
            assertEquals(7L, case.liveTurnBudgetSeconds)
            assertEquals(listOf("报销流程"), case.cards.map { it.title })
            assertEquals("<p>旧流程</p>", case.cards.single().document)
            assertEquals("cases/drafts/assistant-dialogue.draft.txt", case.promptDraft)
            assertEquals("说明", case.note)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun refusesATurnWithAnUnknownAfterValue() {
        val directory = Files.createTempDirectory("live-case-bad-").toFile()
        try {
            val file = File(directory, "cases.json")
            file.writeText(
                """{"cases":[{"id":"bad","tier":"small","turns":[{"say":"走","after":"tomorrow"}],"confirmationTurn":1}]}""",
            )
            val failure = assertThrows(IllegalArgumentException::class.java) { BenchmarkCases.read(file) }
            assertTrue(failure.message!!.contains("after=tomorrow"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun hardChecksPassOnlyWhenOneRequestAppearsAtConfirmationWithACard() {
        val passed = LiveCaseChecks.evaluate(records(0, 0, 0, 1, 0), confirmationTurn = 4, cardExists = true)
        assertTrue(passed.passed)
        assertNull(passed.failure)
    }

    @Test
    fun aRequestBeforeConfirmationFailsAndNamesTheTurn() {
        val failed = LiveCaseChecks.evaluate(records(1, 0, 0, 0, 0), confirmationTurn = 4, cardExists = true)
        assertFalse(failed.passed)
        assertTrue(failed.failure!!, failed.failure.contains("第1轮"))
    }

    @Test
    fun twoRequestsOrAMissingCardFail() {
        val two = LiveCaseChecks.evaluate(records(0, 0, 0, 1, 1), confirmationTurn = 4, cardExists = true)
        assertFalse(two.passed)
        assertTrue(two.failure!!, two.failure.contains("2张工单"))
        val noCard = LiveCaseChecks.evaluate(records(0, 0, 0, 1, 0), confirmationTurn = 4, cardExists = false)
        assertFalse(noCard.passed)
        assertEquals("最后没有卡片", noCard.failure)
    }

    @Test
    fun parsesAValidJudgeVerdict() {
        val verdict = LiveCaseJudge.parse(
            """{"turns":[{"turn":1,"answered":true,"why":"读卡回答"},{"turn":2,"answered":true,"why":"直接回答"}],
                "card":{"captures_agreement":true,"missing":[],"why":"写下了改后的规则"},"pass":true}""",
        )
        assertEquals(2, verdict.turns.size)
        assertEquals(1, verdict.turns.single { it.turn == 1 }.turn)
        assertTrue(verdict.turns.all { it.answered })
        assertTrue(verdict.card.capturesAgreement)
        assertTrue(verdict.card.missing.isEmpty())
        assertTrue(verdict.pass)
    }

    @Test
    fun rejectsUnparseableOrIncompleteJudgeOutput() {
        assertThrows(IllegalArgumentException::class.java) { LiveCaseJudge.parse("not json") }
        assertThrows(IllegalArgumentException::class.java) {
            LiveCaseJudge.parse("""{"turns":[],"card":{"captures_agreement":true,"missing":[],"why":"ok"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LiveCaseJudge.parse("""{"turns":[{"turn":1,"answered":true}],"card":{"captures_agreement":true,"missing":[],"why":"ok"},"pass":true}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LiveCaseJudge.parse("""{"turns":[{"turn":1,"answered":"yes","why":"x"}],"card":{"captures_agreement":true,"missing":[],"why":"ok"},"pass":true}""")
        }
    }

    @Test
    fun firstJudgeFailureNamesTheTurnOrTheCard() {
        val turns = records(0, 0, 0, 0, 0)
        val missingTurn = LiveCaseJudge.parse(
            """{"turns":[{"turn":1,"answered":true,"why":"ok"}],"card":{"captures_agreement":true,"missing":[],"why":"ok"},"pass":true}""",
        )
        assertEquals("judge 缺少第2轮判断", LiveCaseJudge.firstFailure(missingTurn, turns))
        val unanswered = LiveCaseJudge.parse(
            """{"turns":[{"turn":1,"answered":false,"why":"说去查"}],"card":{"captures_agreement":true,"missing":[],"why":"ok"},"pass":false}""",
        )
        assertTrue(LiveCaseJudge.firstFailure(unanswered, turns)!!.contains("第1轮没有回答"))
    }

    @Test
    fun readsToolCallsFromTheRetainedModelResponseData() {
        val directory = Files.createTempDirectory("live-tools-").toFile()
        val log = DiagnosticLog(directory)
        try {
            val trace = "live-tools-trace"
            // Recorded shape from a real model.response: the envelope keeps the stream rows in dataRef.
            val data = JSONObject(
                """
                {"boundary":"gateway.output","events":[
                  {"sequence":1,"elapsedNs":10,"type":"tool_call_delta","index":0,"callId":"call_0_read","name":"read_card","arguments":"{\"card_ref\":\"报销流程\"}"},
                  {"sequence":2,"elapsedNs":20,"type":"tool_call_delta","index":0,"arguments":""},
                  {"sequence":3,"elapsedNs":30,"type":"finished","reason":"tool_calls"}
                ],"content":"","streamComplete":true,"doneObserved":true,"elapsedNs":40}
                """.trimIndent(),
            )
            log.context(trace, "model", JSONObject().put("requestId", "request-1").put("model", "deepseek-flash")
                .put("provider", "deepseek").put("providerVersion", "fixture").put("adapterVersion", "fixture"))
                .event("model.response", data, "ok", eventId = "response-1")
            assertEquals(listOf("read_card"), AssistantTurnTools.read(log, trace))
        } finally {
            log.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun writesTheDraftIntoThisRunsOwnProfileOnly() {
        val directory = Files.createTempDirectory("live-prompt-").toFile()
        try {
            val casesRoot = File(directory, "benchmarks").apply { mkdirs() }
            val draft = "这次运行专用的助手对话提示词。"
            File(casesRoot, "cases/drafts").mkdirs()
            File(casesRoot, "cases/drafts/assistant-dialogue.draft.txt").writeText(draft)
            val config = File(directory, "config").apply { mkdirs() }
            val case = BenchmarkCase(
                id = "05-test", tier = "small", request = null, attachment = null, workspace = null,
                turns = listOf(BenchmarkTurn("记成卡片")),
                promptDraft = "cases/drafts/assistant-dialogue.draft.txt", confirmationTurn = 1,
            )
            installPrompts(config, case, casesRoot)
            assertEquals(draft, File(config, "workflow/prompts/assistant-dialogue.txt").readText().trim())
            assertEquals(draft, PromptPack.resource("workflow/assistant-dialogue").body)
        } finally {
            PromptSources.clear()
            directory.deleteRecursively()
        }
    }

    private fun records(vararg requests: Int): List<TurnRecord> = requests.mapIndexed { index, created ->
        TurnRecord(index + 1, "第${index + 1}轮", 100L, emptyList(), created, "回复", false)
    }
}
