package com.mindtravel.reduction.plugin.harness.legacy.core

import com.mindtravel.reduction.runtime.api.tasks.WorkflowEvent
import com.mindtravel.reduction.runtime.api.tasks.WorkflowState
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.runtime.api.io.installFrom
import java.io.File

/**
 * A plan of staff work: the nodes, what each waits for, and the evidence that its
 * acceptance passed. A node is handed out only when everything it waits for has been
 * accepted; nodes that wait for nothing can be handed out side by side. The same node is
 * never handed out twice, a failed node can be retried on its own, and a node that changed
 * waits for all of its dependencies again, so that no cycle can be built.
 *
 * The whole plan is kept in a file when one is given, so it survives a restart.
 */
class AgentWorkflow(
    private val file: File? = null,
    private val now: () -> Long = System::currentTimeMillis
) {

    class Node(
        val id: String,
        val title: String,
        val task: String,
        /** The nodes whose acceptance must come first. */
        val dependsOn: List<String>,
        status: String = PENDING,
        /** The run doing this node, when one has been handed out. */
        var runNumber: Int = 0,
        var attempts: Int = 0,
        /** What the run that finished last handed back. */
        var result: String = "",
        /** The acceptance evidence, word for word. */
        var evidence: String = "",
        var error: String = "",
        var updatedAt: Long = 0,
        val kind: String = "work"
    ) {
        private var lifecycle = WorkflowState.decode(status)
        val status: String get() = lifecycle.wire
        internal fun transition(event: WorkflowEvent) { lifecycle = event.apply(lifecycle) }
        fun settled(): Boolean = status == DONE
    }

    class Plan(
        val id: String,
        var title: String,
        val nodes: LinkedHashMap<String, Node> = LinkedHashMap(),
        var createdAt: Long = 0,
        var updatedAt: Long = 0,
        val displayPlan: String = ""
    ) {
        fun active(): Boolean = nodes.values.any { !it.settled() }
        fun done(): Int = nodes.values.count { it.status == DONE }
    }

    /** An answer that either did something or explains, in the words the assistant reads, why not. */
    class Answer(val ok: Boolean, val message: String, val unlocked: List<String> = emptyList())

    private val plans = LinkedHashMap<String, Plan>()

    /** Told after every change, so that what is shown of the plans can follow. */
    @Volatile
    var onChange: () -> Unit = {}
    @Volatile var changeVersion: Long = 0
        private set

    init {
        load()
    }

    // ── defining ────────────────────────────────────────────────────────────

    /**
     * Creates [id] from [nodesJson], a JSON array of objects:
     * `[{"id":"a","title":"…","task":"…","deps":["b"]}]`. With [replace], an existing plan of
     * the same id is redrawn; a node whose task and dependencies did not change keeps the state
     * it had, so redrawing the card does not hand anything out again. Nothing is accepted as a
     * side effect of redrawing.
     */
    @Synchronized
    fun define(id: String, title: String, nodesJson: String, replace: Boolean = false): Answer {
        val planId = cleanId(id).ifEmpty { MAIN }
        val parsed = try {
            parseNodes(nodesJson)
        } catch (e: IllegalArgumentException) {
            return Answer(false, "工作流没有建立：${e.message}")
        }
        if (parsed.isEmpty()) return Answer(false, "工作流没有建立：nodes 是空的")

        val duplicate = parsed.groupBy { it.id }.filterValues { it.size > 1 }.keys
        if (duplicate.isNotEmpty()) return Answer(false, "工作流没有建立：节点编号重复：${duplicate.joinToString("、")}")
        val ids = parsed.map { it.id }.toSet()
        val missing = parsed.flatMap { node -> node.dependsOn.filter { it !in ids } }.distinct()
        if (missing.isNotEmpty()) return Answer(false, "工作流没有建立：依赖的节点不存在：${missing.joinToString("、")}")
        val cycle = cycleOf(parsed)
        if (cycle.isNotEmpty()) return Answer(false, "工作流没有建立：依赖成环：${cycle.joinToString(" → ")}")

        val existing = plans[planId]
        if (existing != null && !replace) {
            return Answer(false, "工作流“${existing.title}”已经存在；要整体重画请加 replace=true，节点状态会按同一编号保留")
        }
        if (existing != null && existing.nodes.values.any { it.status == RUNNING }) {
            return Answer(false, "工作流没有重画：有节点正在运行（${existing.nodes.values.filter { it.status == RUNNING }.joinToString("、") { it.id }}）")
        }

        val plan = Plan(planId, title.trim().ifEmpty { planId })
        for (node in parsed) {
            val old = existing?.nodes?.get(node.id)
            val keep = old != null && old.kind == node.kind && old.task == node.task && old.dependsOn.toSet() == node.dependsOn.toSet() && old.status != RUNNING
            plan.nodes[node.id] = Node(
                id = node.id,
                title = node.title,
                task = node.task,
                kind = node.kind,
                dependsOn = node.dependsOn,
                status = if (keep) old!!.status else PENDING,
                runNumber = if (keep) old!!.runNumber else 0,
                attempts = if (keep) old!!.attempts else 0,
                result = if (keep) old!!.result else "",
                evidence = if (keep) old!!.evidence else "",
                error = if (keep) old!!.error else "",
                updatedAt = if (keep) old!!.updatedAt else now()
            )
        }
        plan.createdAt = existing?.createdAt ?: now()
        plan.updatedAt = now()
        refresh(plan)
        plans[planId] = plan
        save()
        val ready = plan.nodes.values.filter { it.status == READY }.map { it.id }
        return Answer(
            true,
            "工作流“${plan.title}”已建立，共 ${plan.nodes.size} 个节点。" +
                if (ready.isEmpty()) "现在没有可派发的节点。" else "现在可并行派发：${ready.joinToString("、")}。"
        )
    }

    private class Spec(val id: String, val title: String, val task: String, val dependsOn: List<String>, val kind: String)

    private fun parseNodes(raw: String): List<Spec> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val array = try {
            JSONArray(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("nodes 要写成 JSON 数组，形如 [{\"id\":\"a\",\"title\":\"…\",\"task\":\"…\",\"deps\":[]}]")
        }
        val list = ArrayList<Spec>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)
                ?: throw IllegalArgumentException("第 ${i + 1} 个节点不是 JSON 对象")
            require(item.keys().asSequence().all { it in setOf("id", "title", "task", "deps", "kind") }) {
                "节点包含未知字段"
            }
            fun text(key: String): String = requireNotNull(item.opt(key) as? String) { "节点 $key 须为字符串" }
            val id = text("id")
            require(id.isNotEmpty() && cleanId(id) == id) { "节点缺少合法的 id" }
            val deps = if (item.has("deps")) {
                val rawDeps = requireNotNull(item.optJSONArray("deps")) { "节点 deps 须为编号数组" }
                List(rawDeps.length()) { index ->
                    val dep = requireNotNull(rawDeps.opt(index) as? String) { "依赖编号须为字符串" }
                    require(dep.isNotEmpty() && cleanId(dep) == dep) { "依赖编号不合法" }
                    dep
                }.also { require(it.distinct().size == it.size) { "依赖编号重复" } }
            } else emptyList()
            val kind = if (item.has("kind")) text("kind") else if (id == "review") "review" else "work"
            require(kind in setOf("work", "review")) { "工作流节点类型仅接受 work 或 review" }
            val task = text("task").trim()
            require(task.isNotEmpty()) { "节点 task 不能为空" }
            list += Spec(
                id = id,
                title = if (item.has("title")) text("title").trim().ifEmpty { id } else id,
                task = task,
                dependsOn = deps, kind = kind
            )
        }
        return list
    }

    /**
     * The nodes taking part in a cycle, in the order they close it, or an empty list. A
     * depth-first walk is enough: each node is entered once, and an edge back to a node
     * still on the path is the cycle.
     */
    private fun cycleOf(nodes: List<Spec>): List<String> {
        val graph = nodes.associate { it.id to it.dependsOn }
        val state = HashMap<String, Int>() // 0 unseen, 1 on the path, 2 done
        val path = ArrayList<String>()
        fun visit(id: String): List<String>? {
            when (state[id]) {
                1 -> {
                    val at = path.indexOf(id).coerceAtLeast(0)
                    return path.subList(at, path.size).toList() + id
                }
                2 -> return null
            }
            state[id] = 1
            path += id
            for (dep in graph[id].orEmpty()) {
                val found = visit(dep)
                if (found != null) return found
            }
            path.removeAt(path.size - 1)
            state[id] = 2
            return null
        }
        for (node in nodes) {
            visit(node.id)?.let { return it }
        }
        return emptyList()
    }

    // ── reading ─────────────────────────────────────────────────────────────

    @Synchronized
    fun ownsRun(number: Int): Boolean = plans.values.any { plan -> plan.nodes.values.any { it.runNumber == number } }

    @Synchronized
    fun plan(id: String): Plan? = plans[cleanId(id).ifEmpty { MAIN }]

    @Synchronized
    fun plans(): List<Plan> = plans.values.toList()

    /** Retain the exact missing inputs across restarts; only a complete replacement handoff releases the node. */
    @Synchronized
    fun reviewHandoff(id: String, nodeId: String, missing: String?) {
        val plan = plan(id) ?: return
        val node = plan.nodes[nodeId] ?: return
        if (node.status !in setOf(READY, WorkflowState.Handoff.wire)) return
        if (missing == null && node.status != WorkflowState.Handoff.wire) return
        if (missing != null && node.status == WorkflowState.Handoff.wire && node.error == missing) return
        node.transition(if (missing == null) WorkflowEvent.HandoffCompleted else WorkflowEvent.HandoffMissing)
        node.error = missing.orEmpty()
        node.updatedAt = now()
        plan.updatedAt = node.updatedAt
        refresh(plan)
        save()
    }

    /** Apply only to the same claim: a delayed observation must never release a newer run. */
    @Synchronized
    fun dispatchAvailability(id: String, nodeId: String, attempt: Int, reason: String?, keepClaim: Boolean = false) {
        val plan = plan(id) ?: return
        val node = plan.nodes[nodeId] ?: return
        if (node.runNumber != attempt || node.status !in setOf(READY, WAIT_ENV, RUNNING, FAILED)) return
        if (reason != null && node.status == WAIT_ENV && node.error == reason && node.result.isEmpty()) return
        node.result = ""
        node.error = reason.orEmpty()
        node.runNumber = if (reason != null && keepClaim) attempt else 0
        if (reason == null) {
            node.transition(WorkflowEvent.UnsentReleased)
            refresh(plan)
        } else node.transition(WorkflowEvent.EnvironmentUnavailable)
        node.updatedAt = now()
        plan.updatedAt = node.updatedAt
        save()
    }

    /** The nodes that may be handed out now, after taking in whatever acceptance happened elsewhere. */
    @Synchronized
    fun ready(id: String): List<Node> {
        val plan = plan(id) ?: return emptyList()
        refresh(plan)
        return plan.nodes.values.filter { it.status == READY }
    }

    /**
     * What a plan has come to, in the words the assistant reports: every node with its state,
     * what it waits for, and, where there is one, the evidence of acceptance.
     */
    @Synchronized
    fun report(id: String): String {
        val plan = plan(id) ?: return "没有工作流“${cleanId(id).ifEmpty { MAIN }}”。"
        refresh(plan)
        return buildString {
            appendLine("【工作流】${plan.title}（${plan.id}）· ${plan.done()}/${plan.nodes.size} 已验收")
            for (node in plan.nodes.values) {
                appendLine()
                append("· ${node.id}「${node.title}」· ${node.status}")
                if (node.runNumber > 0) append(" · 任务 ${node.runNumber}")
                if (node.attempts > 1) append(" · 第 ${node.attempts} 次")
                appendLine()
                if (node.dependsOn.isNotEmpty()) appendLine("  等待：${node.dependsOn.joinToString("、")}")
                if (node.error.isNotBlank()) appendLine("  原因：${node.error.lineSequence().firstOrNull().orEmpty()}")
                if (node.evidence.isNotBlank()) appendLine("  验收证据：${node.evidence.lineSequence().firstOrNull().orEmpty()}")
            }
        }.trim()
    }

    // ── handing out ─────────────────────────────────────────────────────────

    /**
     * Marks [nodeId] as being worked on, with [runNumber] or, until the run exists, 0.
     * Refused when the node is already running, waiting for acceptance, accepted, or still
     * waiting for a dependency: that is what keeps the same node from being handed out twice.
     */
    @Synchronized
    fun start(id: String, nodeId: String, runNumber: Int = 0): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流“${cleanId(id).ifEmpty { MAIN }}”")
        refresh(plan)
        val node = plan.nodes[cleanId(nodeId)]
            ?: return Answer(false, "工作流里没有节点“$nodeId”。现有节点：${plan.nodes.keys.joinToString("、")}")
        if (runNumber > 0 && plan.nodes.values.any { it !== node && it.status == RUNNING && it.runNumber == runNumber }) {
            return Answer(false, "任务 $runNumber 已经绑定在工作流节点上，不能重复派工")
        }
        when (node.status) {
            RUNNING -> return Answer(false, "节点“${node.id}”正在运行（任务 ${node.runNumber}），不能重复派工")
            REVIEW -> return Answer(false, "节点“${node.id}”已经做完，等待验收（任务 ${node.runNumber}），不能重复派工")
            DONE -> return Answer(false, "节点“${node.id}”已经验收，不能重复派工")
            FAILED -> return Answer(false, "节点“${node.id}”失败了；要局部重试请用 action=retry")
        }
        val waiting = node.dependsOn.filter { plan.nodes[it]?.status != DONE }
        if (waiting.isNotEmpty()) return Answer(false, "节点“${node.id}”还不能派发：上游未通过验收：${waiting.joinToString("、")}")
        if (node.status != READY) return Answer(false, "节点“${node.id}”还不能派发：状态是 ${node.status}")
        node.transition(WorkflowEvent.Dispatch)
        node.runNumber = runNumber
        node.attempts += 1
        node.error = ""
        node.result = ""
        node.updatedAt = now()
        plan.updatedAt = now()
        save()
        return Answer(true, "节点“${node.id}”已交给任务 ${runNumber.coerceAtLeast(0)}")
    }

    /** Binds the run that has just been started to its node, which was claimed before the run existed. */
    @Synchronized
    fun attachRun(id: String, nodeId: String, runNumber: Int): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流")
        val node = plan.nodes[cleanId(nodeId)] ?: return Answer(false, "没有节点“$nodeId”")
        if (node.status != RUNNING) return Answer(false, "节点“${node.id}”不在运行，任务 $runNumber 未绑定")
        node.runNumber = runNumber
        node.updatedAt = now()
        save()
        return Answer(true, "节点“${node.id}”绑定任务 $runNumber")
    }

    /**
     * Records how the run doing [nodeId] ended. A run that succeeded waits for acceptance; it
     * does not unlock anything by itself. A run that failed can be retried on its own.
     */
    @Synchronized
    fun finish(id: String, nodeId: String, runNumber: Int, success: Boolean, result: String): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流")
        val node = plan.nodes[cleanId(nodeId)] ?: return Answer(false, "没有节点“$nodeId”")
        if (node.status != RUNNING) return Answer(false, "节点“${node.id}”不在运行，忽略这次结束")
        if (runNumber > 0 && node.runNumber > 0 && node.runNumber != runNumber) {
            return Answer(false, "节点“${node.id}”属于任务 ${node.runNumber}，不是任务 $runNumber")
        }
        if (runNumber > 0) node.runNumber = runNumber
        if (success) {
            node.transition(WorkflowEvent.Delivered)
            node.result = result.trim()
        } else {
            node.transition(WorkflowEvent.ExecutionFailed)
            node.result = result.trim()
            node.error = result.trim().ifBlank { "任务失败" }
        }
        node.updatedAt = now()
        plan.updatedAt = now()
        save()
        return Answer(true, if (success) "节点“${node.id}”等待验收" else "节点“${node.id}”失败，可局部重试")
    }

    /** Finds the node a run number belongs to and records its end. Null when no plan holds that run. */
    @Synchronized
    fun finishByRun(runNumber: Int, success: Boolean, result: String): Answer? {
        for (plan in plans.values) {
            val node = plan.nodes.values.firstOrNull { it.status == RUNNING && it.runNumber == runNumber } ?: continue
            return finish(plan.id, node.id, runNumber, success, result)
        }
        return null
    }

    // ── acceptance and retry ────────────────────────────────────────────────

    /**
     * Accepts a finished node on the strength of [evidence]: the actual diff, the command
     * output, the link — not a summary. Only now do the nodes waiting for it become ready.
     */
    @Synchronized
    fun accept(id: String, nodeId: String, evidence: String): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流“${cleanId(id).ifEmpty { MAIN }}”")
        val node = plan.nodes[cleanId(nodeId)]
            ?: return Answer(false, "工作流里没有节点“$nodeId”")
        if (node.status == DONE) return Answer(false, "节点“${node.id}”已经验收过了")
        if (node.status != REVIEW) return Answer(false, "节点“${node.id}”还不能验收：状态是 ${node.status}")
        val proof = evidence.trim()
        if (proof.isEmpty()) return Answer(false, "验收要附证据：实际 diff、命令输出或链接，原文照录")
        node.transition(WorkflowEvent.Approve)
        node.evidence = proof
        node.error = ""
        node.updatedAt = now()
        plan.updatedAt = now()
        refresh(plan)
        save()
        val unlocked = plan.nodes.values.filter { it.status == READY && it.dependsOn.contains(node.id) }.map { it.id }
        return Answer(
            true,
            "节点“${node.id}”已验收。" + if (unlocked.isEmpty()) "没有新的下游节点可派发。" else "解锁：${unlocked.joinToString("、")}。",
            unlocked
        )
    }

    /** Turns a finished node down, with the reason; it can then be retried on its own. */
    @Synchronized
    fun reject(id: String, nodeId: String, reason: String): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流")
        val node = plan.nodes[cleanId(nodeId)] ?: return Answer(false, "没有节点“$nodeId”")
        if (node.status != REVIEW) return Answer(false, "节点“${node.id}”不在等待验收：状态是 ${node.status}")
        node.transition(WorkflowEvent.Reject)
        node.error = reason.trim().ifBlank { "验收未通过" }
        node.updatedAt = now()
        plan.updatedAt = now()
        save()
        return Answer(true, "节点“${node.id}”验收未通过，可局部重试")
    }

    /**
     * Puts a failed node back in line, alone: its dependencies are not touched and its
     * downstream stays blocked until it is accepted.
     */
    @Synchronized
    fun retry(id: String, nodeId: String): Answer {
        val plan = plan(id) ?: return Answer(false, "没有工作流")
        val node = plan.nodes[cleanId(nodeId)] ?: return Answer(false, "没有节点“$nodeId”")
        if (node.status != FAILED) return Answer(false, "节点“${node.id}”不是失败状态，不能重试：${node.status}")
        node.transition(WorkflowEvent.Retry)
        node.runNumber = 0
        node.result = ""
        node.error = ""
        node.updatedAt = now()
        refresh(plan)
        plan.updatedAt = now()
        save()
        return if (node.status == READY) {
            Answer(true, "节点“${node.id}”可以重试派发（第 ${node.attempts + 1} 次）")
        } else {
            Answer(false, "节点“${node.id}”已复位，但上游还没验收：${node.dependsOn.filter { plan.nodes[it]?.status != DONE }.joinToString("、")}")
        }
    }

    // ── keeping ─────────────────────────────────────────────────────────────

    /** Recomputes what waits and what may go, without touching a running or finished node. */
    private fun refresh(plan: Plan) {
        var changed = true
        while (changed) {
            changed = false
            for (node in plan.nodes.values) {
                if (node.status == PENDING || node.status == READY) {
                    val all = node.dependsOn.all { plan.nodes[it]?.status == DONE }
                    val next = if (all) READY else PENDING
                    if (node.status != next) {
                        node.transition(if (all) WorkflowEvent.DependenciesMet else WorkflowEvent.DependenciesPending)
                        node.updatedAt = now()
                        changed = true
                    }
                }
            }
        }
    }

    private fun load() {
        val target = file ?: return
        runCatching {
            if (!target.exists()) return
            val root = JSONObject(target.readText())
            val saved = root.optJSONObject("plans") ?: JSONObject()
            for (key in saved.keys()) {
                val item = saved.optJSONObject(key) ?: continue
                val plan = Plan(
                    id = key,
                    title = item.optString("title").ifBlank { key },
                    displayPlan = item.optString("displayPlan"),
                    createdAt = item.optLong("createdAt", now()),
                    updatedAt = item.optLong("updatedAt", now())
                )
                val nodes = item.optJSONArray("nodes") ?: JSONArray()
                for (i in 0 until nodes.length()) {
                    val n = nodes.optJSONObject(i) ?: continue
                    val id = n.optString("id")
                    if (id.isBlank()) continue
                    val deps = n.optJSONArray("deps") ?: JSONArray()
                    plan.nodes[id] = Node(
                        id = id,
                        title = n.optString("title").ifBlank { id },
                        task = n.optString("task"),
                        kind = n.optString("kind", if (id == "review") "review" else "work"),
                        dependsOn = (0 until deps.length()).map { deps.optString(it) }.filter(String::isNotBlank),
                        status = n.optString("status").ifBlank { PENDING },
                        runNumber = n.optInt("runNumber"),
                        attempts = n.optInt("attempts"),
                        result = n.optString("result"),
                        evidence = n.optString("evidence"),
                        error = n.optString("error"),
                        updatedAt = n.optLong("updatedAt", now())
                    )
                }
                refresh(plan)
                plans[key] = plan
            }
        }
    }

    private fun save() {
        changeVersion++
        val target = file
        if (target != null) {
            target.parentFile?.mkdirs()
            val plansJson = JSONObject()
            for (plan in plans.values) {
                val nodes = JSONArray()
                for (node in plan.nodes.values) {
                    nodes.put(
                        JSONObject()
                            .put("id", node.id).put("title", node.title).put("task", node.task)
                            .put("kind", node.kind)
                            .put("deps", JSONArray(node.dependsOn)).put("status", node.status)
                            .put("runNumber", node.runNumber).put("attempts", node.attempts)
                            .put("result", node.result).put("evidence", node.evidence)
                            .put("error", node.error).put("updatedAt", node.updatedAt)
                    )
                }
                plansJson.put(
                    plan.id,
                    JSONObject().put("displayPlan", plan.displayPlan).put("title", plan.title).put("createdAt", plan.createdAt)
                        .put("updatedAt", plan.updatedAt).put("nodes", nodes)
                )
            }
            val tmp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(tmp).use { stream ->
                stream.write(JSONObject().put("plans", plansJson).toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            target.installFrom(tmp)
        }
        runCatching { onChange() }
    }

    /** The plan as the screen reads it: nodes, what waits for what, and the state each is in. */
    @Synchronized
    fun json(): JSONArray {
        val out = JSONArray()
        for (plan in plans.values) {
            refresh(plan)
            val nodes = JSONArray()
            for (node in plan.nodes.values) {
                nodes.put(
                    JSONObject().put("id", node.id).put("title", node.title)
                        .put("status", node.status).put("deps", JSONArray(node.dependsOn)).put("task", clip(node.task, 180))
                        .put("runNumber", node.runNumber).put("attempts", node.attempts)
                        .put("result", clip(node.result, 1200)).put("evidence", clip(node.evidence, 600))
                        .put("error", clip(node.error, 400)).put("updatedAt", node.updatedAt)
                )
            }
            out.put(
                JSONObject().put("id", plan.id).put("displayPlan", plan.displayPlan).put("title", plan.title)
                    .put("done", plan.done()).put("total", plan.nodes.size).put("nodes", nodes)
            )
        }
        return out
    }

    private fun clip(text: String, limit: Int): String {
        val value = text.trim()
        return if (value.length <= limit) value else value.take(limit) + "…"
    }

    companion object {
        const val MAIN = "main"

        /** 待开始: still waiting for an accepted dependency. */
        val PENDING = WorkflowState.Pending.wire

        /** 可派发: everything it waits for is accepted; it may go now. */
        val WAIT_ENV = WorkflowState.Environment.wire
        val READY = WorkflowState.Ready.wire

        /** 进行中: a staff member is doing it. */
        val RUNNING = WorkflowState.Running.wire

        /** 待验收: the staff finished; acceptance evidence is still missing. */
        val REVIEW = WorkflowState.Review.wire

        /** 已验收: the evidence was accepted; downstream may go. */
        val DONE = WorkflowState.Accepted.wire

        /** 失败: it can be retried on its own. */
        val FAILED = WorkflowState.Failed.wire

        private val ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$")

        fun cleanId(raw: String?): String = raw.orEmpty().trim().let { if (ID.matches(it)) it else "" }

    }
}
