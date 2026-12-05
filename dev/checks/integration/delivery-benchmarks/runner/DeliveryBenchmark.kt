package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktopsuperagent.host.ProfileTemplate
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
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
private val provider = checkNotNull(ModelPlugins.provider("deepseek")) { "模型插件目录缺少 deepseek 声明" }
private val MODEL = provider.defaultModel.ifBlank { error("模型插件目录缺少 deepseek 默认模型") }
private val BASE = provider.defaultBaseUrl.ifBlank { error("模型插件目录缺少 deepseek 默认地址") }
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
    require(DeepSeekHttp.DEFAULT_BASE_URL == BASE) { "The live benchmark only talks to the official DeepSeek endpoint" }
    ProfileTemplate.requireDirectory(File(projectRoot, ProfileTemplate.DIRECTORY))
    val key = DeepSeekCredential.fromEnvironment()
    val runId = utcStamp() + "-" + gitShortSha(projectRoot)
    // Cases share nothing but the model endpoint: each gets its own profile, workspace and run directory.
    val startedAll = System.nanoTime()
    val pool = java.util.concurrent.Executors.newFixedThreadPool(cases.size.coerceAtLeast(1))
    val results = cases.map { case ->
        pool.submit<Boolean> {
            try { runCase(case, projectRoot, runsRoot, runId, timeoutMinutes, key) }
            catch (failure: Throwable) { println("[${case.id}] failed: $failure"); false }
        }
    }
    val failures = results.count { !it.get() }
    pool.shutdown()
    // The budget of this group in one line: what was run, how long, and how many of them delivered.
    println("live model group: ${cases.size} case(s), ${cases.size - failures} delivered, " +
        "${TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAll)} s wall, limit $timeoutMinutes min each")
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
    val template = File(projectRoot, ProfileTemplate.DIRECTORY)
    // Both private inputs are verified before a profile is opened or a request is built.
    val attachment = case.attachment?.let { BenchmarkCases.attachmentText(projectRoot, case) }
    val workspaceSnapshot = case.workspace?.let { WorkspaceSnapshots.snapshot(projectRoot, it) }
    val project = case.workspace?.name?.takeIf(String::isNotBlank) ?: PROJECT
    val root = Files.createTempDirectory("delivery-benchmark-${case.id}-").toFile()
    // The case starts from a copy; the snapshot itself is only read.
    workspaceSnapshot?.let { WorkspaceSnapshots.copyInto(it, File(root, "workspace")) }
    println("[${case.id}] profile $root")
    val chain = BenchmarkChain(root, project, template, key)
    val snapshotFiles = workspaceSnapshot?.let { WorkspaceSnapshots.relativeFiles(it) }.orEmpty()
    try {
        WorkflowPolicy.useConfig(chain.config)
        val startedWall = java.time.Instant.now()
        run.request(JSONObject()
            .put("case", case.id).put("tier", case.tier)
            .put("entry", if (attachment == null) "desktop.chat.submitText" else "desktop.chat.submitWithPictures")
            .put("text", case.request ?: "")
            .put("attachment", attachment?.let { file ->
                JSONObject().put("name", file.name).put("bytes", file.length())
                    .put("sha256", case.attachment!!.sha256).put("mediaType", "text/markdown")
            } ?: JSONObject.NULL)
            .put("model", MODEL).put("endpoint", BASE)
            .put("roles", "assistant/orchestrator/worker = $MODEL")
            .put("workspaceProject", project)
            .put("workspace", case.workspace?.let { workspace ->
                JSONObject().put("name", project).put("localPath", workspace.localPath)
                    .put("sha256", workspace.sha256).put("files", workspace.files)
            } ?: JSONObject.NULL)
            .put("startedAt", startedWall.toString()).put("runId", runId))

        val delivery = DeliveryRun(chain, run, TimeUnit.MINUTES.toMillis(timeoutMinutes), case.persona, case.request.orEmpty())
        delivery.startedNs = System.nanoTime()
        val submitted = if (attachment == null) chain.submitText(requireNotNull(case.request))
        else chain.submitAttachment(case.request.orEmpty(), attachment.name, "text/markdown", attachment.readText())
        check(submitted) { "The desktop conversation refused the message" }
        run.trace(JSONObject().put("source", "conversation").put("elapsedMs", 0).put("note", "user message submitted"))

        val delivered = delivery.wait()
        // The asked workspace may report before or after its ticket ends; the card is what counts.
        if (case.workspace != null && delivery.sightings.any { it.ticketsTotal > 0 }) delivery.waitForCard({ chain.savedCards().isNotEmpty() }, "personal")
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
        // A run that delivered nothing still records what the conversation said.
        run.deliveryFile("conversation.jsonl",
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
        // A snapshot's own files are inputs, not reports the assistant wrote during the run.
        val workspaceReports = readWorkspaceReports(File(File(run.dir, "delivery"), "workspace"), snapshotFiles)
        // What the completion message says was handed over must be there for this run's reader too.
        val missing = declaredDeliverables(deliveredTexts).filterNot { (kind, name) ->
            if (kind == "卡片") cards.any { it.title == name || "${it.folder}/${it.title}".trim('/') == name }
            else listOf(chain.workspace, chain.personalRoot).any { File(it, name).isFile }
        }.map { (kind, name) -> "$kind「$name」" }
        // A workspace case asks for a card about a whole folder: an index of a handful of lines is not that card.
        val thin = case.workspace != null && cards.isNotEmpty() && cards.maxOf { it.document.length } < MIN_WORKSPACE_CARD_CHARS
        // The work must have finished as completed, and the user must hold the result itself: a
        // completion message that only points somewhere needs the file or card it points at.
        val completed = delivery.sightings.lastOrNull { it.state.isNotBlank() }?.state == "completed"
        val pointerWithoutBody = cards.isEmpty() && workspaceReports.isEmpty() && isPointer(deliveredTexts)
        val deliveredForVerdict = completed && !pointerWithoutBody && missing.isEmpty() && !thin &&
            if (case.workspace != null) cards.isNotEmpty() else delivered
        if (missing.isNotEmpty()) run.trace(JSONObject().put("source", "verdict").put("missingDeliverables", JSONArray(missing)))

        val verdict = verdict(case, project, chain, delivery, digest, deliveredForVerdict, wallMillis,
            startedWall, endedWall, deliveredTexts, acknowledgementTexts, cards, workspaceReports, missing, completed, pointerWithoutBody)
        run.verdict(verdict)
        RunExports.publish(run.dir, case.id)
        val state = delivery.sightings.lastOrNull { it.state.isNotBlank() }?.state ?: "no-ticket"
        BenchmarkSummary.append(runsRoot, "| $runId | ${runId.substringAfter('-')} | ${case.id} | " +
            "${if (deliveredForVerdict) "是" else "否"} | ${format(wallMillis)} | $state | " +
            "${digest.assistantCalls}/${digest.orchestratorCalls}/${digest.workerCalls} | ${oneLine(case, deliveredForVerdict, delivery)} |")
        println("[${case.id}] delivered=$deliveredForVerdict wall=${format(wallMillis)} evidence ${run.dir}")
        return deliveredForVerdict
    } finally {
        chain.close()
        if (System.getProperty("deliveryBenchmarkKeepProfile").isNullOrBlank()) root.deleteRecursively()
        else println("[${case.id}] kept profile $root")
    }
}

private fun oneLine(case: BenchmarkCase, delivered: Boolean, delivery: DeliveryRun): String = when {
    delivered && case.workspace != null -> "卡片已入 personal 库"
    delivered -> "已回到原对话"
    case.workspace != null -> "未交付：没有卡片"
    else -> "停在 " + (delivery.sightings.lastOrNull()?.let { "${it.state}/${it.turnStatus}" } ?: "no-ticket")
}

private fun format(millis: Long): String {
    val total = millis / 1000
    return "${total / 60}m${total % 60}s"
}

private fun verdict(
    case: BenchmarkCase,
    project: String,
    chain: BenchmarkChain,
    delivery: DeliveryRun,
    digest: DiagnosticDigest,
    deliveredForVerdict: Boolean,
    wallMillis: Long,
    startedWall: java.time.Instant,
    endedWall: java.time.Instant,
    deliveries: List<String>,
    acknowledgements: List<String>,
    cards: List<com.mindtravel.reduction.runtime.api.materials.Card>,
    workspaceReports: List<ReportBody>,
    missing: List<String>,
    completed: Boolean,
    pointerWithoutBody: Boolean,
): String {
    val cardBodies = cards.map { ReportBody("卡片「${it.title}」", it.document) }
    val reportBodies = cardBodies + workspaceReports
    val body = (deliveries + reportBodies.map { it.text }).filter(String::isNotBlank)
    val pointerOnly = reportBodies.isNotEmpty() && (deliveries.isEmpty() || isPointer(deliveries))
    val last = delivery.sightings.lastOrNull { it.state.isNotBlank() }
    val toDelivery = delivery.deliveredAt?.let { TimeUnit.NANOSECONDS.toMillis(it - delivery.startedNs) }
    val ticket = last?.let { "${it.state}（项目 ${it.project}${if (it.endedReason.isNotBlank()) "，结束原因 ${it.endedReason}" else ""}）" }
        ?: "没有工单"
    val firstWorkspace = delivery.sightings.firstOrNull { it.project.isNotBlank() }?.project
    val stop = when {
        !completed && last?.state?.startsWith("person/") == true -> "未交付：工单停在等用户回答（${last.state}），最后一句是提问或阻塞说明，不是结果"
        pointerWithoutBody -> "未交付：对话里只有一句指向别处的话，没有正文，也没有可读的文件或卡片"
        missing.isNotEmpty() -> "未交付：完成消息列出的交付物不存在：" + missing.joinToString("、")
        case.workspace != null && cards.isNotEmpty() && cards.maxOf { it.document.length } < MIN_WORKSPACE_CARD_CHARS ->
            "未交付：卡片只有 ${cards.maxOf { it.document.length }} 字符，不足以汇总整个工作区（下限 $MIN_WORKSPACE_CARD_CHARS）"
        case.workspace != null && cards.isEmpty() -> "未交付：没有卡片"
        deliveredForVerdict && case.workspace != null -> "无；personal 卡片库已有卡片。"
        deliveredForVerdict -> "无；工单结束且交付落回原对话。"
        else -> delivery.declinedText?.let { "主管未受理，且已在对话中给出可见答复：" + plainText(it).take(200) }
            ?: firstDeviation(last, chain.errorsSeen())
    }
    val text = buildString {
        appendLine("# ${case.id} — 交付：${if (deliveredForVerdict) "是" else "否"}")
        appendLine()
        appendLine("- 入口：桌面对话（${when { case.attachment == null -> "用户消息"; case.request.isNullOrBlank() -> "仅附件，无提示词"; else -> "用户消息 + 附件" }}）")
        appendLine("- 请求：${listOfNotNull(case.request?.replace("\n", " "), case.attachment?.localPath?.substringAfterLast('/')?.let { "附件 $it" }).joinToString("；")}")
        if (case.workspace != null) {
            val snapshot = "快照 $project（${case.workspace.files} 个文件）"
            appendLine(if (firstWorkspace != null) "- 工作区：请求首先进入 $firstWorkspace；$snapshot"
            else "- 工作区：没有工单，请求未进入任何工作区；$snapshot")
        }
        appendLine("- 模型：$MODEL @ $BASE（assistant / orchestrator / worker 同一档）")
        appendLine("- 开始：$startedWall；结束：$endedWall")
        appendLine("- 耗时：总 ${format(wallMillis)}" + (toDelivery?.let { "（提交→交付 ${format(it)}）" } ?: ""))
        appendLine("- 工单终态：$ticket")
        appendLine("- 交付：${deliveries.size} 段（工单结束后进入对话；另有受理回执 ${acknowledgements.size} 条）")
        appendLine("- 模型调用：assistant ${digest.assistantCalls} / orchestrator ${digest.orchestratorCalls} / " +
            "worker ${digest.workerCalls} / subagent ${digest.subagentCalls}（worker 调用数即 worker 回合数）")
        appendLine("- 向用户提问：${delivery.questions.size} 次" + if (delivery.questions.isEmpty()) "" else
            "（" + delivery.questions.joinToString("；") { plainText(it).take(80) } + "）")
        appendLine("- 异常信号：无效模型输出 ${digest.invalidModelOutputs}，空完成 ${digest.emptyCompletions}")
        appendLine("- 首个偏离：$stop")
        chain.errorsSeen().takeIf { it.isNotEmpty() }?.let { appendLine("- 宿主报错：" + it.take(5).joinToString("；")) }
        appendLine("- 正文来源：交付正文 ${reportBodies.size} 份（卡片 ${cards.size} 份、workspace ${workspaceReports.size} 份）")
        appendLine("- 质量：${QualityReview.note(case, body)}")
        if (pointerOnly) {
            appendLine()
            appendLine("正文未回到对话，但${if (cards.isNotEmpty()) "卡片" else "报告"}可读。正文摘要：${plainText(reportBodies.joinToString(" ") { it.text }).take(600)}")
        }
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
        if (workspaceReports.isNotEmpty()) {
            appendLine("## 交付报告（workspace）")
            appendLine()
            workspaceReports.forEach { report ->
                appendLine("### ${report.source}（${report.text.length} 字符）")
                appendLine()
                appendLine(report.text.take(4000))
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

internal data class ReportBody(val source: String, val text: String)

private val REPORT_SUFFIXES = setOf("md", "markdown", "txt", "html", "htm", "csv", "tsv", "json")

/** Text the worker actually left behind, independent of the sentence it sent back to the chat. */
private fun readWorkspaceReports(root: File, snapshotFiles: Set<String>): List<ReportBody> {
    if (!root.isDirectory) return emptyList()
    return root.walkTopDown()
        .onEnter { it.name != ".git" }
        .filter { it.isFile && it.name != "AGENTS.md" && !it.name.startsWith(".") }
        .filter { file ->
            val relative = file.relativeTo(root).path.replace(File.separatorChar, '/')
            relative !in snapshotFiles
        }
        .filter { it.extension.lowercase() in REPORT_SUFFIXES && it.length() in 1..(2L * 1024 * 1024) }
        .sortedBy { it.path }
        .take(20)
        .mapNotNull { file ->
            runCatching { file.readText() }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
                ?.let { ReportBody(file.relativeTo(root).path.replace(File.separatorChar, '/'), it) }
        }
        .toList()
}

/** A card that sums up a workspace of hundreds of files; the empty index this guards against was about 2,500. */
private const val MIN_WORKSPACE_CARD_CHARS = 6000

/** The files and cards a completion message lists under its verified deliverables. */
private fun declaredDeliverables(deliveries: List<String>): List<Pair<String, String>> = deliveries.flatMap { text ->
    val listed = text.substringAfter("交付物（已核实）：", "").substringBefore("\n\n---")
    Regex("""^- (文件：(.+?)（工作区文件夹，\d+ 字节）|卡片：「(.+)」)$""", RegexOption.MULTILINE).findAll(listed).map { match ->
        if (match.groupValues[2].isNotEmpty()) "文件" to match.groupValues[2] else "卡片" to match.groupValues[3]
    }.toList()
}

/** A delivery sentence that only points at a card/report, rather than carrying the report itself. */
private fun isPointer(deliveries: List<String>): Boolean {
    val text = deliveries.joinToString(" ").lowercase()
    if (text.length >= 400) return false
    return text.length < 120 || listOf("卡片", "card", "read_card", "详见", "查看", "已交付", "见附件", "链接").any { it in text }
}

private fun plainText(text: String): String =
    text.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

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
