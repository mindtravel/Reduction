package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.QuotaExhaustedException
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.model.AccountBalance
import com.mindtravel.reduction.runtime.model.AccountTarget
import com.mindtravel.reduction.runtime.model.EndpointTarget
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.model.ModelAccounts
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * Reads a balance the way the provider's catalogue row declares it. The key is sent only when the
 * role uses the provider's own address, and only to the declared address of the same host.
 */
fun catalogAccount(target: AccountTarget, client: OkHttpClient? = null): ModelAccount? {
    val provider = ModelPlugins.provider(target.provider) ?: return null
    val query = provider.balance ?: return null
    val base = target.baseUrl.trim().trimEnd('/')
    if (target.key.isBlank() || base.isNotEmpty() && base !in provider.officialBaseUrls) return null
    val reply = try {
        ProbeHttp(EndpointTarget(query.url, target.key, ""), mapOf("Authorization" to "Bearer " + target.key),
            client = client).get("")
    } catch (_: java.io.IOException) { return null }
    if (!reply.ok) return null
    return balanceAnswer(query, reply.json ?: return null)
}

/** The account in a balance answer, by the declared field names; null when the answer has none of them. */
fun balanceAnswer(query: ModelPlugins.BalanceQuery, answer: JSONObject): ModelAccount? {
    val rows = if (query.list.isEmpty()) listOf(answer)
        else answer.optJSONArray(query.list)?.let { array -> (0 until array.length()).mapNotNull(array::optJSONObject) }.orEmpty()
    val balances = rows.mapNotNull { row ->
        val amount = row.opt(query.amount)?.takeUnless { it === JSONObject.NULL }?.toString()?.trim()
        amount?.takeIf { it.toBigDecimalOrNull() != null }
            ?.let { AccountBalance(it, if (query.currency.isEmpty()) "" else row.optString(query.currency)) }
    }
    val exhausted = query.available.isNotEmpty() && answer.opt(query.available) == false
    return ModelAccount(balances = balances, exhausted = exhausted).takeIf { it.known }
}

/**
 * A 402 from a Chat Completions address means the account has no money left. It becomes the one
 * quota failure the host shows and never retries; any other refusal passes through unchanged.
 */
fun quotaFailure(failure: HttpStatusException, provider: String, host: String): Exception {
    if (failure.status != 402) return failure
    ModelAccounts.forget()
    val name = runCatching { ModelPlugins.provider(provider)?.name }.getOrNull().orEmpty().ifBlank { host }
    return QuotaExhaustedException(name, QuotaExhaustedException.Kind.BALANCE, cause = failure)
}
