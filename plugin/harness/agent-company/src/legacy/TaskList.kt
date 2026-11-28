package com.mindtravel.reduction.feature.chat.model.tools

import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.harness.BacklogState
import com.mindtravel.reduction.harness.TaskRelation
import com.mindtravel.reduction.harness.taskRelation

/** Groups the evidence for a user task. It never changes a run's outcome or execution permissions. */
class TaskList(private val runs: List<AgentRuns.Run>, sourcePlans: JSONArray) {
    val plans = JSONArray()
    private val aliases = mutableMapOf<String, String>()
    private val byNumber = runs.associateBy { it.number }
    private val byAttempt = mutableMapOf<Int, Task>()
    private val byNode = mutableMapOf<Pair<String, String>, Task>()
    private val nodes = mutableMapOf<Pair<String, String>, JSONObject>()
    private val boundNumbers = mutableMapOf<Int, Pair<String, String>>()
    private val relations = mutableMapOf<Int, TaskRelation>()

    init {
        val recordsById = (0 until sourcePlans.length()).map(sourcePlans::getJSONObject).associateBy { it.getString("id") }
        for ((id, plan) in recordsById) {
            val target = plan.optString("displayPlan")
            // Aliases are explicit, and only apply while a canonical plan exists.
            if (target != id && recordsById[target]?.optString("displayPlan") == "") aliases[id] = target
            else plans.put(plan)
        }
        for ((id, plan) in recordsById) {
            val records = plan.getJSONArray("nodes")
            for (j in 0 until records.length()) {
                val node = records.getJSONObject(j)
                val key = (aliases[id] ?: id) to node.getString("id")
                if (id !in aliases) nodes[key] = node
                val number = node.optInt("runNumber")
                if (number > 0) boundNumbers[number] = key
            }
        }
        // Parent numbers are allocated before retries and reviews. A node's identity takes
        // precedence over old ledgers that reuse a previousAttempt across different nodes.
        for (run in runs.sortedBy { it.number }) {
            val key = boundNumbers[run.number] ?: run.nodeId.takeIf { it.isNotBlank() }?.let { (aliases[run.workflowId] ?: run.workflowId) to it }
            val source = byNumber[run.taskOf]
            val evidence = run.evidenceItem > 0 || source?.evidenceRefs?.keys?.any {
                it.startsWith("tool/supplement/${run.number}/") || it.startsWith("image/supplement/${run.number}/")
            } == true
            val relation = taskRelation(run.previousAttempt, run.reviewOf, run.taskOf, run.relation, evidence)
            relations[run.number] = relation
            val parent = when (relation) {
                TaskRelation.IndependentReview -> byAttempt[run.reviewOf]
                TaskRelation.Evidence, TaskRelation.Replacement -> byAttempt[run.taskOf]
                TaskRelation.Retry -> byAttempt[run.previousAttempt]
                else -> null
            }
            val task = if (key == null) parent ?: Task(run)
                else byNode.getOrPut(key) { parent?.takeIf { it.nodeKey == null || it.nodeKey == key } ?: Task(run) }
            if (key != null) task.nodeKey = key
            task.attempts.add(run)
            byAttempt[run.number] = task
        }
        for ((key, task) in byNode) nodes[key]?.apply {
            put("taskNumber", task.root.number)
            put("attemptCount", task.historySize)
            byNumber[optInt("runNumber")]?.let { put("label", task.label(it)) }
        }
    }

    inner class Task(val root: AgentRuns.Run) {
        val attempts = mutableListOf<AgentRuns.Run>()
        var nodeKey: Pair<String, String>? = null
        val bound get() = nodeKey in nodes
        private fun receipt(run: AgentRuns.Run) = byNumber[run.resolvedBy]?.takeIf {
            it.number > run.number && it.outcome == AgentRuns.DONE
        }

        // A successful execution settles the task even if a later retry or review fails.
        val current by lazy {
            val work = attempts.filter { it.reviewOf == 0 && relations[it.number] != TaskRelation.Evidence }
            byNumber[nodes[nodeKey]?.optInt("runNumber")] ?:
                work.lastOrNull { it.outcome == AgentRuns.DONE || (!it.needsUserCheck && receipt(it) != null) }
                ?: work.lastOrNull { !it.finished } ?: work.lastOrNull() ?: attempts.last()
        }
        private val reviews by lazy { attempts.filter { it.reviewOf == current.number } }
        val confirmation by lazy { receipt(current) }
        val status: String get() = when {
            !current.finished -> "进行中"
            current.recoveryBlock.isNotBlank() && confirmation == null -> "等待恢复条件"
            confirmation != null && current.needsUserCheck -> AgentRuns.REVIEW
            confirmation != null || current.outcome == AgentRuns.DONE -> AgentRuns.DONE
            reviews.any { !it.finished } -> "进行中"
            current.outcome == AgentRuns.REVIEW && reviews.lastOrNull()?.reviewVerdict == "FAIL" &&
                current.evidenceRefs.keys.none { "/supplement/" in it } -> AgentRuns.FAILED
            else -> current.outcome
        }
        val live get() = status == "进行中"
        val updated get() = maxOf(attempts.last().number, confirmation?.number ?: 0)
        val kind get() = AgentActivity.kind(root)
        val title get() = root.taskTitle.ifBlank { root.title }
        val result get() = (confirmation ?: current).result
        val startedAt get() = if (live) attempts.lastOrNull { !it.finished }?.startedAt ?: current.startedAt else root.startedAt

        fun label(run: AgentRuns.Run): String {
            var first = run
            var retries = 0
            while (true) {
                val previous = byNumber[first.previousAttempt] ?: break
                if (previous.number >= first.number || previous.reviewOf != first.reviewOf ||
                    byAttempt[previous.number] !== byAttempt[first.number]) break
                first = previous
                retries++
            }
            return "${first.number}-$retries"
        }

        private fun coveredRetry(run: AgentRuns.Run): Boolean {
            if (run.outcome != AgentRuns.FAILED || run.fingerprint.isEmpty()) return false
            val parent = byNumber[run.previousAttempt] ?: return false
            val proof = receipt(parent) ?: return false
            return byAttempt[parent.number] === this && parent.fingerprint == run.fingerprint &&
                parent.projectId == run.projectId && parent.folder == run.folder &&
                parent.workflowId == run.workflowId && parent.nodeId == run.nodeId &&
                parent.criteria == run.criteria && proof.number > run.number &&
                run.endedAt > 0 && proof.endedAt >= run.endedAt
        }

        fun unresolved() = attempts.filter { run ->
            run.reviewOf == 0 && relations[run.number] != TaskRelation.Evidence && run.finished && run.outcome != AgentRuns.DONE &&
                (run.needsUserCheck || (receipt(run) == null && !coveredRetry(run)))
        }

        fun addHistory(to: JSONObject) {
            if (attempts.size > 1 || confirmation != null) {
                val history = JSONArray()
                for (attempt in attempts) history.put(historyItem(attempt, if (attempt.reviewOf == 0) "执行" else "复核"))
                externalConfirmation?.let { history.put(historyItem(it, "交付核实")) }
                to.put("history", history)
            }
        }

        private val externalConfirmation by lazy { confirmation?.takeIf { confirmed -> attempts.none { it.number == confirmed.number } } }
        val historyNumbers get() = attempts.map { it.number } + listOfNotNull(externalConfirmation?.number)
        val historySize get() = attempts.size + if (externalConfirmation == null) 0 else 1
    }

    private fun historyItem(run: AgentRuns.Run, role: String) = JSONObject()
        .put("label", byAttempt.getValue(run.number).label(run))
        .put("number", run.number).put("role", role).put("status", run.outcome.ifBlank { "进行中" })
        .put("result", run.result.take(400)).put("dispatchError", run.dispatchError.take(400))

    fun rows(): List<Task> =
        runs.map { byAttempt.getValue(it.number) }.distinctBy { it.root.number }

    fun forAttempt(number: Int) = byAttempt[number]
    fun forNode(plan: String, node: String) = byNode[plan to node]

    /** Every accountable delivery appears once. Imported links with unknown meaning stay visible for attribution. */
    fun backlog(): JSONObject {
        val groups = BacklogState.entries.associateWith { JSONArray() }
        val unclassified = JSONArray()
        fun state(status: String, dispatch: String = ""): BacklogState = when (status) {
            AgentRuns.DONE, AgentWorkflow.DONE -> BacklogState.Accepted
            AgentRuns.STOPPED -> BacklogState.Cancelled
            AgentRuns.REVIEW -> BacklogState.AwaitingReview
            AgentWorkflow.RUNNING -> BacklogState.Running
            AgentWorkflow.READY -> BacklogState.Pending
            AgentWorkflow.PENDING -> BacklogState.Blocked
            AgentRuns.FAILED -> if (dispatch == "not_sent") BacklogState.Blocked else BacklogState.NeedsRework
            else -> BacklogState.Blocked
        }
        for (task in rows()) {
            val node = nodes[task.nodeKey]
            val status = node?.getString("status") ?: task.status
            val group = state(status, task.current.phase)
            groups.getValue(group).put(ActivityTarget.Task(task.root.number).toJson())
            if (relations[task.root.number] == TaskRelation.Unclassified) unclassified.put(task.root.number)
        }
        for ((key, node) in nodes) if (key !in byNode) {
            groups.getValue(state(node.getString("status"))).put(ActivityTarget.Node(key.first, key.second).toJson())
        }
        val counts = JSONObject()
        val ids = JSONObject()
        for ((state, members) in groups) {
            counts.put(state.label, members.length())
            if (state !in setOf(BacklogState.Accepted, BacklogState.Cancelled)) ids.put(state.label, members)
        }
        return JSONObject().put("counts", counts).put("open", ids)
            .put("attempts", runs.size).put("unclassifiedLegacyParents", unclassified)
    }
}
