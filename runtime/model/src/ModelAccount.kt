package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Money left on an account, as the service wrote it; the amount stays text so no digit is lost. */
data class AccountBalance(val amount: String, val currency: String)

/** One usage window of a plan: how much of it is used and when it starts over. */
data class UsageWindow(
    val usedPercent: Int,
    /** Epoch seconds; null when the service did not say. */
    val resetsAt: Long? = null,
    /** What the window is, as the person reads it, for example "5 小时". */
    val label: String = "",
)

/**
 * What a model service says about the account behind a role: balances and/or a plan with its usage
 * windows. Every plugin answers in this shape, so the host shows it without knowing the vendor.
 */
data class ModelAccount(
    val balances: List<AccountBalance> = emptyList(),
    val plan: String = "",
    val windows: List<UsageWindow> = emptyList(),
    /** The service said this account cannot pay for more requests now. */
    val exhausted: Boolean = false,
) {
    val known: Boolean get() = balances.isNotEmpty() || plan.isNotBlank() || windows.isNotEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("balances", JSONArray(balances.map { JSONObject().put("amount", it.amount).put("currency", it.currency) }))
        .put("plan", plan)
        .put("windows", JSONArray(windows.map { window ->
            JSONObject().put("usedPercent", window.usedPercent).put("label", window.label)
                .also { if (window.resetsAt != null) it.put("resetsAt", window.resetsAt) }
        }))
        .put("exhausted", exhausted)
}

/** The account a role uses: its provider and its own address and key. */
data class AccountTarget(val provider: String, val baseUrl: String, val key: String) {
    // The key is a credential, so it is never rendered.
    override fun toString() = "AccountTarget(provider=$provider)"
}

/**
 * Reads account states on request and keeps each one briefly. Nothing here polls: the settings page
 * asks when it opens or when the person refreshes, and a quota failure drops every kept answer.
 */
object ModelAccounts {
    private const val KEEP_MILLIS = 60_000L
    private class Kept(val at: Long, val account: ModelAccount?)
    private val kept = ConcurrentHashMap<String, Kept>()

    /** The plugin that serves [target]'s provider answers, the same choice routing makes; null when unknown. */
    fun read(plugins: List<ModelPlugin>, target: AccountTarget, refresh: Boolean = false): ModelAccount? =
        remember(digest(target.provider, target.baseUrl, target.key), refresh) {
            val provider = runCatching { ModelPlugins.profile(target.provider)?.provider ?: ModelPlugins.provider(target.provider) }
                .getOrNull() ?: return@remember null
            val plugin = plugins.firstOrNull { provider.id in it.providers } ?: plugins.firstOrNull { provider.adapter in it.adapters }
            plugin?.account(target.copy(provider = provider.id))
        }

    /** A subscription program's account, kept under the program's own identity. */
    fun read(plugin: SubscriptionModelPlugin, signal: com.mindtravel.reduction.runtime.api.CancelSignal,
             refresh: Boolean = false): ModelAccount? =
        remember(digest(plugin.provider, plugin.programKey), refresh) { plugin.account(signal) }

    /** Called when a service refuses for lack of balance or usage, so the next read asks again. */
    fun forget() = kept.clear()

    private fun remember(key: String, refresh: Boolean, read: () -> ModelAccount?): ModelAccount? {
        val now = System.currentTimeMillis()
        if (!refresh) kept[key]?.takeIf { now - it.at < KEEP_MILLIS }?.let { return it.account }
        // A failed read is "unknown", never an error the page shows.
        val account = try { read()?.takeIf { it.known } } catch (_: Exception) { null }
        kept[key] = Kept(now, account)
        return account
    }

    private fun digest(vararg parts: String): String = MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
