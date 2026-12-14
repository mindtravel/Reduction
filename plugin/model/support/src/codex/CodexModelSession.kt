package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.model.CodexSubscription
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.plugin.model.support.BoundModelSession
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class CodexModelSession(
    private val executable: File,
    private val capabilities: ModelCapabilities,
    private val model: String = "default"
) : BoundModelSession(ModelBinding(CodexSubscription.PROVIDER, model, "stdio")) {
    private val lifetime=CancelSignal()
    private var overrides:List<String>?=null

    override fun negotiate(input: ModelInput):ModelPlan {
        lifetime.ensureActive()
        validate(input)
        capabilities.check(input)
        return ModelPlan(when(input.requirement) {
            ToolRequirement.REQUIRED -> ToolEnforcement.HOST_VALIDATED
            ToolRequirement.NONE -> ToolEnforcement.NONE
            ToolRequirement.AUTO -> ToolEnforcement.AUTO
        })
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        negotiate(input)
        val response = try {
            val flags = overrides ?: withServer(input.cancellation, emptyList(),20) { it.isolationOverrides() }
                .also { overrides=it }
            withServer(input.cancellation,flags,180) { it.run(input,capabilities,model) }
        } catch (failure: Exception) {
            val cause = (failure as? java.util.concurrent.ExecutionException)?.cause ?: failure
            if (cause is ModelFailure && cause.kind == ModelFailureKind.CLEANUP_FAILED) throw cause
            lifetime.ensureActive()
            input.cancellation.ensureActive()
            if (cause is ModelFailure) throw cause
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,"Codex 订阅请求未完成，请检查 ChatGPT 登录、工具隔离和可用额度")
        }
        response.forEach { lifetime.ensureActive();input.cancellation.ensureActive();emit(it) }
    }

    fun <T> withServer(signal:CancelSignal, flags:List<String>, seconds:Long, block:(CodexWire)->T):T {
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
            confirmExit(process)
        }
    }

    override fun release() = lifetime.cancel()
}

internal fun confirmExit(process: Process) {
    if (!process.waitFor(3,TimeUnit.SECONDS)) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED,"无法确认订阅进程已退出")
}
