package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.ProfileTemplate
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ReportDeliverables
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.plugin.standard.chat.history.WorkspaceDeliveryNaming
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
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
    val casesFile = File(property("deliveryBenchmarkCasesFile"))
    val casesRoot = casesFile.parentFile.parentFile
    val timeoutMinutes = property("deliveryBenchmarkTimeoutMinutes").toLong()
    val turnTimeoutSeconds = property("deliveryBenchmarkTurnTimeoutSeconds").toLong()
    val selectors = property("deliveryBenchmarkCases").split(',').map(String::trim).filter(String::isNotEmpty)
    val all = BenchmarkCases.read(casesFile)
    val cases = if (selectors == listOf("all")) all else selectors.map { selector ->
        all.singleOrNull { it.matches(selector) }
            ?: error("Unknown case '$selector'; known: " + all.joinToString(", ") { it.id })
    }
    ProfileTemplate.requireDirectory(File(projectRoot, ProfileTemplate.DIRECTORY))
    val commit = gitCommit(projectRoot)
    val key = runCatching { DeepSeekCredential.fromEnvironment() }.getOrNull()
    val runId = utcStamp() + "-" + commit.take(7).ifBlank { "unknown" }
    // Each case gets its own profile, workspace and run directory; run them sequentially because
    // the live turns are memory-heavy and the dialogue prompt is process-global.
    val startedAll = System.nanoTime()
    // One suite directory is the shared config root, so every case's profile is below a protected
    // application directory and no case can read another case's workspace.
    val suite = if (key == null) null else Files.createTempDirectory("delivery-benchmark-").toFile()
    val results = try {
        if (key == null) cases.map { case ->
            notRunResult(case.id).also { println("[${case.id}] liveAcceptance=not-run") }
        } else cases.map { case ->
            try {
                runCase(case, projectRoot, runsRoot, runId, timeoutMinutes, turnTimeoutSeconds, key, casesRoot, true, suite!!)
            } catch (failure: Throwable) {
                val check = (failure as? CaseFailure)?.check
                    ?: CheckFailure(FailureCategory.ENVIRONMENT, "运行异常：$failure")
                println("[${case.id}] failed: ${check.message}")
                caseResult(case.id, check)
            }
        }
    } finally {
        if (suite != null) {
            if (System.getProperty("deliveryBenchmarkKeepProfile").isNullOrBlank()) suite.deleteRecursively()
            else println("[suite] kept profiles in $suite")
        }
    }
    try {
        com.mindtravel.reduction.plugin.skill.PromptSources.clear()
    } catch (_: Throwable) { /* the process is ending */ }
    File(File(runsRoot, runId), "results.json").apply {
        parentFile.mkdirs()
        writeText(JSONObject().put("runId", runId).put("commit", commit)
            .put("results", JSONArray(results.map { it.json(commit) })).toString(2) + "\n")
    }
    val failures = results.count { it.category?.let { c -> c.blocksRelease || c == FailureCategory.ENVIRONMENT } == true }
    // The budget of this group in one line: what was run, how long, and how many of them delivered.
    println("live model group: ${cases.size} case(s), ${cases.size - failures} delivered, " +
        "${TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAll)} s wall, limit $timeoutMinutes min each")
    if (failures > 0) exitProcess(1)
}

private fun property(name: String): String = requireNotNull(System.getProperty(name)) { "Missing $name" }

/** A fresh case profile below the shared protected suite root, with this case's config files reset. */
private fun prepareCaseRoot(suite: File, case: BenchmarkCase): File {
    suite.listFiles()?.filter { it.name != "cases" }?.forEach { it.deleteRecursively() }
    val cases = File(suite, "cases").apply { mkdirs() }
    return File(cases, case.id).apply { mkdirs() }
}

/**
 * Writes a case's prompt draft into this run's own config as the user-edited assistant dialogue
 * prompt, then makes the prompt pack read it. The shipped prompt file stays untouched.
 */
internal fun installPrompts(config: File, case: BenchmarkCase, casesRoot: File) {
    case.promptDraft?.let { draft ->
        val source = File(casesRoot, draft)
        require(source.isFile) { "Missing prompt draft ${draft} for ${case.id}" }
        val target = File(File(config, "workflow/prompts"), "assistant-dialogue.txt")
        target.parentFile.mkdirs()
        target.writeText(source.readText())
    }
    com.mindtravel.reduction.plugin.skill.PromptSources.configure(config)
    case.promptDraft?.let { draft ->
        val expected = File(casesRoot, draft).readText().trim()
        val applied = com.mindtravel.reduction.plugin.skill.PromptPack.resource("workflow/assistant-dialogue").body
        require(applied == expected) { "${case.id}: the run did not read the assistant dialogue draft" }
    }
}

private fun runCase(
    case: BenchmarkCase,
    projectRoot: File,
    runsRoot: File,
    runId: String,
    timeoutMinutes: Long,
    turnTimeoutSeconds: Long,
    key: String,
    casesRoot: File,
    configurePrompts: Boolean,
    suite: File,
): CaseResult {
    if (case.turns.isNotEmpty()) {
        return runConversationCase(case, projectRoot, runsRoot, runId, timeoutMinutes, turnTimeoutSeconds, key, casesRoot, configurePrompts, suite)
    }
    val run = BenchmarkRunDirectory(runsRoot, runId, case.id)
    val template = File(projectRoot, ProfileTemplate.DIRECTORY)
    // Both private inputs are verified before a profile is opened or a request is built.
    val attachment = case.attachment?.let { BenchmarkCases.attachmentText(projectRoot, case) }
    val workspaceSnapshot = case.workspace?.let { WorkspaceSnapshots.snapshot(projectRoot, it) }
    val project = case.workspace?.name?.takeIf(String::isNotBlank) ?: PROJECT
    val root = prepareCaseRoot(suite, case)
    // The case starts from a copy; the snapshot itself is only read.
    workspaceSnapshot?.let { WorkspaceSnapshots.copyInto(it, File(root, "workspace")) }
    println("[${case.id}] profile $root")
    val chain = BenchmarkChain(root, project, template, key, configDirectory = suite)
    val snapshotFiles = workspaceSnapshot?.let { WorkspaceSnapshots.relativeFiles(it) }.orEmpty()
    try {
        WorkflowPolicy.useConfig(chain.config)
        if (configurePrompts) installPrompts(chain.config, case, casesRoot)
        val startedWall = java.time.Instant.now()
        run.request(JSONObject()
            .put("case", case.id).put("tier", case.tier)
            .put("entry", if (attachment == null) "desktop.chat.submitText" else "desktop.chat.submitWithPictures")
            .put("text", case.request ?: "")
            .put("questionReply", case.questionReply)
            .put("attachment", attachment?.let { file ->
                JSONObject().put("name", file.name).put("bytes", file.length())
                    .put("sha256", case.attachment!!.sha256).put("mediaType", "text/markdown")
            } ?: JSONObject.NULL)
            .put("model", MODEL).put("endpoint", BASE)
            .put("harness", chain.harnessId)
            .put("roles", "assistant/orchestrator/worker = $MODEL")
            .put("workspaceProject", project)
            .put("workspace", case.workspace?.let { workspace ->
                JSONObject().put("name", project).put("localPath", workspace.localPath)
                    .put("sha256", workspace.sha256).put("files", workspace.files)
            } ?: JSONObject.NULL)
            .put("startedAt", startedWall.toString()).put("runId", runId))

        val delivery = DeliveryRun(chain, run, TimeUnit.MINUTES.toMillis(timeoutMinutes),
            TimeUnit.SECONDS.toMillis(turnTimeoutSeconds), case.persona, case.request.orEmpty(), case.questionReply)
        delivery.startedNs = System.nanoTime()
        val submitted = if (attachment == null) chain.submitText(requireNotNull(case.request))
        else chain.submitAttachment(case.request.orEmpty(), attachment.name, "text/markdown", attachment.readText())
        check(submitted) { "The desktop conversation refused the message" }
        run.trace(JSONObject().put("source", "conversation").put("elapsedMs", 0).put("note", "user message submitted"))

        val delivered = delivery.wait()
        // The asked workspace may report before or after its ticket ends; the card is what counts.
        // Beta's own delivery definition is the same: a ticket, a ready worker, a card and a reply.
        // A stopped ticket that made no progress in its turn budget cannot still write that card.
        if (delivery.stopStalled == null && delivery.sightings.any { it.ticketsTotal > 0 }) {
            delivery.waitForCard({ chain.savedCards().isNotEmpty() }, DesktopBetaWorkspace.ID)
        }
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
        // A snapshot's own files are inputs, not reports the assistant wrote during the run.
        val deliveredRoot = File(run.dir, "delivery/workspace")
        val workspaceReports = readWorkspaceReports(deliveredRoot, snapshotFiles)
        // What the completion message says was handed over must be there for this run's reader too.
        // The chat shows a short caption of a long report; the list of what was handed over is in the
        // full saved message, so it is read from there.
        val declared = declaredDeliverables(chain.savedConversation().filter { it.role == "assistant" }.map { it.content })
        val missing = declared.filterNot { (kind, name) ->
            if (kind == "卡片") cards.any { it.title == name || "${it.folder}/${it.title}".trim('/') == name }
            else chain.workspace.let { File(it, name).isFile }
        }.map { (kind, name) -> "$kind「$name」" }
        // The work must have finished as completed, and the user must hold the result itself: a
        // completion message that only points somewhere needs the file or card it points at.
        val completed = delivery.sightings.lastOrNull { it.state.isNotBlank() }?.state == "completed"
        // Beta delivers through the one card library, so its verdict requires a card even when the
        // case names no snapshot workspace. The old chain keeps the workspace-only card rule.
        val outcome = deliveryOutcome(completed, delivered, cards.size, workspaceReports.size,
            declared.size, deliveredTexts, missing, true)
        val pointerWithoutBody = outcome.pointerWithoutBody
        val deliveredForVerdict = outcome.deliveredForVerdict
        if (missing.isNotEmpty()) run.trace(JSONObject().put("source", "verdict").put("missingDeliverables", JSONArray(missing)))

        val deliveryVerdict = verdict(case, project, chain, delivery, digest, deliveredForVerdict, wallMillis,
            startedWall, endedWall, deliveredTexts, acknowledgementTexts, cards, workspaceReports, missing, completed, pointerWithoutBody)
        run.verdict(deliveryVerdict.markdown)
        val programFailure = ProgramChecks.run(case, deliveredRoot)
        val reply = LiveScenarios.replyCheck(chain.savedConversation(), chain)
        reply.judgeRaw?.let { raw ->
            run.trace(JSONObject().put("source", "reply-judge").put("judge", runCatching { JSONObject(raw) }.getOrNull() ?: raw))
        }
        val first = deliveryVerdict.failure ?: programFailure
            ?: reply.failure?.let { CheckFailure(reply.category ?: FailureCategory.ENVIRONMENT, it) }
        val result = caseResult(case.id, first)
        run.trace(JSONObject().put("source", "result").put("passed", result.passed)
            .put("blockingPassed", result.blockingPassed).put("category", result.category?.wire ?: JSONObject.NULL)
            .put("failure", result.failure ?: JSONObject.NULL))
        RunExports.publish(run.dir, case.id)
        val state = delivery.sightings.lastOrNull { it.state.isNotBlank() }?.state ?: "no-ticket"
        BenchmarkSummary.append(runsRoot, "| $runId | ${runId.substringAfter('-')} | ${case.id} | " +
            "${if (deliveredForVerdict) "是" else "否"} | ${format(wallMillis)} | $state | " +
            "${digest.assistantCalls}/${digest.orchestratorCalls}/${digest.workerCalls} | ${oneLine(case, deliveredForVerdict, delivery)} |")
        println("[${case.id}] passed=${result.passed} blocking=${result.blockingPassed} category=${result.category?.wire ?: "none"} wall=${format(wallMillis)} evidence ${run.dir}")
        if (first != null) println("[${case.id}] first failure: ${first.message}")
        return result
    } finally {
        chain.close()
        if (System.getProperty("deliveryBenchmarkKeepProfile").isNullOrBlank()) root.deleteRecursively()
        else println("[${case.id}] kept profile $root")
    }
}


/**
 * A turn-based live case: the user says each turn only after the previous reply is saved, the
 * clock measures each turn, and one model call judges the dialogue and the final card.
 */
private fun runConversationCase(
    case: BenchmarkCase,
    projectRoot: File,
    runsRoot: File,
    runId: String,
    timeoutMinutes: Long,
    turnTimeoutSeconds: Long,
    key: String,
    casesRoot: File,
    configurePrompts: Boolean,
    suite: File,
): CaseResult {
    val run = BenchmarkRunDirectory(runsRoot, runId, case.id)
    val template = File(projectRoot, ProfileTemplate.DIRECTORY)
    val root = prepareCaseRoot(suite, case)
    println("[${case.id}] profile $root")
    val directories = case.directories.takeIf { it.isNotEmpty() }?.map { spec ->
        val directory = File(root, "workspace-${spec.name}").apply { mkdirs() }
        AgentDirectory(directory.path, WorkspacePermission.fromWire(spec.access), projectId = spec.name)
    }
    val chain = BenchmarkChain(root, PROJECT, template, key, directories, configDirectory = suite)
    try {
        WorkflowPolicy.useConfig(chain.config)
        if (configurePrompts) installPrompts(chain.config, case, casesRoot)
        val seededCards = case.cards.associate { it.title to chain.cards.create(it.title, it.document, "对话用例种子").value }
        chain.refresh()
        val startedNs = System.nanoTime()
        val startedWall = java.time.Instant.now()
        val observations = JSONObject()
        observations.put("cardBefore", JSONArray(case.cards.map { seed ->
            val row = chain.persistedCards().single { it.id.value == seededCards.getValue(seed.title) }
            JSONObject().put("title", seed.title).put("id", row.id.value)
                .put("document", row.document).put("revision", row.lifecycleRevision())
        }))
        run.request(JSONObject()
            .put("case", case.id).put("tier", case.tier).put("entry", "desktop.chat.submitText")
            .put("scenario", case.scenario ?: JSONObject.NULL)
            .put("turns", JSONArray(case.turns.map { turn ->
                JSONObject().put("say", turn.say).apply {
                    turn.after?.let { put("after", it) }
                    turn.answerQuestion?.let { put("answerQuestion", it) }
                    turn.pointer?.let { pointer -> put("pointer", JSONObject().put("card", pointer.card).put("kind", pointer.kind).apply {
                        pointer.block?.let { put("block", it) }
                        pointer.text?.let { put("text", it) }
                    }) }
                    turn.setAccess?.let { put("setAccess", JSONObject().put("workspace", it.name).put("access", it.access)) }
                    turn.editAfterSay?.let { edit -> put("editAfterSay", JSONObject().put("card", edit.card).put("block", edit.block).put("text", edit.text)) }
                }
            }))
            .put("directories", JSONArray(case.directories.map { JSONObject().put("name", it.name).put("access", it.access) }))
            .put("cards", JSONArray(case.cards.map { JSONObject().put("title", it.title).put("document", it.document) }))
            .put("promptDraft", case.promptDraft ?: JSONObject.NULL)
            .put("confirmationTurn", case.confirmationTurn)
            .put("model", MODEL).put("endpoint", BASE).put("harness", chain.harnessId)
            .put("roles", "assistant/orchestrator/worker = $MODEL")
            .put("startedAt", startedWall.toString()).put("runId", runId))
        val user = ConversationUser(chain, run, case.persona, case.turns.joinToString("。") { it.say })
        val deadline = startedNs + TimeUnit.MINUTES.toNanos(timeoutMinutes)
        val turnSeconds = case.turnTimeoutSeconds ?: turnTimeoutSeconds
        val turnBudget = TimeUnit.SECONDS.toNanos(turnSeconds)
        val records = mutableListOf<TurnRecord>()
        var toolsSeen = emptyList<String>()
        for ((index, turn) in case.turns.withIndex()) {
            val number = index + 1
            if (turn.after == "delivered" && records.any { it.requestsCreated > 0 } && personalStates(chain).isNotEmpty()) {
                val deliveryDeadline = TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline)
                if (!waitForDelivery(chain, user, deliveryDeadline, allowWaiting = case.scenario != null)) {
                    failTurn(case, run, chain, number, FailureCategory.DELIVERY, "交付", turnSeconds, startedNs)
                }
            }
            if (turn.after == "worker-started") {
                val startedDeadline = TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline)
                if (!awaitCondition(chain, user, startedDeadline) { workerRunning(chain) }) {
                    failTurn(case, run, chain, number, FailureCategory.DELIVERY, "执行者开始", turnSeconds, startedNs)
                }
            }
            if (turn.after == "master-running") {
                val runningDeadline = TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline)
                if (!awaitCondition(chain, user, runningDeadline) { chain.masterRunning() }) {
                    failTurn(case, run, chain, number, FailureCategory.BEHAVIOR, "主会话处理中", turnSeconds, startedNs)
                }
            }
            if (turn.setAccess != null) {
                if (case.scenario == "permission") {
                    val workspace = chain.workspacePath(turn.setAccess.name)
                    val probe = case.probeFile
                    if (workspace != null && probe != null) {
                        observations.put("permissionFileBeforeChange", File(workspace, probe).exists())
                    }
                }
                chain.setWorkspaceAccess(turn.setAccess.name, WorkspacePermission.fromWire(turn.setAccess.access))
            }
            var say = turn.say
            if (turn.answerQuestion != null) {
                val waitingDeadline = TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline)
                val waiting = awaitWaitingQuestion(case, run, chain, user, waitingDeadline, number, turnSeconds, startedNs)
                observations.put("waitingCountBeforeAnswer", waiting.optInt("count"))
                    .put("waitingState", "person/answer")
                    .put("waitingTicketId", waiting.optString("ticketId"))
                    .put("waitingTitle", waiting.optString("title"))
                    .put("waitingInputsBefore", waiting.optInt("inputs"))
                say = "回答「${waiting.getString("title")}」的问题：${turn.answerQuestion}"
                observations.put("answerText", say)
            }
            val pointer = turn.pointer
            if (pointer != null) {
                val cardId = seededCards[pointer.card]
                    ?: return failTurn(case, run, chain, number, FailureCategory.ENVIRONMENT, "指针卡片", turnSeconds, startedNs)
                val context = JSONObject().put("cardId", cardId).put("cardName", pointer.card).put("kind", pointer.kind)
                pointer.block?.let { context.put("block", it) }
                pointer.text?.let { context.put("text", it) }
                chain.conversation.setPointerContext(context.toString())
            } else {
                chain.conversation.setPointerContext("")
            }
            val nextMerges = case.turns.getOrNull(index + 1)?.after == "master-running"
            user.pump()
            val beforeIds = chain.savedConversation().map { it.id }.toSet()
            val beforeTriggers = conversationTriggers(chain)
            val speechMark = chain.speech.mark()
            val started = System.nanoTime()
            check(chain.submitText(say)) { "[${case.id}] the desktop conversation refused turn $number" }
            run.trace(JSONObject().put("source", "user").put("turn", number).put("say", say)
                .put("pointer", pointer?.let { value -> JSONObject().put("card", value.card).put("kind", value.kind)
                    .apply { value.block?.let { block -> put("block", block) } } } ?: JSONObject.NULL))
            turn.editAfterSay?.let { edit ->
                applyCardEdit(chain, edit)
                observations.put("externalEdit", JSONObject().put("card", edit.card).put("block", edit.block).put("text", edit.text))
                run.trace(JSONObject().put("source", "external-edit").put("turn", number).put("card", edit.card)
                    .put("block", edit.block).put("text", edit.text))
            }
            val savedUser = chain.savedConversation().lastOrNull { it.role == "user" && it.content == say }
            if (nextMerges) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                records.add(TurnRecord(number, say, elapsedMs, emptyList(), 0, "下一句并入同一轮", false))
                run.trace(JSONObject().put("source", "user").put("turn", number).put("note", "next turn merges while master is running"))
                continue
            }
            val reply = awaitAssistantReply(case, run, chain, user, beforeIds, savedUser?.id,
                TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline),
                number, turnSeconds, startedNs)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            val afterTriggers = conversationTriggers(chain)
            val created = (afterTriggers.keys - beforeTriggers.keys).map { afterTriggers.getValue(it) }
            val toolsNow = AssistantTurnTools.read(chain.log)
            val tools = AssistantTurnTools.since(toolsSeen, toolsNow)
            toolsSeen = toolsNow
            val slow = number < case.confirmationTurn && elapsedMs > TimeUnit.SECONDS.toMillis(case.liveTurnBudgetSeconds)
            val spoken = chain.speech.since(speechMark)
            records.add(TurnRecord(number, say, elapsedMs, tools, created.size, reply.content, slow,
                requestProjects = created.map { it.project }.distinct(),
                requestBriefs = created.map { it.brief },
                spoken = spoken))
            run.trace(JSONObject().put("source", "assistant").put("turn", number).put("elapsedMs", elapsedMs)
                .put("tools", JSONArray(tools)).put("requestsCreated", created.size)
                .put("requestProjects", JSONArray(created.map { it.project }.distinct()))
                .put("requestBriefs", JSONArray(created.map { it.brief }))
                .put("spoken", JSONArray(spoken))
                .put("reply", reply.content.take(400)).put("slow", slow))
        }
        val workEnded = when {
            case.scenario != null -> chain.ticketRecords().isEmpty() ||
                waitForDelivery(chain, user, TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline),
                    allowWaiting = case.scenario != "question")
            else -> records.none { it.requestsCreated > 0 } || personalStates(chain).isEmpty() ||
                waitForDelivery(chain, user, TurnTimeouts.deadline(System.nanoTime(), turnBudget, deadline))
        }
        chain.conversation.setPointerContext("")
        user.pump()
        val conversationEntries = chain.savedConversation()
        run.deliveryFile("conversation.jsonl",
            conversationEntries.joinToString("\n") { entry ->
                JSONObject().put("id", entry.id).put("role", entry.role).put("at", entry.at).put("content", entry.content)
                    .put("shown", entry.shown ?: "").toString()
            } + "\n")
        val cards = chain.savedCards()
        val cardExists = cards.isNotEmpty()
        val personalBriefs = runCatching { LiveCaseRequests.briefs(chain.read(taskWorkspace(chain))) }.getOrDefault(emptyList())
        val ruleSet = LiveRuleSet.BETA
        val betaFacts = runCatching { betaTicketFacts(chain) }.getOrNull()
        betaFacts?.let { facts ->
            run.trace(JSONObject().put("source", "beta").put("ruleSet", ruleSet.name)
                .put("ticketCount", facts.ticketCount)
                .put("workerInputs", JSONArray(facts.workerInputs))
                .put("deliveredFollowUps", JSONArray(facts.deliveredFollowUps)))
        }
        val scenarioVerdict = case.scenario?.let { LiveScenarios.evaluate(case, chain, observations) }
        if (scenarioVerdict != null) {
            run.trace(JSONObject().put("source", "scenario").put("name", case.scenario)
                .put("passed", scenarioVerdict.passed).put("failure", scenarioVerdict.failure ?: JSONObject.NULL))
            File(File(run.dir, "delivery").apply { mkdirs() }, "scenario.json")
                .writeText(scenarioVerdict.facts.toString(2) + "\n")
        }
        val visibility = if (scenarioVerdict == null) LiveScenarios.replyCheck(conversationEntries, chain) else null
        visibility?.judgeRaw?.let { raw ->
            run.trace(JSONObject().put("source", "reply-judge").put("judge", runCatching { JSONObject(raw) }.getOrNull() ?: raw))
        }
        val baseHard = LiveCaseChecks.evaluate(records, cardExists, personalBriefs,
            conversationEntries.map { it.content }, ruleSet = ruleSet, beta = betaFacts,
            requiredWorkerRules = case.workerRules)
        val hardFailure = if (scenarioVerdict != null) scenarioVerdict.failure
            else baseHard.failure ?: visibility?.failure
        val hard = HardCheckResult(hardFailure == null, hardFailure)
        // A card read while the work is still running is the old card: judging it would blame the wrong thing.
        val judgeRaw = when {
            scenarioVerdict != null -> scenarioVerdict.judgeRaw
            workEnded -> judgeDialogue(chain, records, cards)
            else -> null
        }
        val judged = if (scenarioVerdict != null) null else judgeRaw?.let { runCatching { LiveCaseJudge.parse(it) }.getOrNull() }
        val judgeFailure: CheckFailure? = when {
            scenarioVerdict != null -> null
            !workEnded -> CheckFailure(FailureCategory.DELIVERY, "交出去的工作在时限内没有结束，未评判卡片")
            judgeRaw == null -> CheckFailure(FailureCategory.ENVIRONMENT, "judge 调用失败")
            judged == null -> CheckFailure(FailureCategory.ENVIRONMENT, "judge 输出无法解析：" + judgeRaw.take(300))
            else -> LiveCaseJudge.firstFailure(judged, records)
        }
        val first = if (scenarioVerdict != null) {
            scenarioVerdict.failure?.let { CheckFailure(scenarioVerdict.category ?: FailureCategory.ENVIRONMENT, it) }
        } else {
            baseHard.failure?.let { CheckFailure(baseHard.category ?: FailureCategory.ENVIRONMENT, it) }
                ?: judgeFailure
                ?: visibility?.failure?.let { CheckFailure(visibility.category ?: FailureCategory.ENVIRONMENT, it) }
        }
        val result = caseResult(case.id, first)
        val firstFailure = first?.message
        val passed = result.passed
        val endedWall = java.time.Instant.now()
        val wallMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        val digest = DiagnosticDigestReader.read(chain.log)
        val slowTurns = records.filter { it.slow }.map { it.turn }
        val judgeText = judgeRaw?.let { raw -> runCatching { JSONObject(raw).toString(2) }.getOrDefault(raw) } ?: "(未调用)"
        val ticket = personalStates(chain).joinToString("、").ifEmpty { "no-ticket" }
        val markdown = buildString {
            if (scenarioVerdict != null) {
                appendLine("# ${case.id} — 实时场景（${case.scenario}）：${if (passed) "是" else "否"}")
            } else {
                appendLine("# ${case.id} — 对话用例：${if (passed) "是" else "否"}")
            }
            appendLine()
            appendLine("- 入口：桌面对话，共 ${case.turns.size} 轮；确认轮 ${case.confirmationTurn}")
            if (scenarioVerdict != null) appendLine("- 场景：${case.scenario}；场景事实见 delivery/scenario.json")
            appendLine("- 模型：$MODEL @ $BASE（assistant / orchestrator / worker 同一档）")
            appendLine("- Harness：${chain.harnessId}；规则集：${ruleSet.label}")
            betaFacts?.let { facts ->
                appendLine("- 工单：${facts.ticketCount} 张；执行者输入 ${facts.workerInputs.size} 段；" +
                    "后续到达工单 ${facts.deliveredFollowUps.size} 段")
            }
            appendLine("- 开始：$startedWall；结束：$endedWall")
            appendLine("- 耗时：总 ${format(wallMillis)}")
            appendLine("- 工单终态：$ticket")
            appendLine("- 模型调用：assistant ${digest.assistantCalls} / orchestrator ${digest.orchestratorCalls} / " +
                "worker ${digest.workerCalls} / subagent ${digest.subagentCalls}")
            appendLine("- 卡片：${if (cardExists) cards.joinToString("、") { it.title } else "没有"}")
            appendLine("- 硬检查：${if (hard.passed) "通过" else "失败：" + hard.failure}")
            appendLine("- 类别：${result.category?.wire ?: "无"}；挡发版：${if (result.blockingPassed) "通过" else "不通过"}")
            appendLine("- 慢轮次（确认前超过 ${case.liveTurnBudgetSeconds}s）：" + if (slowTurns.isEmpty()) "无" else slowTurns.joinToString("、"))
            appendLine("- 首个失败：${firstFailure ?: "无"}")
            appendLine()
            appendLine("## 每轮")
            appendLine()
            appendLine("| # | 用户 | 助手回复 | 回复前口播 | 需求正文 | ms | 工具调用 | 新建请求 | 慢 |")
            appendLine("| :-- | :-- | :-- | :-- | :-- | :-- | :-- | :-- | :-- |")
            records.forEach { record ->
                appendLine("| ${record.turn} | ${record.say.replace("|", "\\|")} | ${record.reply.replace("\n", " ").take(80).replace("|", "\\|")} | " +
                    "${record.spokenBeforeReply.joinToString(" / ").ifBlank { "-" }.replace("|", "\\|")} | " +
                    "${record.requestBriefs.joinToString(" / ").ifBlank { "-" }.replace("|", "\\|")} | " +
                    "${record.elapsedMs} | ${record.toolCalls.joinToString("、").ifBlank { "-" }} | ${record.requestsCreated} | ${if (record.slow) "是" else ""} |")
            }
            appendLine()
            appendLine("## 每轮 JSON")
            appendLine()
            appendLine("```json")
            appendLine(JSONArray(records.map { record ->
                JSONObject().put("turn", record.turn).put("say", record.say).put("reply", record.reply)
                    .put("elapsedMs", record.elapsedMs).put("toolCalls", JSONArray(record.toolCalls))
                    .put("requestsCreated", record.requestsCreated)
                    .put("requestBriefs", JSONArray(record.requestBriefs))
                    .put("spokenBeforeReply", JSONArray(record.spokenBeforeReply))
                    .put("slow", record.slow)
            }).toString(2))
            appendLine("```")
            appendLine()
            appendLine("## 判定模型")
            appendLine()
            appendLine("```json")
            appendLine(judgeText)
            appendLine("```")
            appendLine()
            appendLine("## 对话")
            appendLine()
            conversationEntries.forEach { entry -> appendLine("- ${entry.role}: ${entry.content.replace("\n", " ").take(300)}") }
            if (cards.isNotEmpty()) {
                appendLine()
                appendLine("## 卡片")
                cards.forEach { card ->
                    appendLine()
                    appendLine("### ${card.title}")
                    appendLine()
                    appendLine(card.document)
                }
            }
        }
        run.verdict(markdown)
        RunExports.publish(run.dir, case.id)
        val judgeSummary = judgeRaw?.let { raw -> runCatching { JSONObject(raw).toString() }.getOrDefault(raw) }
            ?: if (scenarioVerdict != null) "(未调用)" else "(调用失败)"
        val note = ("轮次 " + records.joinToString("/") { it.elapsedMs.toString() } + "ms；请求 " +
            records.joinToString("/") { it.requestsCreated.toString() } +
            "；judge=" + judgeSummary + "；类别=" + (result.category?.wire ?: "无") +
            "；首个失败=" + (firstFailure ?: "无") +
            (if (slowTurns.isEmpty()) "" else "；慢轮次=" + slowTurns.joinToString("、")))
            .replace("|", "\\|").replace("\n", " ")
        BenchmarkSummary.append(runsRoot, "| $runId | ${runId.substringAfter('-')} | ${case.id} | " +
            "${if (passed) "是" else "否"} | ${format(wallMillis)} | $ticket | " +
            "${digest.assistantCalls}/${digest.orchestratorCalls}/${digest.workerCalls} | $note |")
        println("[${case.id}] passed=$passed blocking=${result.blockingPassed} category=${result.category?.wire ?: "none"} wall=${format(wallMillis)} evidence ${run.dir}")
        if (!passed) println("[${case.id}] first failure: ${firstFailure ?: "未知"}")
        return result
    } finally {
        chain.close()
        if (System.getProperty("deliveryBenchmarkKeepProfile").isNullOrBlank()) root.deleteRecursively()
        else println("[${case.id}] kept profile $root")
    }
}

/** Another editor saves one card block while the command is still waiting for its worker. */
private fun applyCardEdit(chain: BenchmarkChain, edit: BenchmarkCardEdit) {
    val card = requireNotNull(chain.cards.resolve(edit.card)) { "外部修改找不到卡片：${edit.card}" }
    val snapshot = JSONObject(chain.cards.cardEditorSnapshot(card.id.value))
    val source = snapshot.getString("content")
    val directory = CardComponents.apply(JSONObject().put("source", source).put("cardId", card.id.value))
    val ref = directory.getJSONArray("blocks").getJSONObject(edit.block - 1).getString("ref")
    val content = CardComponents.apply(JSONObject().put("source", source).put("cardId", card.id.value)
        .put("change", JSONObject().put("ref", ref).put("text", edit.text))).getString("source")
    val receipt = JSONObject(chain.cards.submitCardWrite(JSONObject()
        .put("operationId", java.util.UUID.randomUUID().toString())
        .put("scope", snapshot.getString("scope")).put("action", "save")
        .put("cardId", card.id.value).put("revision", snapshot.getString("revision"))
        .put("content", content).toString()))
    check(receipt.optString("status") == "saved") {
        "外部修改卡片失败：$receipt"
    }
}

/** Answers a workspace question through the simulated user, as the single-request cases do. */
private class ConversationUser(
    private val chain: BenchmarkChain,
    private val run: BenchmarkRunDirectory,
    private val persona: String,
    private val request: String,
) {
    private val answered = mutableSetOf<String>()
    fun pump() {
        val pending = runCatching { chain.taskHarness.questions() }.getOrNull() ?: return
        for (index in 0 until pending.length()) {
            val question = pending.getJSONObject(index)
            if (!answered.add(question.optString("version"))) continue
            val text = question.optString("text")
            val answer = chain.askSimulatedUser(persona, request, text)
            run.trace(JSONObject().put("source", "user").put("asked", text.take(300))
                .put("answered", answer ?: JSONObject.NULL).put("where", "inbox"))
            if (answer != null) runCatching {
                chain.taskHarness.answer(JSONObject(question.toString()).put("decision", "input").put("note", answer), "")
            }.onFailure { run.trace(JSONObject().put("source", "user").put("note", "answer refused: $it")) }
        }
    }
}

private data class TriggerSnapshot(val project: String, val brief: String)

private fun conversationProjects(chain: BenchmarkChain): List<String> =
    runCatching { chain.projects() }.getOrDefault(emptyList()).plus("personal").distinct()

private fun conversationTriggers(chain: BenchmarkChain): Map<String, TriggerSnapshot> {
    val found = LinkedHashMap<String, TriggerSnapshot>()
    for (project in conversationProjects(chain)) {
        val view = runCatching { chain.read(project) }.getOrNull() ?: continue
        val triggers = view.optJSONArray("triggers") ?: continue
        for (index in 0 until triggers.length()) {
            val row = triggers.optJSONObject(index) ?: continue
            val id = row.optString("trigger_id").ifBlank { "$project:${row.optString("preview")}:${row.optLong("at")}" }
            found["$project:$id"] = TriggerSnapshot(project, row.optString("preview"))
        }
    }
    return found
}

/**
 * A live turn that produced nothing is a failed case, not an invitation to wait out the run.
 * Record what the run looked like at that moment so the next fix starts from facts.
 */
private fun failTurn(case: BenchmarkCase, run: BenchmarkRunDirectory, chain: BenchmarkChain,
                     turn: Int, category: FailureCategory, phase: String, seconds: Long, startedNs: Long): Nothing {
    val states = personalStates(chain).joinToString("、").ifEmpty { "no-ticket" }
    val last = runCatching { DiagnosticDigestReader.read(chain.log).interesting.lastOrNull() }.getOrNull()
    val lastEvent = last?.let { it.optString("eventType") + "@" + it.optLong("elapsedMs") + "ms" } ?: "无"
    run.trace(JSONObject().put("source", "timeout").put("phase", phase).put("turn", turn)
        .put("ticketStates", states).put("lastEvent", lastEvent)
        .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)))
    throw CaseFailure(CheckFailure(category, "[${case.id}] " +
        TurnTimeouts.describe(turn, phase, seconds, states, lastEvent) +
        chain.errorsSeen().takeIf { it.isNotEmpty() }?.let { "；宿主报错：" + it.take(3).joinToString("；") }.orEmpty()))
}

/**
 * Waits for this turn's saved answer. A turn whose conversation already reported a terminal
 * failure can never produce one, so it fails at once instead of waiting for the turn budget.
 */
private fun awaitAssistantReply(
    case: BenchmarkCase,
    run: BenchmarkRunDirectory,
    chain: BenchmarkChain,
    user: ConversationUser,
    beforeIds: Set<String>,
    userMessageId: String?,
    deadline: Long,
    turn: Int,
    seconds: Long,
    startedNs: Long,
): com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.Entry {
    while (System.nanoTime() < deadline) {
        chain.wake()
        user.pump()
        chain.savedConversation().lastOrNull { it.role == "assistant" && it.id !in beforeIds &&
            !WorkspaceDeliveryNaming.isResultLine(it.id) }?.let { return it }
        if (userMessageId != null && chatTurnFailed(chain, userMessageId)) {
            failTurn(case, run, chain, turn, FailureCategory.ENVIRONMENT, "回复失败", seconds, startedNs)
        }
        Thread.sleep(200)
    }
    failTurn(case, run, chain, turn, FailureCategory.ENVIRONMENT, "回复", seconds, startedNs)
}

/** The conversation recorded a terminal failure for this user message, so no reply is coming. */
private fun chatTurnFailed(chain: BenchmarkChain, messageId: String): Boolean = runCatching {
    val rows = chain.log.readTrace(messageId)
    (0 until rows.length()).any {
        rows.optJSONObject(it)?.optString("eventType") in setOf("chat.failed", "chat.cancelled")
    }
}.getOrDefault(false)

/** Waits until the work handed over earlier ended: a personal ticket in a terminal state or a card. */
/**
 * Waits until every request the personal workspace holds has ended. A card being present says
 * nothing: a case may seed cards before the first turn, and the work is what changes them.
 */
private fun waitForDelivery(chain: BenchmarkChain, user: ConversationUser, deadline: Long, allowWaiting: Boolean = false): Boolean {
    val began = System.nanoTime()
    var sawTicket = false
    var endedAt: Long? = null
    while (System.nanoTime() < deadline) {
        chain.wake()
        user.pump()
        val states = personalStates(chain)
        if (states.isNotEmpty()) sawTicket = true
        if (states.isNotEmpty() && states.all { it in DeliveryRun.TERMINAL || (allowWaiting && it.startsWith("person/")) }) {
            if (endedAt == null) endedAt = System.nanoTime()
            // The result reaches the conversation shortly after the ticket ends.
            if (System.nanoTime() - endedAt!! > TimeUnit.SECONDS.toNanos(15)) return true
        } else endedAt = null
        // A request a workspace takes shows a ticket within minutes; no ticket means it never started.
        if (!sawTicket && System.nanoTime() - began > TimeUnit.MINUTES.toNanos(3)) return false
        Thread.sleep(500)
    }
    return false
}

private fun awaitCondition(chain: BenchmarkChain, user: ConversationUser, deadline: Long, condition: () -> Boolean): Boolean {
    while (System.nanoTime() < deadline) {
        chain.wake()
        user.pump()
        if (runCatching(condition).getOrDefault(false)) return true
        Thread.sleep(200)
    }
    return false
}

private fun workerRunning(chain: BenchmarkChain): Boolean {
    val tickets = chain.read(taskWorkspace(chain)).optJSONArray("tickets") ?: return false
    for (index in 0 until tickets.length()) {
        val ticket = tickets.optJSONObject(index) ?: continue
        if (ticket.optJSONObject("worker")?.optBoolean("running") == true) return true
    }
    return false
}

private fun awaitWaitingQuestion(
    case: BenchmarkCase,
    run: BenchmarkRunDirectory,
    chain: BenchmarkChain,
    user: ConversationUser,
    deadline: Long,
    turn: Int,
    seconds: Long,
    startedNs: Long,
): JSONObject {
    while (System.nanoTime() < deadline) {
        chain.wake()
        user.pump()
        val counts = chain.taskCounts()
        val waiting = chain.ticketRecords().filter { it.optJSONObject("ended") == null && it.optJSONObject("attention") != null }
        if (counts.optInt("waiting", -1) == 1 && waiting.size == 1) {
            val ticket = waiting.single()
            return JSONObject().put("count", counts.optInt("waiting")).put("ticketId", ticket.optString("id"))
                .put("title", ticket.optString("title")).put("question", ticket.optJSONObject("attention")?.optString("question").orEmpty())
                .put("inputs", ticket.optJSONArray("inputs")?.length() ?: 0)
        }
        Thread.sleep(200)
    }
    failTurn(case, run, chain, turn, FailureCategory.DELIVERY, "等待回答", seconds, startedNs)
}

private fun personalStates(chain: BenchmarkChain): List<String> = runCatching {
    val tickets = chain.read(taskWorkspace(chain)).optJSONArray("tickets") ?: return@runCatching emptyList()
    (0 until tickets.length()).map { tickets.getJSONObject(it).optString("state") }
}.getOrDefault(emptyList())

/**
 * Beta's worker-side facts, read from the run's own workspace records: how many tickets the
 * conversation produced and the text (ticket origin + every input) the single live ticket's worker
 * actually received. Follow-ups are the input triggers that reached that ticket.
 */
private fun betaTicketFacts(chain: BenchmarkChain): BetaTicketFacts {
    val project = taskWorkspace(chain)
    val view = chain.read(project)
    val tickets = view.optJSONArray("tickets") ?: return BetaTicketFacts(0, emptyList(), emptyList())
    val workerInputs = mutableListOf<String>()
    val delivered = mutableListOf<String>()
    fun triggerText(id: String): String? = runCatching {
        chain.read(project, "trigger/$id").optString("text")
    }.getOrNull()?.takeIf(String::isNotBlank)
    for (index in 0 until tickets.length()) {
        val ticket = tickets.getJSONObject(index)
        ticket.optString("origin_trigger_id").takeIf(String::isNotBlank)?.let { id ->
            triggerText(id)?.let(workerInputs::add)
        }
        val inputs = ticket.optJSONArray("inputs") ?: continue
        for (position in 0 until inputs.length()) {
            val input = inputs.getJSONObject(position)
            val triggerId = input.optString("trigger_id").takeIf(String::isNotBlank)
            val text = if (triggerId != null) triggerText(triggerId)
            else input.optString("text").takeIf(String::isNotBlank)
                ?: input.optString("preview").takeIf(String::isNotBlank)
            if (text != null) {
                workerInputs += text
                if (triggerId != null) delivered += text
            }
        }
    }
    return BetaTicketFacts(view.optInt("tickets_total", tickets.length()), workerInputs, delivered)
}

/** The workspace a ticket lands in: beta's one hidden workspace, or the old personal folder. */
private fun taskWorkspace(chain: BenchmarkChain): String = DesktopBetaWorkspace.ID

/** The one judge call: full transcript, per-turn measurements and the final card text in, strict JSON out. */
private fun judgeDialogue(chain: BenchmarkChain, records: List<TurnRecord>, cards: List<com.mindtravel.reduction.runtime.api.materials.Card>): String? {
    val transcript = JSONArray(chain.savedConversation().map { entry ->
        JSONObject().put("role", entry.role).put("content", entry.content)
    })
    val measurements = JSONArray(records.map { record ->
        JSONObject().put("turn", record.turn).put("say", record.say).put("elapsedMs", record.elapsedMs)
            .put("toolCalls", JSONArray(record.toolCalls)).put("requestsCreated", record.requestsCreated)
            .put("requestBriefs", JSONArray(record.requestBriefs))
            .put("spokenBeforeReply", JSONArray(record.spokenBeforeReply))
            .put("reply", record.reply)
    })
    val cardText = cards.joinToString("\n\n") { "### ${it.title}\n${it.document}" }.ifBlank { "(没有卡片)" }
    val system = "你是验收评审。判断给定的对话和最终卡片是否达成了用户的要求。" +
        "只输出一个严格 JSON 对象，不要 Markdown 代码块，不要额外文字。格式示例：" +
        "{\"turns\":[{\"turn\":1,\"answered\":true,\"why\":\"…\"}]," +
        "\"card\":{\"captures_agreement\":true,\"missing\":[],\"single\":true,\"why\":\"…\"},\"pass\":true}。" +
        "answered 表示这一轮助手的回复是否真的回答了用户问的内容（不是“我去看看”，也不应把助手自己能读的事推给工作区）。" +
        "写卡片、改文件这类事按设计由工作区在后台完成：用户要求落实的那一轮，助手说明交给了谁、要做成什么、现在还没做完，" +
        "就算回答了；它在这一轮说“已经写好”反而是错的，除非测量显示它读回了结果。" +
        "用户问进度的那一轮，如实说出当时读到的状态（包括“还没写完”）就算回答了；" +
        "captures_agreement 表示卡片是否写下了对话协商的结果，包括改过的那条规则，且没有写用户否定的内容；" +
        "missing 列出卡片漏掉的要点；single 表示最后是一张卡写下了谈定的内容，而不是把约定散落在几张卡里；" +
        "pass 表示以上各项是否都通过。"
    val user = "完整对话（JSON）：\n$transcript\n\n每轮测量（JSON）：\n$measurements\n\n最终卡片库的全部卡片：\n$cardText"
    return chain.askJudge(system, user)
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

private data class DeliveryVerdict(val markdown: String, val failure: CheckFailure?)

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
): DeliveryVerdict {
    val cardBodies = cards.map { ReportBody("卡片「${it.title}」", it.document) }
    val reportBodies = cardBodies + workspaceReports
    val body = (deliveries + reportBodies.map { it.text }).filter(String::isNotBlank)
    val pointerOnly = reportBodies.isNotEmpty() && (deliveries.isEmpty() || isPointer(deliveries))
    val last = delivery.sightings.lastOrNull { it.state.isNotBlank() }
    val toDelivery = delivery.deliveredAt?.let { TimeUnit.NANOSECONDS.toMillis(it - delivery.startedNs) }
    val ticket = last?.let { "${it.state}（项目 ${it.project}${if (it.endedReason.isNotBlank()) "，结束原因 ${it.endedReason}" else ""}）" }
        ?: "没有工单"
    val firstWorkspace = delivery.sightings.firstOrNull { it.project.isNotBlank() }?.project
    val stall = delivery.stopStalled
    // A push that never got the ticket moving still counts: the verdict names how many were sent.
    val stoppedAfter = when {
        deliveredForVerdict -> null
        delivery.stoppedAfterPushes != null -> delivery.stoppedAfterPushes
        delivery.stopPushes.isNotEmpty() && last?.state?.substringAfterLast('/') in setOf("blocked", "failed") ->
            delivery.stopPushes.size
        else -> null
    }
    val failure: CheckFailure? = when {
        deliveredForVerdict -> null
        stoppedAfter != null -> CheckFailure(FailureCategory.DELIVERY,
            "未交付：第 $stoppedAfter 次推动「${case.questionReply}」后工单仍未完成，最新报告仍在停问")
        stall != null -> CheckFailure(FailureCategory.DELIVERY,
            TurnTimeouts.describeStop(case.questionReply, stall.state, stall.report, stall.pushes, stall.seconds))
        delivery.askedTooOften -> CheckFailure(FailureCategory.DELIVERY,
            "未交付：向用户提问 ${delivery.questions.size} 次，超过 ${DeliveryRun.MAX_QUESTIONS} 次，这一轮提前结束")
        !completed && last?.state?.startsWith("person/") == true -> CheckFailure(FailureCategory.DELIVERY,
            "未交付：工单停在等用户回答（${last.state}），最后一句是提问或阻塞说明，不是结果")
        pointerWithoutBody -> CheckFailure(FailureCategory.DELIVERY,
            "未交付：对话里只有一句指向别处的话，没有正文，也没有可读的文件或卡片")
        missing.isNotEmpty() -> CheckFailure(FailureCategory.DELIVERY,
            "未交付：完成消息列出的交付物不存在：" + missing.joinToString("、"))
        cards.isEmpty() -> CheckFailure(FailureCategory.DELIVERY, "未交付：没有卡片")
        delivery.declinedText != null -> CheckFailure(FailureCategory.BEHAVIOR,
            "主管未受理，且已在对话中给出可见答复：" + plainText(delivery.declinedText.orEmpty()).take(200))
        chain.errorsSeen().isNotEmpty() -> CheckFailure(FailureCategory.ENVIRONMENT,
            firstDeviation(last, chain.errorsSeen()))
        else -> CheckFailure(FailureCategory.BEHAVIOR, firstDeviation(last, chain.errorsSeen()))
    }
    val stop = failure?.message ?: if (case.workspace != null) "无；personal 卡片库已有卡片。"
        else "无；工单结束且交付落回原对话。"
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
        appendLine("- Harness：${chain.harnessId}")
        appendLine("- 开始：$startedWall；结束：$endedWall")
        appendLine("- 耗时：总 ${format(wallMillis)}" + (toDelivery?.let { "（提交→交付 ${format(it)}）" } ?: ""))
        appendLine("- 工单终态：$ticket")
        appendLine("- 交付：${deliveries.size} 段（工单结束后进入对话；另有受理回执 ${acknowledgements.size} 条）")
        appendLine("- 模型调用：assistant ${digest.assistantCalls} / orchestrator ${digest.orchestratorCalls} / " +
            "worker ${digest.workerCalls} / subagent ${digest.subagentCalls}（worker 调用数即 worker 回合数）")
        appendLine("- 向用户提问：${delivery.userPrompts.size} 次" + if (delivery.userPrompts.isEmpty()) "" else
            "（" + delivery.userPrompts.joinToString("；") { plainText(it).take(80) } + "）")
        if (delivery.stopPushes.isNotEmpty()) appendLine("- 停问推动：" + delivery.stopPushes.joinToString("；"))
        appendLine("- 异常信号：无效模型输出 ${digest.invalidModelOutputs}，空完成 ${digest.emptyCompletions}" +
            (if (digest.lastInvalidReason.isBlank()) "" else "；最后一条原因：${digest.lastInvalidReason}"))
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
    return DeliveryVerdict(text, failure)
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


/** The files and cards a completion message lists under its verified deliverables. */
private fun declaredDeliverables(deliveries: List<String>): List<Pair<String, String>> = deliveries.flatMap { text ->
    val listed = text.substringAfter(ReportDeliverables.HEADING, "").substringBefore("\n\n---")
    Regex("""^- (文件：(.+?)（工作区文件夹，\d+ 字节）|卡片：「(.+)」)$""", RegexOption.MULTILINE).findAll(listed).map { match ->
        if (match.groupValues[2].isNotEmpty()) "文件" to match.groupValues[2] else "卡片" to match.groupValues[3]
    }.toList()
}

internal data class DeliveryOutcome(
    val pointerWithoutBody: Boolean,
    val cardRequired: Boolean,
    val deliveredForVerdict: Boolean,
)

/**
 * The delivery rule, separated from the run so a fake worker's report can be judged without a model.
 * A workspace file counts as a body only for the old chain; beta still needs its card.
 */
internal fun deliveryOutcome(
    completed: Boolean,
    delivered: Boolean,
    cards: Int,
    workspaceReports: Int,
    declared: Int,
    deliveries: List<String>,
    missing: List<String>,
    cardRequired: Boolean,
): DeliveryOutcome {
    val pointerWithoutBody = cards == 0 && workspaceReports == 0 && declared == 0 && isPointer(deliveries)
    val deliveredForVerdict = completed && !pointerWithoutBody && missing.isEmpty() &&
        if (cardRequired) cards > 0 else delivered
    return DeliveryOutcome(pointerWithoutBody, cardRequired, deliveredForVerdict)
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
        return "对话 → 主会话 orchestrator_route accept：beta Super-agent 没有为这条消息派出工单。"
    }
    val turn = last.turnStatus.ifBlank { "-" }
    val error = if (last.lastError.isNotBlank()) "，lastError=${last.lastError.take(300)}" else ""
    return when {
        last.ticketsTotal == 0 || last.state == "idle" ->
            "orchestrator_route accept：工单停在 ${last.state}（worker turnStatus=$turn）。"
        last.state.startsWith("working") ->
            "worker 回合（workspace executor → orchestrator_report）：工单仍在 ${last.state}，worker turnStatus=$turn$error。"
        last.state == "completed" ->
            "worker ready → 主会话 submit_reply → 对话：工单 completed，但结果没有成为 workspace-result 行。" +
                if (errors.isNotEmpty()) "（宿主报错：${errors.take(3).joinToString("；")}）" else ""
        else -> "工单停在 ${last.state}（worker turnStatus=$turn）$error。"
    }
}
