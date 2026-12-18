package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelContent
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.AgentSessions
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Coding assistants run by the Orca desktop app. Each assistant Orca can run is one model choice, and so
 * is each model Orca lists for it; the assistant does the whole worker turn in the ticket's folder with
 * its own tools.
 */
class OrcaPlugin internal constructor(
    private val environment: Map<String, String>,
    private val timing: OrcaTiming = OrcaTiming(),
    /** Shared by every workspace's binding of this plugin instance. */
    private val lists: OrcaModelLists = OrcaModelLists(),
) : SubscriptionModelPlugin {
    constructor() : this(System.getenv())

    override val id = PROVIDER
    override val provider = PROVIDER
    override val name = "Orca"
    // A bare assistant choice leaves the model to Orca and the assistant.
    override val defaultModel = ""
    override val locked = false
    override val keepsSessionAcrossTurns = true
    override val runsWholeTask = true
    private val exe get() = OrcaInstall.executable(environment)
    override val installed get() = exe != null
    override val unavailable get() = UNAVAILABLE
    override val programKey get() = exe?.let { "${it.path}:${it.length()}:${it.lastModified()}" }.orEmpty()

    override val sessions: AgentSessions? get() = if (installed) OrcaSessions { cli() } else null

    override fun bind(project: String, environment: Map<String, String>): SubscriptionModelPlugin = OrcaPlugin(environment, timing, lists)

    override fun discover(signal: CancelSignal): DiscoveredModels {
        val cli = OrcaCli(exe ?: return DiscoveredModels(available = false, reason = UNAVAILABLE), timing.commandMillis)
        return try {
            val status = cli.call(listOf("status"), signal = signal)
            readiness(status)?.let { return DiscoveredModels(available = false, reason = it) }
            val listed = cli.call(listOf("agent", "installed"), signal = signal).optJSONArray("agents")
            val accounts = cli.call(listOf("account", "list"), signal = signal)
            val labels = linkedMapOf<String, String>()
            for (i in 0 until (listed?.length() ?: 0)) {
                val agent = listed!!.optJSONObject(i) ?: continue
                val agentId = agent.optString("id")
                if (!agentId.matches(AGENT) || !signedIn(accounts, agentId)) continue
                val name = agent.optString("name").ifBlank { agentId }
                labels[agentId] = "经 Orca 的 $name"
                // Each model Orca lists is its own choice; the bare assistant keeps Orca's default model.
                for (model in catalog(cli, agentId, signal)?.models.orEmpty()) {
                    val choice = OrcaChoice(agentId, model.id).id ?: continue
                    labels[choice] = "经 Orca 的 $name · ${model.label}" + if (model.isDefault) "（默认）" else ""
                }
            }
            val version = status.optJSONObject("runtime")?.optString("appVersion").orEmpty()
            if (labels.isEmpty()) DiscoveredModels(login = "signed_out", version = version, available = false,
                reason = "Orca 里没有已登录的编程助手，请在 Orca 中登录后再刷新")
            else DiscoveredModels(login = "ready", version = version, models = labels.mapValues { CAPABILITIES }, labels = labels)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            DiscoveredModels(available = false, reason = "无法连接 Orca：" + describe(failure))
        }
    }

    /**
     * Accepts a choice Orca can launch. An effort must be one Orca lists for that model (or, for a bare
     * assistant, for its default model); a named model must be one Orca lists, when the list can be read.
     */
    override fun validate(model: String, effort: String?) {
        val choice = requireNotNull(OrcaChoice.parse(model)) { "Orca 助手名称无效" }
        check(installed) { unavailable }
        if (choice.model == null && effort == null) return
        val listed = catalog(choice.agent, CancelSignal())
        if (choice.model != null) require(listed == null || listed.find(choice.model) != null) { "Orca 没有为这个助手列出这个模型，请刷新后重新选择" }
        if (effort != null) {
            val entry = listed?.find(choice.model) ?: throw IllegalArgumentException("无法向 Orca 确认这个模型的推理档位，请打开 Orca 后再试")
            require(effort in entry.efforts) {
                if (entry.efforts.isEmpty()) "这个模型在 Orca 里不能设置推理档位" else "这个模型只支持这些推理档位：" + entry.efforts.joinToString("、")
            }
        }
    }

    override fun open(model: String, capabilities: ModelCapabilities): ModelSession =
        throw IllegalStateException("经 Orca 的助手需要工单的工作区")

    override fun open(model: String, capabilities: ModelCapabilities, directory: File?): ModelSession =
        open(model, capabilities, directory, null)

    override fun open(model: String, capabilities: ModelCapabilities, directory: File?, effort: String?): ModelSession {
        val choice = requireNotNull(OrcaChoice.parse(model)) { "Orca 助手名称无效" }
        check(installed) { unavailable }
        val folder = requireNotNull(directory?.takeIf { it.isAbsolute && it.isDirectory }) { "经 Orca 的助手需要工单的工作区" }
        return OrcaSession({ cli() }, choice, effort, folder, timing) { signal -> catalog(choice.agent, signal) }
    }

    private fun cli() = OrcaCli(exe ?: throw OrcaError("not_installed", UNAVAILABLE), timing.commandMillis)

    /** The models Orca lists for [agent], cached; null when Orca cannot list them now. */
    internal fun catalog(agent: String, signal: CancelSignal): OrcaModels? {
        val program = exe ?: return null
        return catalog(OrcaCli(program, timing.commandMillis), agent, signal)
    }

    private fun catalog(cli: OrcaCli, agent: String, signal: CancelSignal): OrcaModels? {
        val key = programKey + "\u0000" + agent
        lists.fresh(key, timing)?.let { return it.models }
        val models = try {
            OrcaModels.read(cli.call(listOf("agent", "models", "--agent", agent), signal = signal))
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) { null }
        lists.put(key, models)
        return models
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

        /**
         * Only whether some sign-in exists is read; account names and e-mail addresses are ignored.
         * Orca reports an assistant as signed out only when it checks the assistant's own sign-in
         * (`systemDefault`, `systemDefaultNeedsSignIn`) and finds none. An assistant with no entry
         * (DeepSeek Harness), or with only Orca's optional accounts (OpenCode), manages its own sign-in:
         * it is offered, and a missing sign-in shows when its chat fails.
         */
        internal fun signedIn(accounts: JSONObject, agent: String): Boolean {
            if (!accounts.has(agent)) return true
            val entry = accounts.optJSONObject(agent) ?: return false
            if (entry.optJSONObject("systemDefault")?.optBoolean("hasAuth") == true) return true
            if (entry.has("activeAccountId") && !entry.isNull("activeAccountId")) return true
            if ((entry.optJSONArray("accounts")?.length() ?: 0) > 0) return true
            return !entry.has("systemDefault") && !entry.has("systemDefaultNeedsSignIn")
        }

        internal fun describe(failure: Throwable): String = when (failure) {
            is OrcaError -> (failure.message?.takeIf(String::isNotBlank) ?: failure.code).take(200)
            else -> failure.javaClass.simpleName
        }
    }
}

/** Polling cadence and the no-progress limit, the same 120 seconds the local subscription session uses. */
internal data class OrcaTiming(val pollMillis: Long = 2_000, val idleMillis: Long = 120_000, val commandMillis: Long = 30_000,
    /** How long a model list stays fresh, and how long to wait before asking again after Orca could not list them. */
    val modelMillis: Long = 10 * 60_000, val missMillis: Long = 60_000)

/**
 * One model choice, saved as its id: the bare assistant (`dsh`, Orca picks the model, as saved by
 * earlier releases), or the assistant and one model Orca lists for it (`dsh:<model id>`).
 */
internal data class OrcaChoice(val agent: String, val model: String?) {
    /** Null when the model id cannot be saved as part of a choice. */
    val id: String? get() = when {
        model == null -> agent
        !usable(model) -> null
        else -> agent + SEPARATOR + model
    }

    companion object {
        private const val SEPARATOR = ":"
        private fun usable(model: String) = model.isNotEmpty() && model.length <= 200 && model == model.trim() && model.none(Char::isISOControl)

        fun parse(value: String): OrcaChoice? {
            val cut = value.indexOf(SEPARATOR)
            val agent = if (cut < 0) value else value.substring(0, cut)
            val model = if (cut < 0) null else value.substring(cut + 1)
            if (!agent.matches(OrcaPlugin.AGENT) || (model != null && !usable(model))) return null
            return OrcaChoice(agent, model)
        }
    }
}

/** Model lists by program and assistant; a failed list is kept as null for a shorter time. */
internal class OrcaModelLists {
    class Listed(val at: Long, val models: OrcaModels?)
    private val lists = java.util.concurrent.ConcurrentHashMap<String, Listed>()

    fun fresh(key: String, timing: OrcaTiming): Listed? = lists[key]?.takeIf {
        System.nanoTime() - it.at < (if (it.models == null) timing.missMillis else timing.modelMillis) * 1_000_000
    }

    fun put(key: String, models: OrcaModels?) { lists[key] = Listed(System.nanoTime(), models) }
}

/** What `orca agent models` lists for one assistant: model ids, names, and the efforts each takes. */
internal class OrcaModels(val models: List<Model>) {
    class Model(val id: String, val label: String, val isDefault: Boolean, val efforts: List<String>)

    /** The named model, or the default one for null. */
    fun find(id: String?): Model? = if (id == null) models.firstOrNull { it.isDefault } else models.firstOrNull { it.id == id }

    companion object {
        fun read(result: JSONObject): OrcaModels {
            val list = result.optJSONArray("models")
            val models = (0 until (list?.length() ?: 0)).mapNotNull { i ->
                val entry = list!!.optJSONObject(i) ?: return@mapNotNull null
                val id = entry.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val efforts = entry.optJSONArray("efforts")
                Model(id, entry.optString("label").ifBlank { id }, entry.optBoolean("isDefault"),
                    (0 until (efforts?.length() ?: 0)).mapNotNull { e -> efforts!!.optJSONObject(e)?.optString("value")?.takeIf(String::isNotBlank) })
            }
            return OrcaModels(models)
        }
    }
}
