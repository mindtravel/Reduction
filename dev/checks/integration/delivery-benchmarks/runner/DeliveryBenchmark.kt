package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs one case end to end: the real desktop conversation entry, the real SuperAgent chain,
 * the official DeepSeek model. Evidence lands under dev/local/delivery-benchmarks/runs.
 */
private const val MODEL = "deepseek-flash"
private const val PROJECT = "Knowledge"

fun main() {
    val projectRoot = File(property("deliveryBenchmarkProjectRoot"))
    val runsRoot = File(property("deliveryBenchmarkRunsRoot"))
    val timeoutMinutes = property("deliveryBenchmarkTimeoutMinutes").toLong()
    val selectors = property("deliveryBenchmarkCases").split(',').map(String::trim).filter(String::isNotEmpty)
    val all = BenchmarkCases.read(File(property("deliveryBenchmarkCasesFile")))
    val cases = if (selectors == listOf("all")) all else selectors.map { selector ->
        all.singleOrNull { it.matches(selector) }
            ?: error("Unknown case '$selector'; known: " + all.joinToString(", ") { it.id })
    }
    require(DeepSeekHttp.DEFAULT_BASE_URL == "https://api.deepseek.com") { "The live benchmark only talks to the official DeepSeek endpoint" }
    val key = DeepSeekCredential.fromEnvironment()
    val runId = utcStamp() + "-" + gitShortSha(projectRoot)
    var failures = 0
    for (case in cases) {
        if (!runCase(case, projectRoot, runsRoot, runId, timeoutMinutes, key)) failures++
    }
    if (failures > 0) exitProcess(1)
}

private fun property(name: String): String = requireNotNull(System.getProperty(name)) { "Missing $name" }

private fun runCase(
    case: BenchmarkCase,
    projectRoot: File,
    runsRoot: File,
    runId: String,
    timeoutMinutes: Long,
    key: String,
): Boolean {
    val run = BenchmarkRunDirectory(runsRoot, runId, case.id)
    val root = Files.createTempDirectory("delivery-benchmark-${case.id}-").toFile()
    val attachment = case.attachment?.let { BenchmarkCases.attachmentText(projectRoot, case) }
    println("[${case.id}] profile $root")
    val chain = BenchmarkChain(root, PROJECT, MODEL, key)
    try {
        WorkflowPolicy.useConfig(chain.config)
        val startedWall = java.time.Instant.now()
        run.request(JSONObject()
            .put("case", case.id).put("tier", case.tier)
            .put("entry", if (attachment == null) "desktop.chat.submitText" else "desktop.chat.submitWithPictures")
            .put("text", if (attachment == null) case.request else "")
            .put("attachment", attachment?.let { file ->
                JSONObject().put("name", file.name).put("bytes", file.length())
                    .put("sha256", case.attachment!!.sha256).put("mediaType", "text/markdown")
            } ?: JSONObject.NULL)
            .put("model", MODEL).put("endpoint", DeepSeekHttp.DEFAULT_BASE_URL)
            .put("roles", "assistant/chief/staff = $MODEL")
            .put("workspaceProject", PROJECT)
            .put("startedAt", startedWall.toString()).put("runId", runId))

        val delivery = DeliveryRun(chain, run, TimeUnit.MINUTES.toMillis(timeoutMinutes))
        delivery.startedNs = System.nanoTime()
        val submitted = if (attachment == null) chain.submitText(requireNotNull(case.request))
        else chain.submitAttachment(attachment.name, "text/markdown", attachment.readText())
        check(submitted) { "The desktop conversation refused the message" }
        run.trace(JSONObject().put("source", "conversation").put("elapsedMs", 0).put("note", "user message submitted"))

        val delivered = delivery.wait()
        val endedWall = java.time.Instant.now()
        val wallMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - delivery.startedNs)
        val entries = chain.savedDeliveries()
        val digest = DiagnosticDigestReader.read(chain.log)
        // Only what arrived after the ticket ended is a delivery; earlier messages are acknowledgements.
        val afterEnd = delivery.terminalAtNs?.let { chain.deliveriesSince(it) }.orEmpty()
        val deliveredTexts = if (delivered) afterEnd.map { it.text } else emptyList()
        val acknowledgementTexts = chain.deliveriesSoFar().filter { delivery.terminalAtNs == null || it.atNs < delivery.terminalAtNs!! }
            .map { it.text }

        for ((index, text) in deliveredTexts.withIndex()) run.deliveryFile("delivery-${index + 1}.md", text)
        for ((index, text) in acknowledgementTexts.withIndex()) run.deliveryFile("acknowledgement-${index + 1}.md", text)
        File(File(run.dir, "delivery"), "conversation.jsonl").writeText(
            chain.savedConversation().joinToString("\n") { entry ->
                JSONObject().put("id", entry.id).put("role", entry.role).put("at", entry.at).put("content", entry.content)
                    .put("shown", entry.shown ?: "").toString()
            } + "\n")
        val cards = chain.savedCards()
        if (cards.isNotEmpty()) {
            File(File(run.dir, "delivery"), "cards.json").writeText(JSONArray(cards.map { card ->
                JSONObject().put("id", card.id.value).put("title", card.title).put("folder", card.folder)
                    .put("purpose", card.purpose).put("document", card.document)
            }).toString(2) + "\n")
        }
        for (event in digest.interesting.take(4000)) run.trace(JSONObject(event.toString()).put("source", "diagnostics"))
        run.copyWorkspace(chain.workspace, 0L)
        run.copyWorkspace(chain.personalRoot, 0L)

        val verdict = verdict(case, chain, delivery, digest, delivered, wallMillis, startedWall, endedWall,
            deliveredTexts, acknowledgementTexts, cards)
        run.verdict(verdict)
        val state = delivery.sightings.lastOrNull { it.state.isNotBlank() }?.state ?: "no-ticket"
        BenchmarkSummary.append(runsRoot, "| $runId | ${runId.substringAfter('-')} | ${case.id} | " +
            "${if (delivered) "是" else "否"} | ${format(wallMillis)} | $state | " +
            "${digest.assistantCalls}/${digest.orchestratorCalls}/${digest.workerCalls} | ${oneLine(delivered, delivery)} |")
        println("[${case.id}] delivered=$delivered wall=${format(wallMillis)} evidence ${run.dir}")
        return delivered
    } finally {
        chain.close()
        if (System.getProperty("deliveryBenchmarkKeepProfile").isNullOrBlank()) root.deleteRecursively()
        else println("[${case.id}] kept profile $root")
    }
}

private fun oneLine(delivered: Boolean, delivery: DeliveryRun): String =
    if (delivered) "已回到原对话" else "停在 " + (delivery.sightings.lastOrNull()?.let { "${it.state}/${it.turnStatus}" } ?: "no-ticket")

private fun format(millis: Long): String {
    val total = millis / 1000
    return "${total / 60}m${total % 60}s"
}

private fun verdict(
    case: BenchmarkCase,
    chain: BenchmarkChain,
    delivery: DeliveryRun,
    digest: DiagnosticDigest,
    delivered: Boolean,
    wallMillis: Long,
    startedWall: java.time.Instant,
    endedWall: java.time.Instant,
    deliveries: List<String>,
    acknowledgements: List<String>,
    cards: List<com.mindtravel.reduction.runtime.api.materials.Card>,
): String {
    val last = delivery.sightings.lastOrNull { it.state.isNotBlank() }
    val toDelivery = delivery.deliveredAt?.let { TimeUnit.NANOSECONDS.toMillis(it - delivery.startedNs) }
    val ticket = last?.let { "${it.state}（项目 ${it.project}${if (it.endedReason.isNotBlank()) "，结束原因 ${it.endedReason}" else ""}）" }
        ?: "没有工单"
    val stop = if (delivered) "无；工单结束且交付落回原对话。"
    else firstDeviation(last, chain.errorsSeen())
    val text = buildString {
        appendLine("# ${case.id} — 交付：${if (delivered) "是" else "否"}")
        appendLine()
        appendLine("- 入口：桌面对话（${if (case.attachment == null) "用户消息" else "仅附件，无提示词"}）")
        appendLine("- 请求：${case.request?.replace("\n", " ") ?: "附件 ${case.attachment?.localPath?.substringAfterLast('/')}"}")
        appendLine("- 模型：$MODEL @ ${DeepSeekHttp.DEFAULT_BASE_URL}（assistant / chief / staff 同一档）")
        appendLine("- 开始：$startedWall；结束：$endedWall")
        appendLine("- 耗时：总 ${format(wallMillis)}" + (toDelivery?.let { "（提交→交付 ${format(it)}）" } ?: ""))
        appendLine("- 工单终态：$ticket")
        appendLine("- 交付：${deliveries.size} 段（工单结束后进入对话；另有受理回执 ${acknowledgements.size} 条）")
        appendLine("- 模型调用：assistant ${digest.assistantCalls} / orchestrator ${digest.orchestratorCalls} / " +
            "worker ${digest.workerCalls} / subagent ${digest.subagentCalls}（worker 调用数即 worker 回合数）")
        appendLine("- 异常信号：无效模型输出 ${digest.invalidModelOutputs}，空完成 ${digest.emptyCompletions}")
        appendLine("- 首个偏离：$stop")
        chain.errorsSeen().takeIf { it.isNotEmpty() }?.let { appendLine("- 宿主报错：" + it.take(5).joinToString("；")) }
        val body = (deliveries + cards.map { it.document }).filter(String::isNotBlank)
        appendLine("- 质量：${QualityReview.note(case, body)}")
        appendLine()
        appendLine("## 状态序列")
        appendLine()
        appendLine("```")
        delivery.sightings.forEach { sighting ->
            appendLine("${sighting.project.ifBlank { "-" }} ${sighting.state} turn=${sighting.turnStatus.ifBlank { "-" }}")
        }
        appendLine("```")
        appendLine()
        if (cards.isNotEmpty()) {
            appendLine("## 卡片")
            appendLine()
            cards.forEach { card ->
                appendLine("### ${card.title}（${card.folder}，${card.document.length} 字符）")
                appendLine()
                appendLine(card.document.take(4000))
                appendLine()
            }
        }
        appendLine("## 交付摘录")
        appendLine()
        deliveries.take(2).forEach { appendLine(it.take(3000)); appendLine() }
        appendLine("## 复现")
        appendLine()
        appendLine("```sh")
        appendLine(". dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=${case.id} --console=plain")
        appendLine("```")
    }
    return text
}

private fun firstDeviation(last: TicketSighting?, errors: List<String>): String {
    if (last == null || last.state == "no-ticket") {
        return "对话 → assistant 工具 send_request：桌面 SuperAgent 没有为这条消息创建工单。"
    }
    val turn = last.turnStatus.ifBlank { "-" }
    val error = if (last.lastError.isNotBlank()) "，lastError=${last.lastError.take(300)}" else ""
    return when {
        last.ticketsTotal == 0 || last.state == "idle" ->
            "send_request → orchestrator_route accept：工单停在 ${last.state}（worker turnStatus=$turn）。"
        last.state.startsWith("working") ->
            "worker 回合（workspace executor → orchestrator_report）：工单仍在 ${last.state}，worker turnStatus=$turn$error。"
        last.state == "completed" ->
            "orchestrator_reply(result) → Outbox → SuperAgentConversationDelivery：工单 completed，但交付没有回到原对话。" +
                if (errors.isNotEmpty()) "（宿主报错：${errors.take(3).joinToString("；")}）" else ""
        else -> "工单停在 ${last.state}（worker turnStatus=$turn）$error。"
    }
}
