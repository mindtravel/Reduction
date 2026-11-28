package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.harness.DispatchEvent
import com.mindtravel.reduction.harness.DispatchPhase
import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.core.journal.EvidenceWake
import com.mindtravel.reduction.core.journal.RunLedgerDatabase
import com.mindtravel.reduction.core.journal.UserReviewReceipt
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.core.tool.StaffExecutorRoute
import java.io.File
import com.mindtravel.reduction.harness.prompts.PromptResource
import com.mindtravel.reduction.harness.ReviewDelivery
import com.mindtravel.reduction.harness.blockingIssue
import com.mindtravel.reduction.harness.ReviewTarget
import com.mindtravel.reduction.harness.prompts.PromptPack

/**
 * The staff runs this app has started, each under a small number of its own: 1, 2, 3…
 * The numbers are given out here and nowhere else. The assistant speaks of "任务 2"; which
 * folder that run lives in and what the computer calls it is looked up here, so neither
 * has to pass through the assistant's hands.
 *
 * Each run is also a record of what happened, in the words that were actually used: the
 * task as it was handed over, when, and what came back. Committed to SQLite, so it survives
 * the app being restarted.
 */
class AgentRuns(private val database: RunLedgerDatabase, eventsDirectory: File,
                private val now: () -> Long = System::currentTimeMillis) {

    val authorityId: String get() = database.authority

    class Run(
        val number: Int,
        /** What the launcher on the computer calls this run. */
        val launcherId: String,
        val folderName: String,
        val folder: String,
        /** The task exactly as it was handed over. */
        val task: String,
        val write: Boolean,
        /** The run may change the project: its record ends with what it changed. */
        val changesProject: Boolean,
        val startedAt: Long,
        /** The files or regions the task says it will change, as declared on its card. */
        val scope: List<String> = emptyList(),
        /** Who did the work: "opencode" or "claude". */
        val engine: String = "opencode",
        /** The card the task was read from and the result is written back to; blank when there is none. */
        val card: String = "",
        /** Stands for exactly what was asked, where, and of whom: the same request has the same one. */
        val fingerprint: String = "",
        var endedAt: Long = 0,
        /** How it ended: 完成, 失败, 中断 or 已停止. Empty while running. */
        var outcome: String = "",
        /** What the staff handed back, word for word. */
        var result: String = "",
        var submittedReport: String? = null,
        var diff: String = "",
        val criteria: List<String> = emptyList(),
        val outputs: List<String> = emptyList(),
        val declaredScope: List<String> = scope,
        val relation: String = "",
        val reviewRevision: Long = 0,
        var evidenceRefs: Map<String, String> = emptyMap(),
        val reviewOf: Int = 0,
        var reviewVerdict: String = "",
        var functionalVerdict: String = "",
        var retryVerdict: String = "",
        var deliveryReport: String? = null,
        var deliveryRevision: Long = 0,
        var deliveryImages: List<ChatImage> = emptyList(),
        val dispatchKey: String = "",
        val previousAttempt: Int = 0,
        val retryEvidence: String = "",
        val inputSnapshot: String = "",
        val promptResources: List<String> = emptyList(),
        val requestedSkills: List<String> = emptyList(),
        val availableSkillResources: List<String> = emptyList(),
        val requiredTools: String = "",
        val androidDeviceSerial: String? = null,
        val attemptNumber: Int = 1,
        val workflowId: String = "",
        val nodeId: String = "",
        phase: DispatchPhase,
        var dispatchError: String = "",
        var reviewDecision: String = "",
        var executionFolder: String = folder,
        /** Display lineage only. Retry and acceptance still use their own evidence. */
        val taskOf: Int = 0,
        val evidenceItem: Int = 0,
        val evidenceRevision: Long = 0,
        val taskTitle: String = "",
        var resolvedBy: Int = 0,
        var recoveryBlock: String = "",
        var blockReason: String = "",
        var resumeOnUserRequest: Boolean = false,
        var needsUserCheck: Boolean = false,
        var userApprovalRevision: Long = -1,
        val projectId: String = "",
        var projectReview: String = "",
        val executorRoute: StaffExecutorRoute? = null
    ) {
        private var dispatch = phase
        val phase: String get() = dispatch.wire
        internal val archived: Boolean get() = dispatch == DispatchPhase.Archived
        internal fun transition(event: DispatchEvent) { dispatch = event.apply(dispatch) }
        val finished: Boolean get() = outcome.isNotEmpty()
        init {
            require(!archived || outcome in terminalOutcomes) { "归档执行必须保留已结束状态" }
        }
        val isolatedWrite: Boolean get() = write && executionFolder != folder
        val patchSeal: String get() = evidenceRefs.keys.singleOrNull { it.startsWith("patch/") }?.removePrefix("patch/").orEmpty()

        /** The first line of the task, to tell runs apart. */
        val blockedAtOldScript: Boolean get() = outcome == FAILED &&
            result.contains("task-environment.ps1", ignoreCase = true) &&
            result.contains("PSSecurityException", ignoreCase = true) &&
            (result.contains("预检") || result.contains("未取得任务内容"))
        val title: String get() = task.trim().lineSequence().firstOrNull().orEmpty().take(TITLE_CHARS)
    }

    /** A write task stopped because a running task had already declared one of its files. */
    class Conflict(
        val at: Long,
        val folder: String,
        val declared: String,
        val withRun: Int,
        val withTask: String,
        /** The task card of the run that was stopped, word for word. */
        val task: String
    )

    /** Told after every change, so that what is shown of the runs can follow. */
    @Volatile
    var onChange: () -> Unit = {}
    @Volatile var changeVersion: Long = 0
        private set

    val events = AgentEventJournal(eventsDirectory)
    private val runs = ArrayList<Run>()
    private val promptArchive = mutableMapOf<String, String>()

    @Synchronized fun archivedPrompt(run: Run, reference: String): String? =
        if (reference in run.promptResources || reference in run.availableSkillResources) promptArchive[reference] else null
    // A fresh process has no live preparers. A persisted reservation can then be released.
    private val dispatching = HashSet<Int>()
    @Synchronized internal fun beginDispatch(run: Run) { check(dispatching.add(run.number)) }
    @Synchronized internal fun endDispatch(run: Run) { dispatching.remove(run.number) }
    @Synchronized internal fun isDispatching(run: Run): Boolean = run.number in dispatching

    private val conflicts = ArrayList<Conflict>()
    private var lastNumber = 0

    init {
        val stored = database.load()
        if (stored == null) save() else restore(stored)
    }

    private fun restore(saved: JSONObject) {
        runs.clear()
        conflicts.clear()
        promptArchive.clear()
        saved.optJSONObject("promptArchive")?.let { archive ->
            archive.keys().forEach { key -> promptArchive[key] = archive.getString(key) }
        }
        lastNumber = saved.optInt("last")
        val list = saved.optJSONArray("runs") ?: JSONArray()
        require(saved.getInt("schemaVersion") == SCHEMA_VERSION) { "执行账本需要当前结构，请先完成独立转换" }
        for (i in 0 until list.length()) {
            val item = list.getJSONObject(i)
            runs += Run(
                recoveryBlock = item.optString("recoveryBlock"), resumeOnUserRequest = item.optBoolean("resumeOnUserRequest"), needsUserCheck = item.optBoolean("needsUserCheck"), taskOf = item.optInt("taskOf"), taskTitle = item.optString("taskTitle"), resolvedBy = item.optInt("resolvedBy"),
                number = item.getInt("number"), launcherId = item.getString("id"),
                executorRoute = if (item.has("executorRoute")) StaffExecutorRoute(item.optString("executorRoute")) else null,
                projectReview = item.optString("projectReview"), projectId = item.optString("projectId"), folderName = item.getString("folderName"), folder = item.getString("folder"),
                executionFolder = item.optString("executionFolder", item.getString("folder")),
                task = item.optString("task"), write = item.optBoolean("write"),
                changesProject = item.optBoolean("changes"), startedAt = item.optLong("startedAt"),
                scope = strings(item.optJSONArray("scope")),
                    declaredScope = strings(item.optJSONArray("declaredScope") ?: item.optJSONArray("scope")),
                criteria = strings(item.optJSONArray("criteria")),
                promptResources = strings(item.optJSONArray("promptResources")),
                requestedSkills = strings(item.optJSONArray("requestedSkills")),
                availableSkillResources = strings(item.optJSONArray("availableSkillResources")),
                outputs = strings(item.optJSONArray("outputs")), reviewRevision = item.optLong("reviewRevision"),
                relation = item.optString("relation"),
                    blockReason = item.optString("blockReason"),
                reviewOf = item.optInt("reviewOf"), reviewVerdict = item.optString("reviewVerdict"), functionalVerdict = item.optString("functionalVerdict"), retryVerdict = item.optString("retryVerdict"),
                evidenceRefs = item.optJSONObject("evidenceRefs")?.let { obj -> obj.keys().asSequence().associateWith { obj.getString(it) } }.orEmpty(),
                evidenceItem = item.optInt("evidenceItem"), evidenceRevision = item.optLong("evidenceRevision"),
                userApprovalRevision = item.optLong("userApprovalRevision", -1),
                engine = item.optString("engine", "opencode"), card = item.optString("card"),
                fingerprint = item.optString("fingerprint"),
                endedAt = item.optLong("endedAt"), outcome = item.optString("outcome"),
                submittedReport = if (item.has("submittedReport")) item.getString("submittedReport") else null,
                deliveryRevision = item.optLong("deliveryRevision"), deliveryReport = if (item.has("deliveryReport")) item.getString("deliveryReport") else null,
                deliveryImages = ChatImage.listFromJson(item.optJSONArray("deliveryImages")?.toString().orEmpty()),
                dispatchKey = item.optString("dispatchKey"), previousAttempt = item.optInt("previousAttempt"), retryEvidence = item.optString("retryEvidence"), inputSnapshot = item.optString("inputSnapshot"), requiredTools = item.optString("requiredTools"),
                androidDeviceSerial = item.optString("androidDeviceSerial").ifBlank { null },
                attemptNumber = item.optInt("attemptNumber", 1), workflowId = item.optString("workflowId"),
                nodeId = item.optString("nodeId"), reviewDecision = item.optString("reviewDecision"),
                phase = dispatchPhase(item), dispatchError = item.optString("dispatchError"),
                result = item.optString("result"), diff = item.optString("diff")
            )
        }
        val stopped = saved.optJSONArray("conflicts") ?: JSONArray()
        for (i in 0 until stopped.length()) {
            val item = stopped.getJSONObject(i)
            conflicts += Conflict(
                at = item.optLong("at"), folder = item.optString("folder"),
                declared = item.optString("declared"), withRun = item.optInt("withRun"),
                withTask = item.optString("withTask"), task = item.optString("task")
            )
        }
    }

    private fun dispatchPhase(item: JSONObject): DispatchPhase {
        val value = item.opt("phase") as? String
        return requireNotNull(DispatchPhase.decode(value)) {
            "执行账本记录 #${item.getInt("number")} 缺少当前派发状态，请先完成独立转换"
        }
    }

    private fun strings(list: JSONArray?): List<String> =
        if (list == null) emptyList() else (0 until list.length()).map { list.optString(it) }.filter { it.isNotEmpty() }

    @Synchronized
    fun add(
        launcherId: String, folderName: String, folder: String, task: String, write: Boolean = false,
        changesProject: Boolean = false, engine: String = "opencode", card: String = "", fingerprint: String = "",
        scope: List<String> = emptyList(), criteria: List<String> = emptyList(), reviewOf: Int = 0,
        evidenceItem: Int = 0, evidenceRevision: Long = 0,
        outputs: List<String> = emptyList(), reviewRevision: Long = 0, relation: String = "", declaredScope: List<String> = scope,
        dispatchKey: String = "", previous: Run? = null, workflowId: String = "", nodeId: String = "", phase: DispatchPhase = DispatchPhase.Reserved, retryEvidence: String = "", inputSnapshot: String = "",
        taskOf: Int = 0, taskTitle: String = "", requiredTools: String = "", projectId: String = "",
        androidDeviceSerial: String? = null,
        promptParts: List<PromptResource> = emptyList(), requestedSkills: List<String> = emptyList(),
        executorRoute: StaffExecutorRoute? = null
    ): Run {
        require(phase != DispatchPhase.Archived) { "新执行不能以归档状态创建" }
        val availableSkills = if (promptParts.isEmpty()) emptyList() else PromptPack.skills
        val run = Run(
            ++lastNumber, launcherId, folderName, folder, task.trim(), write, changesProject, now(),
            evidenceItem = evidenceItem, evidenceRevision = evidenceRevision,
            inputSnapshot = inputSnapshot, requiredTools = requiredTools, androidDeviceSerial = androidDeviceSerial, dispatchKey = dispatchKey, previousAttempt = previous?.number ?: 0, retryEvidence = retryEvidence, attemptNumber = (previous?.attemptNumber ?: 0) + 1,
            workflowId = workflowId, nodeId = nodeId, phase = phase,
            reviewOf = reviewOf, reviewRevision = reviewRevision, relation = relation.ifEmpty { if (taskOf > 0) "replacement" else "" }, outputs = outputs, declaredScope = declaredScope, criteria = criteria, scope = scope, engine = engine, card = card, fingerprint = fingerprint,
            projectId = projectId, taskOf = taskOf, taskTitle = taskTitle,
            promptResources = promptParts.map { it.reference }, requestedSkills = requestedSkills,
            availableSkillResources = availableSkills.map { it.reference }, executorRoute = executorRoute
        )
        (promptParts + availableSkills).forEach { promptArchive[it.reference] = it.source }
        runs += run
        while (runs.size > KEPT) {
            val references = runs.flatMap { listOf(it.taskOf, it.previousAttempt, it.reviewOf, it.resolvedBy) }.toSet()
            val old = runs.firstOrNull { candidate ->
                candidate.number !in references && candidate.taskOf == 0 && candidate.previousAttempt == 0 &&
                    candidate.reviewOf == 0 && candidate.nodeId.isEmpty() && candidate.archived &&
                    candidate.outcome == DONE && !candidate.write && !candidate.changesProject &&
                    !candidate.needsUserCheck && candidate.reviewDecision.isEmpty() && candidate.outputs.isEmpty() &&
                    candidate.evidenceRefs.isEmpty() && candidate.deliveryImages.isEmpty() && candidate.diff.isEmpty() &&
                    candidate.submittedReport.isNullOrBlank() &&
                    (candidate.deliveryReport.isNullOrBlank() || candidate.deliveryReport == candidate.result)
            } ?: break
            runs.remove(old)
        }
        save()
        com.mindtravel.reduction.core.journal.TurnReplay.allocated(run.number, run.launcherId)
        return run
    }

    @Synchronized
    fun find(number: Int): Run? = runs.firstOrNull { it.number == number }

    /** The run that was given this very request before, if there was one. */
    @Synchronized
    fun sameRequest(fingerprint: String): Run? = runs.lastOrNull { it.fingerprint.isNotEmpty() && it.fingerprint == fingerprint }

    /** Runs not yet known to be over, oldest first. */
    @Synchronized
    fun unfinished(): List<Run> = runs.filter { !it.finished }

    @Synchronized
    internal fun hasUnfinished(): Boolean = runs.any { !it.finished }

    @Synchronized
    fun latest(): Run? = runs.lastOrNull()

    /** Every run on record, newest first. */
    @Synchronized
    fun all(): List<Run> = runs.reversed()

    /** Records how [run] ended and what it handed back. The first ending recorded is the one that stays. */
    @Synchronized
    fun end(run: Run, outcome: String, result: String = "", diff: String = "", report: String = result, images: List<ChatImage> = emptyList(), submittedReport: String? = null) {
        if (run.finished) return
        run.outcome = outcome
        run.deliveryRevision++
        run.deliveryReport = report
        run.deliveryImages = images
        run.result = result.trim()
        run.submittedReport = submittedReport
        run.diff = diff.trim()
        run.endedAt = now()
        save()
    }

    /** Keeps the task card that was stopped, and which running task its declared file clashed with. */
    @Synchronized
    fun recordConflict(folder: String, declared: List<String>, withRun: Run, task: String) {
        conflicts += Conflict(now(), folder, declared.joinToString("、"), withRun.number, withRun.title, task.trim())
        while (conflicts.size > CONFLICTS_KEPT) conflicts.removeAt(0)
        save()
    }

    /** The conflicts on record, oldest first. */
    @Synchronized
    fun conflictRecords(): List<Conflict> = conflicts.toList()

    @Synchronized fun resolveFailure(number: Int, proofNumber: Int, evidence: String): String {
        val original = find(number) ?: return "原执行单不存在"
        val proof = find(proofNumber) ?: return "补交执行单不存在"
        if (original.resolvedBy == proofNumber) return "原单已关联该完成凭据"
        if (!original.finished || original.reviewOf != 0 || original.needsUserCheck ||
            original.outcome in setOf(DONE, REVIEW) || original.resolvedBy != 0)
            return "仅支持尚未解决且无需用户判决的失败执行单"
        if (proof.number <= number || proof.outcome != DONE) return "需要后续已验收凭据"
        var ancestor = proof
        while (ancestor.number != number) {
            val parent = find(ancestor.previousAttempt) ?: find(ancestor.taskOf)
            if (parent == null || parent.number >= ancestor.number) return "补交凭据必须属于原单执行链"
            ancestor = parent
        }
        val rows = runCatching { ReviewEvidence.decode(evidence) }.getOrElse { return it.message ?: "请提供原单逐项证据数组" }
        val checks = original.criteria.ifEmpty { listOf(original.task) }
        val verified = mutableMapOf<String, String>()
        if (rows.size != checks.size) return "须覆盖原单全部验收条件"
        val seen = mutableSetOf<Int>()
        for (row in rows) {
            val item = row.item
            val ref = row.ref
            if (ref.startsWith("review/") && ref !in proof.evidenceRefs) {
                val parts = ref.split('/', limit = 3)
                val reviewer = parts.getOrNull(1)?.toIntOrNull()?.let(::find)
                val key = parts.getOrNull(2).orEmpty()
                if (reviewer == null || reviewer.number <= proof.number || reviewer.reviewOf != proof.number ||
                    reviewer.projectId != proof.projectId || reviewer.write || reviewer.reviewVerdict != "PASS" ||
                    reviewer.outcome !in setOf(REVIEW, DONE) || !key.startsWith("tool/"))
                    return "引用须来自直接关联补交单且通过的独立只读复核"
                verified[ref] = reviewer.evidenceRefs[key] ?: return "复核中没有该工具证据"
            }
            if (item !in 1..checks.size || !seen.add(item) || (ref !in proof.evidenceRefs && ref !in verified) ||
                !(ref.startsWith("tool/") || ref.startsWith("image/") || ref.startsWith("review/")))
                return "每项需要补交单上的直接证据和通过理由"
            if (checks[item-1].startsWith("[截图]") && !ref.startsWith("image/")) return "该项需要实际图片"
        }
        proof.evidenceRefs = proof.evidenceRefs + verified
        original.resolvedBy = proofNumber
        original.reviewDecision = evidence
        original.recoveryBlock = ""
        original.resumeOnUserRequest = false
        save()
        return "原单 $number 已按补交 $proofNumber 的证据结案"
    }

    @Synchronized fun deferFailure(number: Int, condition: String, resumeOnUserRequest: Boolean = false): Boolean {
        val run = find(number) ?: return false
        if (!run.finished || run.reviewOf != 0 || run.outcome in setOf(DONE, REVIEW) || condition.isBlank()) return false
        run.recoveryBlock = condition.trim().take(600)
        run.resumeOnUserRequest = resumeOnUserRequest
        save()
        return true
    }

    fun Run.repeatedFailure(): Boolean {
        if (!finished || outcome in setOf(DONE, REVIEW)) return false
        val parent = find(previousAttempt) ?: find(taskOf) ?: return false
        return parent.finished && parent.outcome !in setOf(DONE, REVIEW)
    }

    @Synchronized
    fun awaitUserDecision(number: Int): Boolean {
        val run = find(number) ?: return false
        if (run.outcome != REVIEW || run.reviewOf != 0) return false
        if (!run.needsUserCheck) {
            run.needsUserCheck = true
            save()
        }
        return true
    }

    /** All pending deliveries, including older attempts. Reviews stay attached to the attempt they assess. */
    @Synchronized
    fun reviewQueue(): JSONArray {
        val pending = runs.filter { it.outcome == REVIEW }
        val targets = pending.map { if (it.reviewOf > 0) it.reviewOf else it.number }.distinct()
        val byNumber = runs.associateBy { it.number }
        val reviews = runs.filter { it.reviewOf > 0 }.groupBy { it.reviewOf }
        return JSONArray(targets.map { number ->
            val run = byNumber[number]
            val related = reviews[number].orEmpty()
            JSONObject().put("run", number).put("title", run?.taskTitle?.ifBlank { run.title })
                .put("status", run?.outcome ?: "原记录缺失").put("needsUserCheck", run?.needsUserCheck == true)
                .put("pending", JSONArray(pending.filter { it.number == number || it.reviewOf == number }.map { it.number }))
                .put("reviews", JSONArray(related.map {
                    JSONObject().put("run", it.number).put("status", it.outcome.ifBlank { "进行中" })
                        .put("verdict", it.reviewVerdict)
                }))
        })
    }

    fun reviewError(run: Run, evidence: String): String? {
        val rows = runCatching { ReviewEvidence.decode(evidence) }.getOrElse { return it.message ?: "evidence 须为逐项验收的 JSON 数组" }
        return reviewError(run, rows)
    }

    private fun reviewError(run: Run, rows: List<ReviewEvidence>): String? {
        if (run.needsUserCheck) return "等待用户对已展示交付版本的答复"
        if (run.reviewOf != 0) return "请在原执行单上提交验收"
        val checks = run.criteria.ifEmpty { listOf(run.task) }
        if (rows.size != checks.size) return "验收项数量应为 ${checks.size}"
        val seen = mutableSetOf<Int>()
        for (row in rows) {
            val index = row.item
            if (index !in 1..checks.size || !seen.add(index)) return "验收项编号缺失、重复或越界"
            if (run.write || row.review != null) {
                val review = row.review ?: return "第 ${index} 项缺少独立只读验收任务"
                val reviewer = find(review.number)
                if (reviewer == null || reviewer.write || reviewer.reviewOf != run.number ||
                    reviewer.reviewVerdict != "PASS" || reviewer.outcome != REVIEW ||
                    (reviewer.reviewRevision > 0 && reviewer.reviewRevision != run.deliveryRevision)) return "第 ${index} 项缺少独立只读验收任务"
                val verifyRef = review.ref
                if (!verifyRef.startsWith("tool/") || verifyRef !in reviewer.evidenceRefs) return "第 ${index} 项缺少验收任务的实际工具证据"
            }
            val ref = row.ref
            if (!run.evidenceRefs.containsKey(ref)) return "任务 ${run.number} 没有证据 $ref"
            if (checks[index - 1].startsWith("[截图]") && !ref.startsWith("image/")) return "第 ${index} 项必须引用本次任务的实际图片"
        }
        return null
    }

    @Synchronized
    fun accept(number: Int, evidence: String): Boolean {
        val run = find(number) ?: return false
        val rows = runCatching { ReviewEvidence.decode(evidence) }.getOrNull() ?: return false
        if (run.outcome != REVIEW || reviewError(run, rows) != null) return false
        for (row in rows) {
            val review = row.review ?: continue
            val reviewer = checkNotNull(find(review.number))
            val ref = review.ref
            run.evidenceRefs = run.evidenceRefs + ("review/${reviewer.number}/$ref" to reviewer.evidenceRefs.getValue(ref))
            reviewer.outcome = DONE
        }
        run.needsUserCheck = false
        run.reviewDecision = evidence.trim()
        run.outcome = DONE
        run.result += "\n\n【验收依据】\n" + evidence.trim()
        save()
        return true
    }

    @Synchronized
    fun reject(number: Int, reason: String): Boolean {
        val run = find(number) ?: return false
        if (run.outcome != REVIEW || reason.isBlank()) return false
        run.reviewDecision = reason.trim()
        run.outcome = FAILED
        run.result += "\n\n【验收驳回】\n" + reason.trim()
        save()
        return true
    }

    @Synchronized
    internal fun dispatchPhase(run: Run, event: DispatchEvent, detail: String = "") {
        run.transition(event)
        run.dispatchError = detail
        save()
    }

    /** Repair only formatting-only failures backed by an independently checked native receipt. */
    @Synchronized fun reconcileReviewReceipts(confirmed: (Run) -> Boolean) {
        var changed = false
        for (review in runs) {
            if (review.write || review.reviewOf == 0 || review.outcome != FAILED ||
                !review.result.startsWith("独立核验需要 RETRY_SAFE 判决\n") ||
                review.evidenceRefs.keys.none { it.startsWith("tool/") }) continue
            val decision = ReviewDecision.parse(review.reviewVerdict, true)
            if (decision.retry != "RETRY_SAFE" || !confirmed(review)) continue
            review.functionalVerdict = decision.functional
            review.retryVerdict = decision.retry
            review.reviewVerdict = decision.retry
            review.outcome = REVIEW
            changed = true
        }
        if (changed) save()
    }

    @Synchronized fun exportSnapshot(): JSONObject = snapshot()

    private fun snapshot(): JSONObject {
        val list = JSONArray()
        for (run in runs) {
            list.put(
                JSONObject().put("number", run.number).put("id", run.launcherId).put("folderName", run.folderName).put("projectId", run.projectId).put("projectReview", run.projectReview)
                    .put("executorRoute", run.executorRoute?.wire)
                    .put("folder", run.folder).put("executionFolder", run.executionFolder).put("task", run.task).put("write", run.write)
                    .put("changes", run.changesProject).put("startedAt", run.startedAt).put("endedAt", run.endedAt)
                    .put("promptResources", JSONArray(run.promptResources)).put("requestedSkills", JSONArray(run.requestedSkills))
                    .put("availableSkillResources", JSONArray(run.availableSkillResources)).put("requiredTools", run.requiredTools).put("inputSnapshot", run.inputSnapshot).put("retryEvidence", run.retryEvidence).put("dispatchKey", run.dispatchKey).put("previousAttempt", run.previousAttempt).put("attemptNumber", run.attemptNumber)
                    .put("androidDeviceSerial", run.androidDeviceSerial)
                    .put("recoveryBlock", run.recoveryBlock).put("resumeOnUserRequest", run.resumeOnUserRequest).put("needsUserCheck", run.needsUserCheck).put("taskOf", run.taskOf).put("taskTitle", run.taskTitle).put("resolvedBy", run.resolvedBy)
                    .put("workflowId", run.workflowId).put("nodeId", run.nodeId).put("reviewDecision", run.reviewDecision).put("phase", run.phase).put("dispatchError", run.dispatchError)
                    .put("reviewOf", run.reviewOf).put("reviewVerdict", run.reviewVerdict).put("functionalVerdict",run.functionalVerdict).put("retryVerdict",run.retryVerdict)
                    .put("scope", JSONArray(run.scope)).put("criteria", JSONArray(run.criteria)).put("evidenceRefs", JSONObject(run.evidenceRefs))
                    .put("outputs", JSONArray(run.outputs)).put("reviewRevision", run.reviewRevision).put("relation", run.relation)
                    .put("declaredScope", JSONArray(run.declaredScope))
                    .put("blockReason", run.blockReason)
                    .put("engine", run.engine).put("card", run.card).put("fingerprint", run.fingerprint)
                    .put("evidenceItem", run.evidenceItem).put("evidenceRevision", run.evidenceRevision)
                    .put("userApprovalRevision", run.userApprovalRevision)
                    .put("submittedReport", run.submittedReport)
                    .put("deliveryRevision", run.deliveryRevision).put("deliveryReport", run.deliveryReport)
                    .put("deliveryImages", JSONArray().apply { run.deliveryImages.forEach { image ->
                        put(JSONObject().put("name", image.name).put("mediaType", image.mediaType).put("base64", image.base64))
                    } })
                    .put("outcome", run.outcome).put("result", run.result).put("diff", run.diff)
            )
        }
        val stopped = JSONArray()
        for (conflict in conflicts) {
            stopped.put(
                JSONObject().put("at", conflict.at).put("folder", conflict.folder)
                    .put("declared", conflict.declared).put("withRun", conflict.withRun)
                    .put("withTask", conflict.withTask).put("task", conflict.task)
            )
        }
        return JSONObject().put("schemaVersion", SCHEMA_VERSION).put("last", lastNumber).put("runs", list).put("conflicts", stopped)
            .put("promptArchive", JSONObject(promptArchive))
    }

    private fun save(handled: List<Int> = emptyList(), receipt: UserReviewReceipt? = null) {
        changeVersion++
        try {
            database.commit(snapshot(), evidenceWakes(), handled, receipt)
        } catch (error: Exception) {
            database.load()?.let(::restore)
            throw error
        }
        runCatching { onChange() }
    }

    private fun evidenceWakes(): List<EvidenceWake> {
        val byNumber = runs.associateBy { it.number }
        return runs.mapNotNull { proof ->
            if (proof.taskOf == 0 || proof.outcome != DONE || proof.reviewOf != 0 ||
                proof.evidenceRefs.keys.none { it.startsWith("tool/") || it.startsWith("image/") }) return@mapNotNull null
            val source = byNumber[proof.taskOf] ?: return@mapNotNull null
            if (source.outcome != REVIEW || source.reviewOf != 0 || proof.folder != source.folder ||
                proof.projectId != source.projectId || proof.number <= source.number) return@mapNotNull null
            if (proof.evidenceItem <= 0) return@mapNotNull null
            EvidenceWake(proof.number, source.number, proof.evidenceRevision, proof.evidenceItem)
        }
    }

    /** Delivery and acknowledgement share a transaction. Replaying a wake cannot close its original. */
    @Synchronized fun consumeEvidenceWakes() {
        val wakes = database.pending()
        if (wakes.isEmpty()) return
        for ((number, group) in wakes.groupBy { it.source }) {
            val source = find(number) ?: continue
            if (source.outcome != REVIEW) continue
            val supplements = mutableMapOf<String, String>()
            for (wake in group) {
                if (wake.revision != source.deliveryRevision || wake.item !in 1..source.criteria.size) continue
                val proof = find(wake.proof) ?: continue
                if (proof.outcome != DONE || proof.taskOf != number || proof.projectId != source.projectId) continue
                for ((ref, value) in proof.evidenceRefs) {
                    if (!ref.startsWith("tool/") && !ref.startsWith("image/")) continue
                    val key = ref.substringBefore('/') + "/supplement/" + proof.number + "/" + ref.substringAfter('/')
                    supplements[key] = "验收项 " + wake.item + "，来源执行单 " + proof.number + "，证据 " + ref + "\n" + value
                }
            }
            if (supplements.isEmpty()) continue
            source.evidenceRefs = source.evidenceRefs + supplements
            source.projectReview = ""
            source.deliveryRevision++
        }
        save(handled = wakes.map { it.proof })
    }

    /** Human approval releases a versioned hold and returns the work to the original reviewer. */
    @Synchronized fun submitUserReview(authority: String, commandId: String, runNumber: Int,
                                       deliveryRevision: Long, approve: Boolean): String {
        val store = database
        if (authority != store.authority) return "wrong_host"
        require(commandId.length in 1..128 && commandId.isNotBlank()) { "Invalid command ID" }
        val request = listOf(authority, runNumber, deliveryRevision, approve).joinToString("|")
        store.receipt(commandId)?.let { return if (it.request == request) it.result else "id_reused" }
        val run = find(runNumber)
        val result = when {
            run == null -> "unknown_run"
            run.deliveryRevision != deliveryRevision -> "conflict"
            run.reviewOf != 0 || run.outcome != REVIEW || !run.needsUserCheck -> "not_waiting"
            approve && ReviewDelivery(ReviewTarget(run.number.toString(), "human/${run.number}",
                run.deliveryRevision, run.criteria)).blockingIssue() != null -> "incomplete_handoff"
            else -> {
                run.needsUserCheck = false
                run.deliveryRevision++
                run.projectReview = ""
                run.userApprovalRevision = if (approve) deliveryRevision else -1
                if (!approve) {
                    run.outcome = FAILED
                    run.reviewDecision = "用户要求返工"
                    run.result += "\n\n【用户判决】要求返工"
                }
                "accepted"
            }
        }
        save(receipt = UserReviewReceipt(commandId, request, result))
        return result
    }

    companion object {
        const val REVIEW = "待验收"
        const val DONE = "完成"
        const val FAILED = "失败"
        const val LOST = "中断"
        const val STOPPED = "已停止"
        const val TIMED_OUT = "超时"
        const val EMPTY = "没有拿到内容"

        private val terminalOutcomes = setOf(REVIEW, DONE, FAILED, LOST, STOPPED, TIMED_OUT, EMPTY)
        private const val KEPT = 30
        private const val SCHEMA_VERSION = 1
        private const val CONFLICTS_KEPT = 50
        private const val TITLE_CHARS = 40
    }
}

private data class ReviewEvidence(val item: Int, val ref: String, val review: IndependentReview?) {
    data class IndependentReview(val number: Int, val ref: String)

    companion object {
        fun decode(raw: String): List<ReviewEvidence> {
            val rows = runCatching { JSONArray(raw) }.getOrElse {
                throw IllegalArgumentException("evidence 须为逐项验收的 JSON 数组")
            }
            return List(rows.length()) { index ->
                val row = requireNotNull(rows.optJSONObject(index)) { "验收项须为对象" }
                val item = positiveInt(row, "item")
                val ref = text(row, "ref")
                require(row.opt("verdict") == "PASS") { "每项须有 PASS 判定和核验理由" }
                text(row, "reason")
                val review = if (row.has("reviewer") || row.has("verifyRef"))
                    IndependentReview(positiveInt(row, "reviewer"), text(row, "verifyRef"))
                else null
                val fields = setOf("item", "ref", "verdict", "reason") +
                    if (review == null) emptySet() else setOf("reviewer", "verifyRef")
                require(row.keys().asSequence().toSet() == fields) { "验收证据包含未知字段" }
                ReviewEvidence(item, ref, review)
            }
        }

        private fun positiveInt(row: JSONObject, key: String): Int =
            requireNotNull((row.opt(key) as? Int)?.takeIf { it > 0 }) { "验收证据字段 $key 须为正整数" }

        private fun text(row: JSONObject, key: String): String =
            requireNotNull((row.opt(key) as? String)?.takeIf { it.isNotBlank() }) { "验收证据字段 $key 须为非空字符串" }
    }
}
