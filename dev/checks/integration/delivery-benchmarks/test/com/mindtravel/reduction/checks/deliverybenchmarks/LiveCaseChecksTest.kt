package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCaseChecksTest {
    @Test
    fun passesWhenTheOutcomeIsOneCardAndEachTurnSaysWhatItShould() {
        val brief = "把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交，超过五千元还要财务复核。"
        val turns = listOf(
            turn(1, tools = listOf("read_card"), spoken = listOf(ChatController.WAITING + "\n", "旧流程是部门主任签字。")),
            turn(2, spoken = listOf("好的，改成项目经理确认。")),
            turn(3, tools = listOf("send_request"), projects = listOf("personal"), briefs = listOf(brief),
                spoken = listOf(ChatController.handedOver("personal") + "\n", "我把它交给工作区了。")),
        )
        val result = LiveCaseChecks.evaluate(turns, cardExists = true, requestBriefs = listOf(brief),
            conversation = listOf("你们上次定的报销流程是怎样的？", "旧流程是部门主任签字。"))
        assertTrue(result.failure, result.passed)
        assertNull(result.failure)
        assertEquals(listOf(ChatController.WAITING + "\n"), turns[0].spokenBeforeReply)
        assertEquals(listOf(ChatController.handedOver("personal") + "\n"), turns[2].spokenBeforeReply)
    }

    @Test
    fun failsWhenTheSameBriefIsHandedOverTwice() {
        val brief = "把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交。"
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("send_request"), projects = listOf("personal"), briefs = listOf(brief),
                spoken = listOf(ChatController.handedOver("personal") + "\n", "交了。"))),
            cardExists = true,
            requestBriefs = listOf(brief, brief),
            conversation = emptyList(),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains("同一份需求正文"))
    }

    @Test
    fun failsWhenABriefPointsBackAtTheConversation() {
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1)),
            cardExists = true,
            requestBriefs = listOf("就按刚才说的把报销流程记成一张卡片。"),
            conversation = emptyList(),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains("刚才说的"))
    }

    @Test
    fun aReadTurnMustSayTheWaitingLineExactlyOnceBeforeItsReply() {
        val missing = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("search_cards"), spoken = listOf("查到了。"))),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
        )
        assertTrue(missing.failure!!, missing.failure.contains("念了0次"))

        val twice = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("read_card"),
                spoken = listOf(ChatController.WAITING + "\n", ChatController.WAITING + "\n", "查到了。"))),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
        )
        assertTrue(twice.failure!!, twice.failure.contains("念了2次"))

        val late = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("read_result"),
                spoken = listOf("查到了。", ChatController.WAITING + "\n"))),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
        )
        assertTrue(late.failure!!, late.failure.contains("先回答"))
    }

    @Test
    fun aHandedOverTurnMustSayWhichProjectTookIt() {
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("send_request"), projects = listOf("personal"),
                briefs = listOf("把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交。"),
                spoken = listOf("交给工作区了。"))),
            cardExists = true,
            requestBriefs = listOf("把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交。"),
            conversation = emptyList(),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains(ChatController.handedOver("personal")))
    }

    @Test
    fun aTurnWithoutToolsSaysNeitherLine() {
        val waiting = LiveCaseChecks.evaluate(
            listOf(turn(1, spoken = listOf(ChatController.WAITING + "\n", "马上回答。"))),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
        )
        assertTrue(waiting.failure!!, waiting.failure.contains("没有工具调用"))

        val handed = LiveCaseChecks.evaluate(
            listOf(turn(1, spoken = listOf(ChatController.handedOver("personal") + "\n", "马上回答。"))),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
        )
        assertTrue(handed.failure!!, handed.failure.contains("没有工具调用"))
    }

    @Test
    fun neitherSpokenLineMayEnterTheSavedConversation() {
        val savedWaiting = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("read_card"),
                spoken = listOf(ChatController.WAITING + "\n", "查到了。"))),
            cardExists = true, requestBriefs = emptyList(),
            conversation = listOf("助手：" + ChatController.WAITING),
        )
        assertTrue(savedWaiting.failure!!, savedWaiting.failure.contains("保存的对话"))

        val savedHanded = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("send_request"), projects = listOf("personal"),
                briefs = listOf("把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交。"),
                spoken = listOf(ChatController.handedOver("personal") + "\n", "交了。"))),
            cardExists = true,
            requestBriefs = listOf("把报销流程记成卡片：报销单改由项目经理确认，发票仍月底前交。"),
            conversation = listOf("助手：" + ChatController.handedOver("personal")),
        )
        assertTrue(savedHanded.failure!!, savedHanded.failure.contains("保存的对话"))
    }

    @Test
    fun betaDoesNotApplyTheOldBriefAndSpokenCueRules() {
        val rules = listOf("项目经理", "月底前交", "五千")
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1, tools = listOf("read_card"), spoken = listOf("查到了。")),
                turn(2, spoken = listOf("交给工单了。"))),
            cardExists = true,
            requestBriefs = listOf("就按刚才说的，记成卡片", "就按刚才说的，记成卡片"),
            conversation = listOf("助手：就按刚才说的，记成卡片"),
            ruleSet = LiveRuleSet.BETA,
            beta = BetaTicketFacts(
                ticketCount = 1,
                workerInputs = listOf(
                    "报销单改由项目经理确认；发票月底前交；超过五千元财务复核。",
                    "发票还是月底前交，这条不变。",
                    "超过五千元的报销，项目经理确认后还要财务复核。",
                ),
                deliveredFollowUps = listOf("发票还是月底前交，这条不变。"),
            ),
            requiredWorkerRules = rules,
        )
        assertTrue(result.failure, result.passed)
    }

    @Test
    fun betaFailsWhenTheConversationCreatedMoreThanOneTicket() {
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1), turn(2)),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
            ruleSet = LiveRuleSet.BETA,
            beta = BetaTicketFacts(2, listOf("规则"), listOf("后续")),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains("只产生一张工单"))
    }

    @Test
    fun betaFailsWhenTheWorkerInputsMissAStatedRule() {
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1), turn(2)),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
            ruleSet = LiveRuleSet.BETA,
            beta = BetaTicketFacts(1, listOf("报销单改由项目经理确认。"), listOf("后续")),
            requiredWorkerRules = listOf("项目经理", "月底前交"),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains("月底前交"))
    }

    @Test
    fun betaFailsWhenFollowUpsNeverReachedTheLiveTicket() {
        val result = LiveCaseChecks.evaluate(
            listOf(turn(1), turn(2)),
            cardExists = true, requestBriefs = emptyList(), conversation = emptyList(),
            ruleSet = LiveRuleSet.BETA,
            beta = BetaTicketFacts(1, listOf("第一句"), emptyList()),
        )
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure.contains("后续消息"))
    }

    @Test
    fun aRunWithoutACardFails() {
        val result = LiveCaseChecks.evaluate(listOf(turn(1)), cardExists = false,
            requestBriefs = emptyList(), conversation = emptyList())
        assertEquals("最后没有卡片", result.failure)
    }

    @Test
    fun readsRequestBriefsFromTheWorkspaceReadShape() {
        val read = JSONObject(
            """{"triggers":[
                {"trigger_id":"t1","preview":"把报销流程记成卡片：报销单改由项目经理确认。"},
                {"trigger_id":"t2","preview":""}
            ]}""",
        )
        assertEquals(listOf("把报销流程记成卡片：报销单改由项目经理确认。"), LiveCaseRequests.briefs(read))
        assertTrue(LiveCaseRequests.briefs(JSONObject("{}")).isEmpty())
    }

    @Test
    fun aMissingSingleFieldFailsTheJudge() {
        assertThrows(IllegalArgumentException::class.java) {
            LiveCaseJudge.parse(
                """{"turns":[{"turn":1,"answered":true,"why":"ok"}],"card":{"captures_agreement":true,"missing":[],"why":"ok"},"pass":true}""",
            )
        }
    }

    @Test
    fun aScatteredAgreementFailsEvenWhenEveryWordIsThere() {
        val verdict = LiveCaseJudge.parse(
            """{"turns":[{"turn":1,"answered":true,"why":"ok"}],"card":{"captures_agreement":true,"missing":[],"single":false,"why":"改了一条在一张、加的一条在另一张"},"pass":false}""",
        )
        val failure = LiveCaseJudge.firstFailure(verdict, listOf(turn(1)))
        assertTrue(failure!!, failure.contains("约定散落在多张卡里"))
    }

    private fun turn(
        number: Int,
        tools: List<String> = emptyList(),
        projects: List<String> = emptyList(),
        briefs: List<String> = emptyList(),
        spoken: List<String> = emptyList(),
    ): TurnRecord = TurnRecord(
        turn = number,
        say = "第${number}轮",
        elapsedMs = 100L,
        toolCalls = tools,
        requestsCreated = briefs.size,
        reply = "回复",
        slow = false,
        requestProjects = projects,
        requestBriefs = briefs,
        spoken = spoken,
    )
}
