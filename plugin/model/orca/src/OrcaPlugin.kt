package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelContent
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Coding assistants run by the Orca desktop app. Each assistant Orca reports as signed in is one
 * model choice; the assistant does the whole worker turn in the ticket's folder with its own tools.
 */
class OrcaPlugin internal constructor(
    private val environment: Map<String, String>,
    private val timing: OrcaTiming = OrcaTiming(),
) : SubscriptionModelPlugin {
    constructor() : this(System.getenv())

    override val id = PROVIDER
    override val provider = PROVIDER
    override val name = "Orca"
    // No model is chosen for the assistant: Orca and the assistant pick their own default.
    override val defaultModel = ""
    override val locked = false
    override val keepsSessionAcrossTurns = true
    override val runsWholeTask = true
    private val exe get() = OrcaInstall.executable(environment)
    override val installed get() = exe != null
    override val unavailable get() = UNAVAILABLE
    override val programKey get() = exe?.let { "${it.path}:${it.length()}:${it.lastModified()}" }.orEmpty()

    override fun bind(project: String, environment: Map<String, String>): SubscriptionModelPlugin = OrcaPlugin(environment, timing)

    override fun discover(signal: CancelSignal): DiscoveredModels {
        val cli = OrcaCli(exe ?: return DiscoveredModels(available = false, reason = UNAVAILABLE), timing.commandMillis)
        return try {
            val status = cli.call(listOf("status"), signal = signal)
            readiness(status)?.let { return DiscoveredModels(available = false, reason = it) }
            val listed = cli.call(listOf("agent", "installed"), signal = signal).optJSONArray("agents")
            val accounts = cli.call(listOf("account", "list"), signal = signal)
            val names = linkedMapOf<String, String>()
            for (i in 0 until (listed?.length() ?: 0)) {
                val agent = listed!!.optJSONObject(i) ?: continue
                val agentId = agent.optString("id")
                if (agentId.matches(AGENT) && signedIn(accounts.optJSONObject(agentId)))
                    names[agentId] = agent.optString("name").ifBlank { agentId }
            }
            val version = status.optJSONObject("runtime")?.optString("appVersion").orEmpty()
            if (names.isEmpty()) DiscoveredModels(login = "signed_out", version = version, available = false,
                reason = "Orca 里没有已登录的编程助手，请在 Orca 中登录后再刷新")
            else DiscoveredModels(login = "ready", version = version,
                models = names.mapValues { CAPABILITIES }, labels = names.mapValues { "经 Orca 的 ${it.value}" })
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            DiscoveredModels(available = false, reason = "无法连接 Orca：" + describe(failure))
        }
    }

    override fun validate(model: String, effort: String?) {
        require(effort == null && model.matches(AGENT)) { "Orca 助手名称无效" }
        check(installed) { unavailable }
    }

    override fun open(model: String, capabilities: ModelCapabilities): ModelSession =
        throw IllegalStateException("经 Orca 的助手需要工单的工作区")

    override fun open(model: String, capabilities: ModelCapabilities, directory: File?): ModelSession {
        validate(model, null)
        val folder = requireNotNull(directory?.takeIf { it.isAbsolute && it.isDirectory }) { "经 Orca 的助手需要工单的工作区" }
        return OrcaSession({ OrcaCli(exe ?: throw OrcaError("not_installed", UNAVAILABLE), timing.commandMillis) }, model, folder, timing)
    }

    companion object {
        const val PROVIDER = "orca"
        const val UNAVAILABLE = "未找到 Orca。请安装 Orca 桌面版，或用 ${OrcaInstall.OVERRIDE} 指定 orca.exe"
        internal val AGENT = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        // Text in, text out; the assistant's own tools are not host tools.
        internal val CAPABILITIES = ModelCapabilities(setOf(ModelContent.TEXT), setOf(ModelContent.TEXT), false, "discovered")

        /** Null when Orca can take work; otherwise the reason, for the person. */
        internal fun readiness(status: JSONObject): String? {
            if (status.optJSONObject("app")?.optBoolean("running") != true) return "Orca 没有运行。请打开 Orca 后再试"
            val state = status.optJSONObject("runtime")?.optString("state").orEmpty()
            return if (state == "ready") null else "Orca 还没有准备好（${state.ifBlank { "未知状态" }}），请稍后再试"
        }

        // Only whether some sign-in exists is read; account names and e-mail addresses are ignored.
        private fun signedIn(entry: JSONObject?): Boolean {
            if (entry == null) return false
            if (entry.optJSONObject("systemDefault")?.optBoolean("hasAuth") == true) return true
            if (entry.has("activeAccountId") && !entry.isNull("activeAccountId")) return true
            return (entry.optJSONArray("accounts")?.length() ?: 0) > 0
        }

        internal fun describe(failure: Throwable): String = when (failure) {
            is OrcaError -> (failure.message?.takeIf(String::isNotBlank) ?: failure.code).take(200)
            else -> failure.javaClass.simpleName
        }
    }
}

/** Polling cadence and the no-progress limit, the same 120 seconds the local subscription session uses. */
internal data class OrcaTiming(val pollMillis: Long = 2_000, val idleMillis: Long = 120_000, val commandMillis: Long = 30_000)
