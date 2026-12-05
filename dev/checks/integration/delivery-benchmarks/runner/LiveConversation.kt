package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject

/** What one live turn measured, independent of the model that judged the words. */
internal data class TurnRecord(
    val turn: Int,
    val say: String,
    val elapsedMs: Long,
    val toolCalls: List<String>,
    val requestsCreated: Int,
    val reply: String,
    val slow: Boolean,
)

/** The first hard fact that failed, or null when every cheap check passed. */
internal data class HardCheckResult(val passed: Boolean, val failure: String?) {
    companion object {
        val PASSED = HardCheckResult(true, null)
    }
}

/**
 * The checks that need no model: a request may only appear in the confirmation turn, the whole
 * run files exactly one, and the personal library holds a card at the end. Ordered so the first
 * deviation names the turn that caused it.
 */
internal object LiveCaseChecks {
    fun evaluate(turns: List<TurnRecord>, confirmationTurn: Int, cardExists: Boolean): HardCheckResult {
        if (turns.isEmpty()) return HardCheckResult(false, "没有可测量的轮次")
        if (confirmationTurn !in 1..turns.size) {
            return HardCheckResult(false, "确认轮次 $confirmationTurn 不在 1..${turns.size}")
        }
        for (turn in turns) {
            if (turn.turn < confirmationTurn && turn.requestsCreated > 0) {
                return HardCheckResult(false, "第${turn.turn}轮在确认前创建了${turn.requestsCreated}张工单")
            }
        }
        val total = turns.sumOf { it.requestsCreated }
        if (total != 1) return HardCheckResult(false, "全程创建了${total}张工单，应恰好1张")
        val confirmation = turns.single { it.turn == confirmationTurn }
        if (confirmation.requestsCreated != 1) {
            return HardCheckResult(false, "确认轮第${confirmationTurn}轮应创建1张工单，实际${confirmation.requestsCreated}张")
        }
        if (!cardExists) return HardCheckResult(false, "最后没有卡片")
        return HardCheckResult.PASSED
    }
}

internal data class JudgeTurnVerdict(val turn: Int, val answered: Boolean, val why: String)
internal data class JudgeCardVerdict(val capturesAgreement: Boolean, val missing: List<String>, val why: String)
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
