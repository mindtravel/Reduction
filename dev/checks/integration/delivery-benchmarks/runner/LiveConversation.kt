package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import org.json.JSONArray
import org.json.JSONObject

/** The tools whose calls make the assistant say it is going to look something up. */
internal val LIVE_READ_TOOLS = CardReadTools.names +
    setOf(WorkspaceAssistantProtocol.READ_RESULT, WorkspaceAssistantProtocol.ASK_WORKSPACE)

/** What one live turn measured, independent of the model that judged the words. */
internal data class TurnRecord(
    val turn: Int,
    val say: String,
    val elapsedMs: Long,
    val toolCalls: List<String>,
    val requestsCreated: Int,
    val reply: String,
    val slow: Boolean,
    /** Projects a request was handed to in this turn. */
    val requestProjects: List<String> = emptyList(),
    /** The brief the assistant wrote for each request this turn handed over. */
    val requestBriefs: List<String> = emptyList(),
    /** Everything pushed to the speech channel in this turn, in order; the last entry is the reply. */
    val spoken: List<String> = emptyList(),
)

/** The first hard fact that failed, or null when every cheap check passed. */
internal data class HardCheckResult(val passed: Boolean, val failure: String?) {
    companion object {
        val PASSED = HardCheckResult(true, null)
    }
}

/** The one rule set: beta hands the user's own words to one live ticket and checks its inputs. */
internal enum class LiveRuleSet(val label: String) {
    BETA("beta 规则（一张工单 + 执行者输入自足）"),
}

/**
 * What the beta run's own records say the worker received: the ticket count, the text of the
 * ticket's origin and inputs, and the follow-up messages that reached that live ticket.
 */
internal data class BetaTicketFacts(
    val ticketCount: Int,
    val workerInputs: List<String>,
    val deliveredFollowUps: List<String>,
)

/**
 * The request text each trigger in a workspace read carries. The read exposes it as the trigger
 * preview; the benchmark reads it through the same `BenchmarkChain.read("personal")` a person uses.
 */
internal object LiveCaseRequests {
    fun briefs(read: JSONObject): List<String> {
        val triggers = read.optJSONArray("triggers") ?: return emptyList()
        return (0 until triggers.length()).mapNotNull { index ->
            triggers.optJSONObject(index)?.optString("preview")?.takeIf(String::isNotBlank)
        }
    }
}

/** What the turn said before its own reply: the look-up announcement and any hand-over sentence. */
internal val TurnRecord.spokenBeforeReply: List<String>
    get() {
        val reply = spoken.indexOfLast { !isControlSpeech(this, it) }
        return if (reply < 0) spoken else spoken.take(reply)
    }

private fun isWaiting(text: String): Boolean = text.trim() == ChatController.WAITING

private fun isHandedOver(text: String): Boolean = text.trim().let { it.startsWith("已交给") && it.endsWith("。") }

private fun isControlSpeech(turn: TurnRecord, text: String): Boolean =
    isWaiting(text) || isHandedOver(text) || turn.requestProjects.any { text.trim() == ChatController.handedOver(it) }

/**
 * The checks that need no model, judged from the outcome: a card exists, and each chain's own
 * hand-over rules hold. The old chain additionally judges the rewritten briefs and the assistant's
 * spoken cues; beta judges the ticket and what its worker actually received. Ordered so the first
 * deviation names the turn that caused it.
 */
internal object LiveCaseChecks {
    fun evaluate(
        turns: List<TurnRecord>,
        cardExists: Boolean,
        requestBriefs: List<String>,
        conversation: List<String>,
        ruleSet: LiveRuleSet = LiveRuleSet.BETA,
        beta: BetaTicketFacts? = null,
        requiredWorkerRules: List<String> = emptyList(),
    ): HardCheckResult {
        if (turns.isEmpty()) return HardCheckResult(false, "没有可测量的轮次")
        val facts = beta ?: return HardCheckResult(false, "beta 规则缺少工单输入记录")
        if (facts.ticketCount != 1) {
            return HardCheckResult(false, "beta 对话应只产生一张工单，实际 ${facts.ticketCount} 张")
        }
        // A live ticket must keep receiving the conversation: with more than one turn, the
        // worker needs more than the origin trigger. The rules check below then proves the
        // particular follow-ups (and their rules) actually arrived.
        if (turns.size > 1 && facts.deliveredFollowUps.isEmpty() && facts.workerInputs.size <= 1) {
            return HardCheckResult(false, "后续消息没有送到正在执行的工单")
        }
        val received = facts.workerInputs.joinToString("\n")
        requiredWorkerRules.firstOrNull { it !in received }?.let { rule ->
            return HardCheckResult(false, "执行者的输入缺少用户说过的规则「$rule」")
        }
        if (!cardExists) return HardCheckResult(false, "最后没有卡片")
        return HardCheckResult.PASSED
    }
}

internal data class JudgeTurnVerdict(val turn: Int, val answered: Boolean, val why: String)
internal data class JudgeCardVerdict(
    val capturesAgreement: Boolean,
    val missing: List<String>,
    val single: Boolean,
    val why: String,
)
internal data class JudgeVerdict(val turns: List<JudgeTurnVerdict>, val card: JudgeCardVerdict, val pass: Boolean)

/** Strict parser for the one judge call: every field must be present with the documented type. */
internal object LiveCaseJudge {
    fun parse(raw: String): JudgeVerdict {
        val root = try {
            JSONObject(raw.trim())
        } catch (failure: Exception) {
            throw IllegalArgumentException("判定不是 JSON 对象", failure)
        }
        fun int(value: JSONObject, name: String): Int {
            val found = value.opt(name) as? Number ?: throw IllegalArgumentException("判定缺少字段 $name")
            return found.toInt()
        }
        fun bool(value: JSONObject, name: String): Boolean {
            val found = value.opt(name) ?: throw IllegalArgumentException("判定缺少字段 $name")
            return found as? Boolean ?: throw IllegalArgumentException("判定的 $name 类型不对")
        }
        fun text(value: JSONObject, name: String): String {
            val found = value.opt(name) ?: throw IllegalArgumentException("判定缺少字段 $name")
            return found as? String ?: throw IllegalArgumentException("判定的 $name 类型不对")
        }
        fun array(value: JSONObject, name: String): JSONArray {
            val found = value.opt(name) ?: throw IllegalArgumentException("判定缺少字段 $name")
            return found as? JSONArray ?: throw IllegalArgumentException("判定的 $name 类型不对")
        }
        fun obj(value: JSONObject, name: String): JSONObject {
            val found = value.opt(name) ?: throw IllegalArgumentException("判定缺少字段 $name")
            return found as? JSONObject ?: throw IllegalArgumentException("判定的 $name 类型不对")
        }
        val turns = array(root, "turns")
        val parsedTurns = (0 until turns.length()).map { index ->
            val row = turns.opt(index) as? JSONObject ?: throw IllegalArgumentException("判定 turns[$index] 不是对象")
            JudgeTurnVerdict(int(row, "turn"), bool(row, "answered"), text(row, "why"))
        }
        val card = obj(root, "card")
        val missing = array(card, "missing")
        val parsedMissing = (0 until missing.length()).map { index ->
            missing.opt(index) as? String ?: throw IllegalArgumentException("判定 card.missing[$index] 不是文本")
        }
        return JudgeVerdict(
            turns = parsedTurns,
            card = JudgeCardVerdict(
                capturesAgreement = bool(card, "captures_agreement"),
                missing = parsedMissing,
                single = bool(card, "single"),
                why = text(card, "why"),
            ),
            pass = bool(root, "pass"),
        )
    }

    /** The first judge item that failed, in the same order the verdict reports it. */
    fun firstFailure(verdict: JudgeVerdict, turns: List<TurnRecord>): String? {
        for (turn in turns) {
            val judged = verdict.turns.firstOrNull { it.turn == turn.turn }
                ?: return "judge 缺少第${turn.turn}轮判断"
            if (!judged.answered) return "第${turn.turn}轮没有回答：${judged.why}"
        }
        if (!verdict.card.capturesAgreement) return "卡片没有写上谈定的内容：${verdict.card.why}"
        if (verdict.card.missing.isNotEmpty()) return "卡片缺少：" + verdict.card.missing.joinToString("、")
        if (!verdict.card.single) return "约定散落在多张卡里：${verdict.card.why}"
        if (!verdict.pass) return "judge 判定不通过"
        return null
    }
}

/**
 * The assistant's tool calls in one conversation trace, read from the model responses the runner
 * already stores. Deltas of the same call are one call.
 */
internal object AssistantTurnTools {
    fun read(log: DiagnosticLog, traceId: String): List<String> {
        val rows = runCatching { log.readTrace(traceId) }.getOrNull() ?: return emptyList()
        val byCall = LinkedHashMap<String, String>()
        for (index in 0 until rows.length()) {
            val event = rows.optJSONObject(index) ?: continue
            if (event.optString("eventType") != "model.response") continue
            // readTrace returns the event envelope; the stream rows live in the retained event data.
            val dataRef = event.optJSONObject("dataRef") ?: continue
            val data = runCatching { JSONObject(log.readEvidence(dataRef).toString(Charsets.UTF_8)) }.getOrNull() ?: continue
            val streamEvents = data.optJSONArray("events") ?: continue
            for (position in 0 until streamEvents.length()) {
                val row = streamEvents.optJSONObject(position) ?: continue
                if (row.optString("type") != "tool_call_delta") continue
                val name = row.optString("name").takeIf(String::isNotBlank) ?: continue
                val callId = row.optString("callId").takeIf(String::isNotBlank) ?: "index-${row.optInt("index")}-$position"
                byCall[callId] = name
            }
        }
        return byCall.values.toList()
    }
}
