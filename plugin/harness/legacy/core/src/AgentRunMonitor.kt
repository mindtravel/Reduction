package com.mindtravel.reduction.legacy.core.tools

import com.mindtravel.reduction.runtime.execution.StaffExecutionReceipt
import com.mindtravel.reduction.runtime.permissions.StaffRunGrants
import com.mindtravel.reduction.legacy.core.AgentHarness
import com.mindtravel.reduction.runtime.execution.StaffExecutor
import com.mindtravel.reduction.harness.DispatchEvent
import com.mindtravel.reduction.harness.DispatchPhase

/** Reconciles the configured executor's runs with the task ledger. */
class AgentRunMonitor(
    private val executorFor: (StaffRunGrants) -> StaffExecutor,
    private val projectWorkspaceScript: () -> String,
    private val agentRuns: AgentRuns,
    private val agentWorkflow: AgentWorkflow
) {
    private var lastPolledVersion = -1L

    fun stopForHarnessSwitch(settings: StaffRunGrants) = synchronized(agentRuns) {
        val active = agentRuns.unfinished()
        if (active.isEmpty()) return@synchronized
        val executor = harness(settings)
        for (run in active) {
            check(!agentRuns.isDispatching(run)) { "旧版执行仍在派发，尚未确认停止" }
            if (run.phase !in setOf("reserved", "not_sent")) {
                val stopped = executor.stop(run.executionFolder, run.launcherId, run.executorRoute)
                check(stopped || executor.progress(run.executionFolder, run.launcherId, run.executorRoute).terminationConfirmed) {
                    "旧版执行 ${run.number} 尚未确认停止"
                }
                agentRuns.end(run, AgentRuns.STOPPED, "切换任务 Harness，原执行器已确认停止")
            }
        }
    }

    fun updatePermissions(current: StaffRunGrants, proposed: StaffRunGrants, save: () -> Unit) = synchronized(agentRuns) {
        if (current.agentDirectories != proposed.agentDirectories || current.opencodeWriteEnabled != proposed.opencodeWriteEnabled ||
            current.opencodeEnabled != proposed.opencodeEnabled) {
            val oldHost = harness(current)
            for (run in agentRuns.unfinished()) {
                val before = com.mindtravel.reduction.runtime.permissions.workspaceDirectories(run.folder, current.agentDirectories)
                val after = runCatching { com.mindtravel.reduction.runtime.permissions.workspaceDirectories(run.folder, proposed.agentDirectories) }.getOrNull()
                val modeRevoked = if (run.write) current.opencodeWriteEnabled && !proposed.opencodeWriteEnabled
                    else current.opencodeEnabled && !proposed.opencodeEnabled
                val changed = (current.agentDirectories - proposed.agentDirectories.toSet()) + (proposed.agentDirectories - current.agentDirectories.toSet())
                val possibleAlias = changed.any { com.mindtravel.reduction.runtime.permissions.mayBeHomeAlias(run.folder, it.path) }
                if (before == after && !modeRevoked && !possibleAlias) continue
                check(!agentRuns.isDispatching(run)) { "请等待任务启动确认后再更改工作区授权" }
                if (run.phase in listOf("reserved", "not_sent")) {
                    agentRuns.end(run, AgentRuns.STOPPED, "派发前撤回工作区授权")
                } else if (oldHost.stop(run.executionFolder, run.launcherId, run.executorRoute)) {
                    agentRuns.end(run, AgentRuns.STOPPED, "原执行器已确认工作区撤权并停止")
                } else {
                    val progress = oldHost.progress(run.executionFolder, run.launcherId, run.executorRoute)
                    check(progress.terminationConfirmed) {
                        "原执行器尚未确认任务已结束，无法保存工作区授权"
                    }
                }
            }
        }
        save()
    }

    fun poll(settings: StaffRunGrants) {
        // A new ledger version can contain evidence queued by a terminal run.
        val version = agentRuns.changeVersion
        if (lastPolledVersion == version && !agentRuns.hasUnfinished() &&
            agentWorkflow.plans().none { it.active() }) return
        pollProgress(harness(settings))
        lastPolledVersion = version
    }

    fun reconcileWorkflow(settings: StaffRunGrants) = synchronized(agentRuns) {
        reconcileWorkflow(harness(settings))
    }

    private fun harness(settings: StaffRunGrants) =
        AgentHarness(executorFor(settings), settings.agentDirectories, projectWorkspaceScript)

    private fun environmentIssue(harness: AgentHarness): String? {
        if (!harness.isConfigured) return "执行主机未配置"
        return try {
            harness.checkReady()
            null
        } catch (e: IllegalStateException) {
            e.message ?: "执行主机未就绪"
        } catch (e: IllegalArgumentException) {
            e.message ?: "执行主机配置无效"
        }
    }

    private fun reconcileWorkflow(harness: AgentHarness) {
        val environmentError by lazy { environmentIssue(harness) }
        for (plan in agentWorkflow.plans()) for (node in plan.nodes.values) {
            if (node.status == AgentWorkflow.WAIT_ENV && node.runNumber == 0)
                agentWorkflow.dispatchAvailability(plan.id, node.id, 0, environmentError)
        }
        for (run in agentRuns.all()) {
            if (!run.finished || run.nodeId.isEmpty()) continue
            val node = agentWorkflow.plan(run.workflowId)?.nodes?.get(run.nodeId) ?: continue
            if (node.runNumber != run.number) continue
            if (run.phase == "not_sent") {
                if (run.blockReason.isNotEmpty())
                    agentWorkflow.dispatchAvailability(run.workflowId, run.nodeId, run.number, run.recoveryBlock, keepClaim = true)
                else agentWorkflow.dispatchAvailability(run.workflowId, run.nodeId, run.number, environmentError)
                continue
            }
            if (node.status == AgentWorkflow.RUNNING) {
                agentWorkflow.finishByRun(run.number, run.outcome in listOf(AgentRuns.REVIEW, AgentRuns.DONE), run.result)
            }
            if (node.status == AgentWorkflow.REVIEW && run.reviewDecision.isNotEmpty()) {
                when (run.outcome) {
                    AgentRuns.DONE -> agentWorkflow.accept(run.workflowId, run.nodeId, run.reviewDecision)
                    AgentRuns.FAILED -> agentWorkflow.reject(run.workflowId, run.nodeId, run.reviewDecision)
                }
            }
        }
    }

    /** Updates durable run progress and reconciles related workflow nodes and evidence. */
    private fun pollProgress(harness: AgentHarness) {
        agentRuns.consumeEvidenceWakes()
        synchronized(agentRuns) { reconcileWorkflow(harness) }
        if (harness.isConfigured) for (run in agentRuns.unfinished()) {
            if (agentRuns.isDispatching(run)) continue
            synchronized(agentRuns) {
                if (!run.finished && run.phase in listOf("reserved", "not_sent")) {
                    val reason = "派发前中断，启动器尚未调用"
                    agentRuns.dispatchPhase(run, DispatchEvent.NeverStarted, reason)
                    agentRuns.end(run, AgentRuns.FAILED, reason)
                    reconcileWorkflow(harness)
                }
            }
            if (run.finished) continue
            val progress = runCatching { harness.progress(run.executionFolder, run.launcherId, run.executorRoute) }.getOrNull() ?: continue
            synchronized(agentRuns) {
                if (run.phase == DispatchPhase.Sending.wire) agentRuns.dispatchPhase(run, DispatchEvent.Confirmed)
            }
            if (progress.state == StaffExecutionReceipt.State.RUNNING) agentRuns.events.observe(run.number, progress)
            else report(harness, run, progress)
        }
    }

    private fun deliveryIssue(run: AgentRuns.Run, progress: StaffExecutionReceipt.Progress, verdict: String, receipt: String): String? {
        if (run.reviewOf != 0) {
            if (run.reviewRevision > 0 && agentRuns.find(run.reviewOf)?.deliveryRevision != run.reviewRevision)
                return "复核材料已更新，请复核当前交付版本"
            val expected = if (agentRuns.find(run.reviewOf)?.outcome == AgentRuns.REVIEW) "PASS" else "RETRY_SAFE"
            return when {
                verdict == "FAIL" -> "独立核验交回 FAIL"
                verdict != expected -> "独立核验需要 $expected 判决"
                progress.toolEvidence.isEmpty() -> "独立核验缺少工具证据"
                else -> null
            }
        }
        if (verdict == "BLOCKED" || verdict == "FAIL") return "执行者报告 $verdict"
        val missing = run.outputs.filter { output ->
            output !in progress.artifacts || (output.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif") &&
                progress.images.none { it.name == output.removePrefix("result/") })
        }
        if (missing.isNotEmpty()) return "宿主未收到所声明的产物：" + missing.joinToString("、")
        if (run.write) {
            if (progress.capturedReceipt && (receipt.trim() != progress.returned.trim() || progress.toolEvidence.isEmpty()))
                return "交付缺少与最终回复一致的回执或成功工具事件"
            val lines = receipt.lineSequence()
            if (lines.first() != "DONE" || lines.drop(1).none { it.isNotBlank() })
                return "未通过交付检查：缺少 DONE 回执和验收依据，或执行者报告受阻。"
        }
        return when (verdict) {
            "" -> if (receipt.isBlank() && progress.images.isEmpty()) "没有交回报告或产物" else null
            else -> null
        }
    }

    private fun report(harness: AgentHarness, run: AgentRuns.Run, progress: StaffExecutionReceipt.Progress): String = buildString {
        agentRuns.events.observe(run.number, progress)
        val wasOpen = !run.finished
        val name = "任务 ${run.number}"
        when (progress.state) {
            StaffExecutionReceipt.State.RUNNING -> {
                appendLine("【进行中】$name：${run.title}")
                appendLine("已执行 ${progress.steps.size} 步：")
                progress.steps.forEach { appendLine("- $it") }
                if (progress.said.isNotBlank()) {
                    appendLine("目前说到：")
                    appendLine(progress.said)
                }
            }
            StaffExecutionReceipt.State.DONE -> {
                var diff = if (!run.changesProject || run.isolatedWrite) "" else {
                    runCatching { harness.changes(run.folder, run.executorRoute) }.getOrDefault("").trim()
                }
                val receipt = progress.resultFile.trim()
                val reply = progress.returned.ifBlank { progress.said }.trim()
                val firstLine = reply.lineSequence().first()
                val retryReview = run.reviewOf > 0 && agentRuns.find(run.reviewOf)?.outcome != AgentRuns.REVIEW
                val decision = ReviewDecision.parse(firstLine, retryReview)
                val verdict = if (run.reviewOf == 0) firstLine else if (retryReview) decision.retry else decision.functional
                var issue = deliveryIssue(run, progress, verdict, receipt)
                if (run.reviewOf != 0 && progress.capturedReceipt && receipt != reply)
                    issue = "复核最终回执与执行事件不一致，须重新核对"
                var seal = ""
                if (wasOpen && run.isolatedWrite && issue == null && progress.succeededFor(true)) {
                    try {
                        val candidate = harness.projectWorkspace("seal", run.folder, run.executionFolder, run.scope, expected = run.executorRoute)
                        check(candidate.getBoolean("ok")) { candidate.optString("message") }
                        seal = candidate.getString("seal")
                        require(Regex("[0-9a-f]{64}").matches(seal)) { "无效的改动摘要" }
                        diff = candidate.getString("message")
                    } catch (e: Exception) {
                        issue = "项目改动未能封存：${e.message}"
                    }
                }
                val success = progress.succeededFor(run.write) && issue == null
                val said = buildList {
                    issue?.let { add(it) }
                    if (reply.isNotBlank()) add(reply)
                    if (receipt.isNotBlank() && receipt != reply) add(receipt)
                    addAll(progress.errors.map { "错误：$it" })
                    addAll(progress.mountWarnings)
                    addAll(progress.diagnostics)
                }.joinToString("\n")
                if (!run.finished) {
                    if (run.reviewOf != 0) { run.functionalVerdict = decision.functional; run.retryVerdict = decision.retry }
                    run.reviewVerdict = if (run.reviewOf == 0) "" else verdict
                    run.evidenceRefs = buildMap {
                        putAll(progress.toolEvidence)
                        progress.artifacts.forEach { (path, hash) -> put("artifact/$path", "SHA-256 $hash") }
                        if (seal.isNotEmpty()) put("patch/$seal", diff)
                        for (image in progress.images) {
                            val bytes = java.util.Base64.getDecoder().decode(image.base64)
                            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                            put("image/$digest", "${image.name} · ${image.mediaType} · ${bytes.size} bytes")
                        }
                        if (!run.write && progress.said.isNotBlank()) put("reply/${run.launcherId}", progress.said)
                    }
                }
                val outcome = if (progress.timedOut) AgentRuns.TIMED_OUT else if (success) AgentRuns.REVIEW else AgentRuns.FAILED
                appendLine(if (success) "【待验收】$name" else "【$outcome】$name，退出码 ${progress.exitCode}")
                if (said.isNotBlank()) appendLine(said) else appendLine("staff 没有留下任何输出。")
                if (diff.isNotBlank()) {
                    appendLine()
                    appendLine("git diff --stat:")
                    appendLine(diff)
                }
                if (progress.images.isNotEmpty()) {
                    appendLine()
                    val names = progress.images.joinToString("、") { it.name }
                    appendLine("执行记录已保存附图 ${progress.images.size} 张（$names）。")
                }
                if (progress.skippedImages.isNotEmpty()) {
                    appendLine("没有带回来的图（太多或太大）：" + progress.skippedImages.joinToString("、"))
                }
                agentRuns.end(run, outcome, said, diff, toString().trim(), progress.images,
                    submittedReport = receipt.ifBlank { reply })
                if (wasOpen) agentWorkflow.finishByRun(run.number, success, said)
            }
            StaffExecutionReceipt.State.LOST -> {
                if (progress.cancelConfirmed) {
                    val reason = (listOf("执行主机已确认取消任务 $name") + progress.errors + progress.diagnostics).joinToString("\n")
                    agentRuns.end(run, AgentRuns.STOPPED, reason, report = reason)
                    agentWorkflow.finishByRun(run.number, false, reason)
                    appendLine(reason)
                    return@buildString
                }
                val reason = (progress.errors + progress.diagnostics).joinToString("\n").ifBlank { "任务进程已退出，没有退出回执。" }
                agentRuns.end(run, AgentRuns.LOST, reason)
                if (wasOpen) agentWorkflow.finishByRun(run.number, success = false, result = reason)
                appendLine("【中断】$name：$reason")
                progress.errors.forEach { appendLine("错误：$it") }
            }
        }
    }.trim()
}
