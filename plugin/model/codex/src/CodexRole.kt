package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import java.io.File
import java.util.concurrent.CancellationException

/** Local opt-in is bound to one project, never to a wildcard or a model-provided path. */
class CodexRole(project: String, private val path: String?, target: String?) : SubscriptionModelPlugin {
    override val provider = PROVIDER
    override val name = "Codex"
    override val agent = "codex"
    override val agentLabel = "Codex CLI"
    override val defaultModel get() = DEFAULT_MODEL
    override val locked = project.isNotBlank() && project == target && project != "*"
    // Resolved on every read so a Codex auto-update is picked up without restarting.
    private val exe get() = CodexLocator.resolve(path)
    private val allowed = target.isNullOrBlank() || locked
    override val executable: File? get() = exe
    override val programKey get() = exe?.let { "${it.path}:${it.length()}:${it.lastModified()}" }.orEmpty()
    override val installed get() = allowed && exe != null
    override val unavailable get() = if (!allowed) "此工作区未启用本机订阅" else UNAVAILABLE
    override val keepsSessionAcrossTurns = true

    override fun discover(signal: CancelSignal): DiscoveredModels {
        check(installed)
        return try {
            CodexModelSession(requireNotNull(exe), ModelCapabilities.unknown).use { session ->
                session.discover(signal)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: ModelFailure) {
            DiscoveredModels(login = "unknown", available = false,
                reason = failure.message.orEmpty().ifBlank { "无法核对 Codex 订阅状态" })
        } catch (_: Exception) {
            DiscoveredModels(login = "unknown", available = false, reason = "无法核对 Codex 订阅状态")
        }
    }
    override fun account(signal: CancelSignal): com.mindtravel.reduction.runtime.model.ModelAccount? {
        if (!installed) return null
        return try {
            CodexModelSession(requireNotNull(exe), ModelCapabilities.unknown).use { it.account(signal) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) { null }
    }
    override fun validate(model: String, effort: String?) {
        require(effort == null &&
            model.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))) { "Codex 模型名称无效" }
        check(installed) { unavailable }
    }
    override fun open(model: String, capabilities: ModelCapabilities): ModelSession {
        check(installed) { unavailable }
        return CodexModelSession(requireNotNull(exe), capabilities, model)
    }
    override fun localAgentArguments(task: String) = listOf("exec", "--sandbox", "workspace-write", "--", task)
    override fun localAgentReady(executable: File) = CodexSubscription.check(executable) == CodexSubscription.Status.Ready

    companion object {
        const val PROVIDER = CodexSubscription.PROVIDER
        const val UNAVAILABLE = "未找到本机 Windows Codex 程序，请设置程序路径并使用 ChatGPT 登录"
    }
}
