package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import org.json.JSONArray
import org.json.JSONObject

/** The same explanation and decision are stored, shown in the task, and sent to its conversation. */
internal data class ChiefOutcome(val reason: String, val question: String) {
    companion object {
        private val restoreEnvironment = Regex("""(?:能否|能不能|能|可以|可否|请)(?:帮忙|帮我|先|在(?:原单|当前会话|当前工作区)中?)?(?:恢复|修复|接入|配置|启用|提供)[^。，；？?]{0,90}(?:工作区入口|工作区|开发环境|执行环境|运行环境)(?:，让(?:我们|我|助手)[^。，；？?]{1,40})?(?:吗|么)?[？?]""")

        private fun environmentOnly(t: JSONObject, question: String, nodes: List<JSONObject>): Boolean {
            // A request for a sample, a grant, or a choice can still be actionable on a broken
            // run. Only the request to restore the unavailable runtime itself is operational.
            if (!restoreEnvironment.matches(question) || listOf("或","授权","同意","批准","并附","并提供").any(question::contains)) return false
            val missing = t.optJSONObject("deliveryProgress")?.optJSONArray("missing")?.objects().orEmpty()
            if (missing.isNotEmpty() && missing.all { it.optString("kind") in setOf("card","card_action") } &&
                nodes.any { it.optString("stopReason")=="missing_artifact" } && !t.optBoolean("usePersonalCards")) return true
            return nodes.any { it.optString("output").contains("No usable execution environment is available") }
        }

        fun blocked(t: JSONObject): ChiefOutcome {
            val nodes = (t.optJSONArray("nodes") ?: JSONArray()).objects()
            val finished = nodes.count { it.optString("status") == "done" }
            val stage = t.optString("failedPhase").ifBlank {
                when { nodes.isEmpty() -> "安排分工"; finished == nodes.size -> "汇总结果"; else -> "执行分工" }
            }
            val progress = t.optJSONObject("deliveryProgress")
            val missing = progress?.getJSONArray("missing")?.objects().orEmpty()
            val raw = t.optString("error").trim().ifEmpty { "该步骤没有留下完成回执" }
            val reason = buildString {
                append(stage).append("未完成：").append(raw.trimEnd('。')).append("。")
                if (progress != null && progress.getJSONArray("fulfilled").length()+missing.size>0) append(StaffDeliveries.summary(progress))
                else if (finished>0) append("已保留 ").append(finished).append(" 项执行结果。")
            }
            return ChiefOutcome(reason, userQuestion(t))
        }

        fun userQuestion(t: JSONObject): String {
            val supplied = t.optString("userQuestion").trim()
            if (supplied.isBlank() || t.optString("questionSource") != "chief" ||
                t.optString("status") !in setOf("paused", "done")) return ""
            val nodes = t.optJSONArray("nodes")?.objects().orEmpty()
            return supplied.takeUnless { environmentOnly(t,it,nodes) }.orEmpty()
        }
    }
}
