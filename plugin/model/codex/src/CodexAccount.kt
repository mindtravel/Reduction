package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.api.QuotaExhaustedException
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.model.ModelAccounts
import com.mindtravel.reduction.runtime.model.UsageWindow
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

/** The ChatGPT plan and usage windows as App Server reports them (`account/read`, `account/rateLimits/read`). */
internal object CodexAccount {
    const val SERVICE = "ChatGPT 订阅"

    fun plan(account: JSONObject?): String {
        val type = account?.takeIf { it.optString("type") == "chatgpt" }?.optString("planType").orEmpty()
        if (type.isBlank() || type == "unknown") return ""
        val name = PLANS[type] ?: type.split('_').joinToString(" ") { it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) } }
        return "ChatGPT $name"
    }

    /** The windows of one rate-limit snapshot, primary first. */
    fun windows(snapshot: JSONObject?): List<UsageWindow> = listOf("primary", "secondary").mapNotNull { name ->
        val window = snapshot?.optJSONObject(name) ?: return@mapNotNull null
        if (!window.has("usedPercent")) return@mapNotNull null
        UsageWindow(window.getInt("usedPercent").coerceIn(0, 100),
            window.optLong("resetsAt").takeIf { window.has("resetsAt") && !window.isNull("resetsAt") && it > 0 },
            label(window.optLong("windowDurationMins")))
    }

    fun account(account: JSONObject?, limits: JSONObject?): ModelAccount {
        val snapshot = limits?.optJSONObject("rateLimits")
        val windows = windows(snapshot)
        val exhausted = limits?.opt("ordinaryUsageAllowed") == false || snapshot?.optString("rateLimitReachedType").orEmpty().isNotBlank()
        return ModelAccount(plan = plan(account), windows = windows, exhausted = exhausted)
    }

    /** When a full window starts over; the latest of the full ones, since work needs every one free. */
    fun resetsAt(snapshot: JSONObject?): Instant? = windows(snapshot).filter { it.usedPercent >= 100 }
        .mapNotNull { it.resetsAt }.maxOrNull()?.let(Instant::ofEpochSecond)

    /** A turn error whose code says the plan's usage is used up, as the one quota failure. */
    fun exhausted(error: JSONObject?, latest: JSONObject?): ModelFailure? {
        if (error?.opt("codexErrorInfo") != "usageLimitExceeded") return null
        ModelAccounts.forget()
        val quota = QuotaExhaustedException(SERVICE, QuotaExhaustedException.Kind.USAGE, resetsAt(latest))
        return ModelFailure(ModelFailureKind.PROVIDER_FAILURE, quota.message.orEmpty(), quota)
    }

    private fun label(minutes: Long): String = when {
        minutes <= 0 -> ""
        minutes == 7L * 24 * 60 -> "每周"
        minutes % (24 * 60) == 0L -> "${minutes / (24 * 60)} 天"
        minutes % 60 == 0L -> "${minutes / 60} 小时"
        else -> "$minutes 分钟"
    }

    private val PLANS = mapOf("free" to "Free", "go" to "Go", "plus" to "Plus", "pro" to "Pro", "prolite" to "Pro Lite",
        "promax" to "Pro Max", "team" to "Team", "business" to "Business", "enterprise" to "Enterprise", "edu" to "Edu")
}
