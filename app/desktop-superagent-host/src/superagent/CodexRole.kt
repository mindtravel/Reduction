package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.model.LocalModelAccess
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.plugin.model.support.codex.CodexSubscription
import java.io.File
import com.mindtravel.reduction.plugin.model.support.codex.CodexModelSession

/** Local opt-in is bound to one project, never to a wildcard or a model-provided path. */
internal class CodexRole(project: String, path: String?, target: String?) : LocalModelAccess {
    override val provider = PROVIDER
    override val name = "Codex"
    override val defaultModel get() = DesktopDefaults.codexModel
    override val unavailable = UNAVAILABLE
    override val locked = project.isNotBlank() && project == target && project != "*"
    private val exe = path?.let(::File)
    private val allowed = target.isNullOrBlank() || locked
    override val installed get() = allowed && File.separatorChar == '\\' && exe != null && exe.isAbsolute &&
        exe.name.equals("codex.exe",ignoreCase=true) && exe.isFile

    override fun discover(signal: CancelSignal): DiscoveredModels {
        check(installed)
        return CodexModelSession(requireNotNull(exe)).use { session ->
            val (login,models) = session.withServer(signal,emptyList(),10) { it.discover() }
            DiscoveredModels(when(login) {
                CodexSubscription.Status.Ready -> "ready"
                CodexSubscription.Status.WrongAuth -> "wrong_auth"
                CodexSubscription.Status.SignedOut -> "signed_out"
                CodexSubscription.Status.Unavailable -> "unknown"
            },models)
        }
    }
    override fun validate(model: String, effort: String?) {
        require(effort == null &&
            model.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))) { "Codex 模型名称无效" }
        check(installed) { UNAVAILABLE }
    }
    override fun open(model: String): ModelSession {
        check(installed) { UNAVAILABLE }
        return CodexModelSession(requireNotNull(exe),model)
    }

    companion object {
        const val PROVIDER = CodexSubscription.PROVIDER
        const val UNAVAILABLE = "请选择本机 Windows Codex 程序并使用 ChatGPT 登录"
    }
}
