package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Local opt-in is bound to one project, never to a wildcard or a model-provided path. */
internal class CodexRole(project: String, path: String?, target: String?) {
    val locked = project.isNotBlank() && project == target && project != "*"
    private val exe = path?.let(::File)
    private val allowed = target.isNullOrBlank() || locked
    val installed get() = allowed && File.separatorChar == '\\' && exe != null && exe.isAbsolute &&
        exe.name.equals("codex.exe",ignoreCase=true) && exe.isFile

    fun selected(candidate: RoleModel?) = locked || candidate?.provider == PROVIDER
    fun validate(candidate: RoleModel) {
        require(candidate.provider == PROVIDER && candidate.reasoningEffort == null &&
            candidate.model.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))) { "Codex 模型名称无效" }
        check(installed) { UNAVAILABLE }
    }
    fun open(model: String): ModelSession {
        check(installed) { UNAVAILABLE }
        return CodexModelSession(requireNotNull(exe),model)
    }

    companion object {
        const val PROVIDER = "codex-subscription"
        const val UNAVAILABLE = "请选择本机 Windows Codex 程序并使用 ChatGPT 登录"
        fun profile(model: String) = RoleModelProfile(PROVIDER, mapOf(PROVIDER to ModelApi(model=model)))
    }
}

internal class CodexModelSession(private val executable: File, private val model: String = "default") : ModelSession {
    override val binding = ModelBinding(CodexRole.PROVIDER, model, "stdio")
    private val lifetime=CancelSignal()
    private var overrides:List<String>?=null

    override fun negotiate(input: ModelInput):ModelPlan {
        lifetime.ensureActive()
        input.cancellation.ensureActive()
        if (input.messages.any { it.images.isNotEmpty() })
            throw ModelFailure(ModelFailureKind.UNSUPPORTED,"当前订阅模式仅支持文字，请保留图片并选择支持图片的模型")
        return ModelPlan(when(input.requirement) {
            ToolRequirement.REQUIRED -> ToolEnforcement.HOST_VALIDATED
            ToolRequirement.NONE -> ToolEnforcement.NONE
            ToolRequirement.AUTO -> ToolEnforcement.AUTO
        })
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
        negotiate(input)
        val response = try {
            val flags = overrides ?: withServer(input.cancellation, emptyList(),20) { it.isolationOverrides() }
                .also { overrides=it }
            withServer(input.cancellation,flags,180) { it.run(input,model) }
        } catch (_: Exception) {
            lifetime.ensureActive()
            input.cancellation.ensureActive()
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,"Codex 订阅请求未完成，请检查 ChatGPT 登录、工具隔离和可用额度")
        }
        response.forEach { lifetime.ensureActive();input.cancellation.ensureActive();emit(it) }
    }

    internal fun <T> withServer(signal:CancelSignal, flags:List<String>, seconds:Long, block:(CodexWire)->T):T {
        signal.ensureActive()
        lifetime.ensureActive()
        val command=CodexSubscription.command(executable)
        for(flag in CodexWire.flags+flags) command.command().addAll(listOf("-c",flag))
        val process=command.start()
        val task=FutureTask {
            process.inputStream.bufferedReader().use { reader ->
                process.outputStream.bufferedWriter().use { writer -> block(CodexWire(reader,writer)) }
            }
        }
        val stop = { process.destroyForcibly(); Unit }
        val cancel=signal.onCancel(stop)
        val close=lifetime.onCancel(stop)
        try {
            Thread(task,"codex-subscription").apply { isDaemon=true }.start()
            return task.get(seconds,TimeUnit.SECONDS)
        } finally {
            task.cancel(true)
            cancel.close()
            close.close()
            if(process.isAlive) stop()
            check(process.waitFor(3, TimeUnit.SECONDS))
        }
    }

    override fun importContinuation(value:ModelContinuation) =
        throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH,"订阅模式仅复用 Reduction 历史")
    override fun exportContinuation():ModelContinuation? = null
    override fun close() = lifetime.cancel()
}
