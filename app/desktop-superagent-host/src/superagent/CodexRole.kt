package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.CodexSubscription
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.plugin.model.support.codex.CodexModelSession
import java.io.File

/** Local opt-in is bound to one project, never to a wildcard or a model-provided path. */
internal class CodexRole(project: String, private val path: String?, target: String?) : SubscriptionModelPlugin {
    override val provider = PROVIDER
    override val name = "Codex"
    override val agent = "codex"
    override val defaultModel get() = DesktopDefaults.codexModel
    override val unavailable = UNAVAILABLE
    override val locked = project.isNotBlank() && project == target && project != "*"
    private val exe get() = CodexSubscription.executable(path)
    private val allowed = target.isNullOrBlank() || locked
    override val programKey get() = exe?.let { "${it.path}:${it.length()}:${it.lastModified()}" }.orEmpty()
    override val installed get() = allowed && exe != null
    override val keepsSessionAcrossTurns = true

    override fun discover(signal: CancelSignal): DiscoveredModels {
        check(installed)
        return CodexModelSession(requireNotNull(exe), ModelCapabilities.unknown).use { session ->
            session.discover(signal)
        }
    }
    override fun validate(model: String, effort: String?) {
        require(effort == null &&
            model.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))) { "Codex 模型名称无效" }
        check(installed) { UNAVAILABLE }
    }
    override fun open(model: String, capabilities: ModelCapabilities): ModelSession {
        check(installed) { UNAVAILABLE }
        return CodexModelSession(requireNotNull(exe), capabilities, model)
    }

    companion object {
        const val PROVIDER = CodexSubscription.PROVIDER
        const val UNAVAILABLE = "请选择本机 Windows Codex 程序并使用 ChatGPT 登录"
    }
}
