package com.mindtravel.reduction.plugin.harness.legacy.core

internal data class ReviewDecision(val functional: String, val retry: String) {
    companion object {
        fun parse(line: String, retryReview: Boolean): ReviewDecision {
            val heading = line.trim().removePrefix("**").substringBefore("**").substringBefore("。").trim().trimEnd('.', '。')
            val simple = when (heading) {
                "PASS", "FAIL", "RETRY_SAFE" -> heading
                else -> ""
            }
            if (simple.isNotEmpty()) return if (retryReview && simple != "PASS")
                ReviewDecision("", simple) else ReviewDecision(simple, "")
            val mixed = Regex("""^(?:\d+\s*)?验收[：:]\s*(PASS|FAIL)[。；;]\s*重试安全性[：:]\s*(RETRY_SAFE|FAIL)[。.]?$""")
                .matchEntire(line.trim().removePrefix("**").substringBefore("**").trim())
            return ReviewDecision(mixed?.groupValues?.get(1).orEmpty(), mixed?.groupValues?.get(2).orEmpty())
        }
    }
}
