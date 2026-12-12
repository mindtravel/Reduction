package com.mindtravel.reduction.plugin.harness.legacy.host.staff

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess
import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts


import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.runtime.api.card.fullCardPath
import com.mindtravel.reduction.runtime.api.card.cardLifecycleActions
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardPlan
import com.mindtravel.reduction.runtime.loading.tool.proof
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAuthorization

import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.mindtravel.reduction.runtime.api.CanonicalJson

internal fun ToolReceipt.json() = JSONObject().put("kind",kind).put("ref",ref).put("revision",revision)
    .putOpt("title",cardTitle)
    .apply { cardAction?.let { put("operation",it.record.proof(it.sourcePath)) } }

internal object StaffDeliveries {
    private val noOriginalRequirements = OriginalDeliveryContract.fromJson(JSONObject().put("version",1).put("requirements",JSONArray()))

    fun requirements(node: JSONObject): JSONArray {
        val rows = node.getJSONArray("deliverables").objects()
        require(rows.size in 1..32 && rows.count { it.optString("kind") == "text" } <= 1) { "每个节点需列出交付项，分别命名" }
        val assigned = rows.filter { it.has("id") }.map { it.getString("id") }.toMutableSet()
        var sequence = 1
        for (row in rows.filterNot { it.has("id") }) {
            var id: String
            do { id = "item-" + sequence++ } while (!assigned.add(id))
            row.put("id", id)
            if (row.optString("kind") == "card") row.put("plannedCard", true)
        }
        require(assigned.size == rows.size)
        rows.forEach {
            require(it.getString("id").matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,39}")))
            require(it.getString("kind") in setOf("text","card","card_action","pdf","preview","file","zip") && it.getString("subject").trim().length in 1..300)
            require(!it.has("requirementId") || it.getString("kind") in setOf("file", "zip"))
            require(!it.has("source") || it.getString("kind") in setOf("file", "zip") &&
                it.getString("source") in setOf("work", "workspace")) { "文件交付来源须为 work 或 workspace" }
        }
        rows.forEach(::validateAction)
        return JSONArray(rows)
    }

    private fun validateAction(item: JSONObject) {
        val kind = item.getString("kind")
        if (kind == "card_action") {
            val action = item.getString("action")
            require(action in cardLifecycleActions) { "未知整卡交付动作" }
            fullCardPath(item.getString("subject"))
            if (item.has("to")) fullCardPath(item.getString("to"))
            require(action != "card.move" || item.has("to")) { "移动计划缺少目标卡名" }
            require(action != "card.delete" || !item.has("to")) { "删除没有目标卡名" }
            require(!item.has("trashId") || action == "card.restore" && item.getString("trashId").isNotBlank())
        } else {
            require(!item.has("to") && !item.has("trashId"))
            if (item.has("action")) require(kind == "card" && item.getString("action") in setOf("card.write","card.deliver"))
        }
    }

    fun authorizePlan(item: JSONObject, policy: WorkspaceCardAuthorization, managed: WorkspaceCardPlan? = null) {
        val kind = item.getString("kind")
        if (kind !in setOf("card","card_action")) return
        try {
            if (!policy.enabled()) throw ToolProblem("permission", "当前工作区没有卡片交付授权")
            val exists = managed?.normalizePlanSubject(item)
            val subject = item.getString("subject")
            if (kind == "card") {
                policy.requireDelivery(subject)
                if (item.optString("action") == "card.write" || !item.has("action") && exists == false) policy.requireEdit(subject)
            } else {
                policy.requireEdit(subject)
                if (item.has("to")) policy.requireEdit(item.getString("to"))
            }
        } catch (e: ToolProblem) {
            if (e.code != "permission") throw e
            throw ToolProblem(e.code,"当前工作区无法交付所计划的卡片动作（"+item.getString("subject")+"）。可先交付调查报告，再由 Assistant 将冻结的汇报引用交给有相应授权的工作区。")
        }
    }

    fun single(id: String, kind: String, subject: String) = JSONArray().put(JSONObject().put("id",id).put("kind",kind).put("subject",subject))
    fun digest(bytes: ByteArray) = CanonicalJson.digest(bytes)
    fun canonical(value: Any?) = CanonicalJson.canonical(value)

    /** Hash what was previewed. A later user approval adds bookkeeping to the same preview. */
    fun previewRevision(ticket: JSONObject): String {
        val materials = ticket.optJSONArray("organizationMaterials") ?: ticket.getJSONArray("materials")
        val sources = materials.objects().map { ref -> JSONArray(listOf(ref.getString("kind"),ref.getString("key"),ref.getString("sha256"))) }
        val proposals = ticket.getJSONArray("proposals").objects().map { row ->
            JSONObject(row.toString()).apply { remove("receipt"); remove("reviewedAt") }
        }
        return digest(canonical(JSONArray().put(ticket.getString("proposalBatch")).put(JSONArray(sources)).put(JSONArray(proposals))).toByteArray())
    }

    /** Resolve card plans using frozen input. The planner's suggested path is a default,
     * while a named user destination, a selected original, or a stable ID constrains the proof. */
    private class CardTarget(ticket: JSONObject, val item: JSONObject) {
        val subject = item.getString("subject")
        private val originals = (ticket.optJSONArray("materials") ?: JSONArray()).objects()
            .filter { it.optString("kind") == "card" }
        private val namedOriginals = originals.filter { subject == it.optString("key") || subject == it.optString("title") }
        val id = item.optString("subjectCardId").takeIf(String::isNotEmpty)
            ?: namedOriginals.singleOrNull()?.getString("key")
            ?: subject.takeIf { stableCardId.matches(it) }
        private val topic = subject.substringAfterLast('/').trim()
        private val intent = listOf(ticket.optString("goal"), ticket.optJSONObject("handoff")?.optString("intentQuote").orEmpty(),
            ticket.optJSONObject("handoff")?.optString("constraints").orEmpty(), ticket.optJSONObject("handoff")?.optString("acceptance").orEmpty(),
            ticket.optJSONObject("workOrder")?.optString("acceptance").orEmpty(), ticket.optJSONObject("workOrder")?.optString("deliverable").orEmpty())
        private val topicPattern = Regex("(?<![a-zA-Z0-9_])" + Regex.escape(topic) + "(?![a-zA-Z0-9_])", RegexOption.IGNORE_CASE)

        val ambiguous = id == null && namedOriginals.map { it.getString("key") }.distinct().size > 1
        private val destination = Regex("(?:保存为|另存为|命名为|卡名[为是]|取名为|save as|named|titled)\\s*[:：]?\\s*" +
            Regex.escape(topic) + "(?![a-zA-Z0-9_])", RegexOption.IGNORE_CASE)

        // An unlabelled legacy receipt may be matched only to an explicitly reusable research topic.
        val canReuse = id == null && originals.isEmpty() && topic.length >= 2 &&
            item.optString("action") in setOf("", "card.deliver") &&
            intent.any { reuseIntent.containsMatchIn(it) } && intent.any(topicPattern::containsMatchIn) &&
            intent.none { text -> text.contains("#card=",ignoreCase=true) || (subject.contains('/') && text.contains(subject)) ||
                destination.containsMatchIn(text) ||
                listOf("《$topic》", "“$topic”", "\"$topic\"", "`$topic`").any(text::contains) }
        fun exact(ref: String, title: String?) = !ambiguous && (if (id != null) ref == id else ref == subject || title == subject)
        fun topical(title: String?) = canReuse && title != null && topicPattern.containsMatchIn(title.substringAfterLast('/'))
    }

    private val stableCardId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)
    private val reuseIntent = Regex("查重|复用|不重复|去重|避免重复|已有卡|原卡|reuse|dedup|check for existing", RegexOption.IGNORE_CASE)

    /** Verify the versions submitted to this ticket. The live card library is independent. */
    fun assess(ticket: JSONObject, folder: File, calls: JSONArray, artifacts: WorkspaceArtifactAccess? = null): JSONObject {
        val complete = JSONArray()
        val missing = JSONArray()
        val used = mutableSetOf<Pair<String,String>>()
        val contract = ticket.optJSONObject("deliveryContract")?.let(OriginalDeliveryContract::fromJson) ?: noOriginalRequirements
        val byId = calls.objects().associateBy { it.getString("callId") }
        val evidence = byId.values.filter { it.getString("status") == "ok" }.flatMap { call ->
            call.getJSONArray("receipts").objects().filter { receipt ->
                when (receipt.optString("kind")) {
                    "card" -> call.optString("tool") == "card"
                    "card_action" -> call.optString("tool") == "card" && call.optString("operationId").isNotEmpty() &&
                        call.getString("operationId") == receipt.optString("revision")
                    else -> true
                }
            }.map { Triple(call.getString("node"),call.getString("slot"),it) }
        }.toMutableList()
        val cards = ticket.optJSONObject("deliveredCards") ?: JSONObject()
        // A committed write is publishable only after its return or reconciliation passes the live authorization check.
        for (cardId in cards.keySet()) {
            val row = cards.getJSONObject(cardId)
            val call = byId[row.optString("releaseCallId")] ?: continue
            if (call.getString("status") == "ok" && call.getString("operationId") == row.optString("operationId") && call.getString("tool") == "card") {
                evidence += Triple(call.getString("node"),call.getString("slot"),ToolReceipt("card",cardId,row.getString("sha256")).json())
            }
        }
        for (node in ticket.getJSONArray("nodes").objects()) {
            val id = node.getString("id")
            val items = (node.optJSONArray("deliverables") ?: JSONArray()).objects()
            val targets = items.filter { it.getString("kind") == "card" }.associate { it.getString("id") to CardTarget(ticket,it) }
            for (item in items) {
                val kind = item.getString("kind")
                val slot = item.getString("id")
                val row = JSONObject(item.toString()).put("node",id)
                val cardTarget = targets[slot]
                if (kind == "file" || kind == "zip") {
                    val rule = requireNotNull(contract.plannedRequirement(item)).toJson()
                    val checked = artifacts?.assess(ticket, folder, calls, id, item, rule)
                    when {
                        checked?.receipt == null -> missing.put(row.put("reason", checked?.reason ?: "无法核验已授权的产物原件")
                            .put("retryable", checked?.retryable ?: false))
                        !used.add("artifact" to checked.receipt.getString("ref")) ->
                            missing.put(row.put("reason", "同名产物已用于另一个交付项").put("retryable", false))
                        else -> complete.put(row.put("receipt", checked.receipt))
                    }
                    continue
                }
                val proof = if (kind == "text") {
                    node.optString("textDelivery").takeIf(String::isNotBlank)
                        ?.let { ToolReceipt(kind,id,digest(it.toByteArray())).json() }
                } else evidence.asReversed().asSequence().filter { (owner, label, r) ->
                    val ref = r.getString("ref")
                    val title = if (kind == "card") cards.optJSONObject(ref)?.optString("title") else null
                    val subject = item.getString("subject")
                    val identity = if (kind == "card_action") r.optString("revision") else ref
                    val unlabelled = label.isEmpty() && (cardTarget?.exact(ref, title) == true ||
                        cardTarget?.topical(title) == true && targets.values.count { it.topical(title) } == 1 ||
                        kind != "card" && (ref == subject || kind == "card_action" && r.optJSONObject("operation")?.optString("source") == subject))
                    owner == id && (label == slot || unlabelled) && r.optString("kind") == kind &&
                        (kind to identity) !in used && valid(ticket, folder, item, r, cardTarget)
                }.let { matches ->
                    if (cardTarget?.canReuse == true) {
                        matches.firstOrNull { (_,_,r) -> val ref = r.getString("ref")
                            cardTarget.exact(ref,cards.optJSONObject(ref)?.optString("title")) } ?:
                            matches.distinctBy { it.third.getString("ref") }.singleOrNull()
                    } else matches.firstOrNull()
                }?.third
                if (proof == null) missing.put(row) else {
                    used += kind to proof.getString(if (kind == "card_action") "revision" else "ref")
                    complete.put(row.put("receipt",proof))
                }
            }
        }
        return JSONObject().put("fulfilled",complete).put("missing",missing)
    }

    private fun valid(t: JSONObject, folder: File, item: JSONObject, r: JSONObject, cardTarget: CardTarget?): Boolean {
        val ref = r.getString("ref")
        val revision = r.getString("revision")
        val subject = item.getString("subject")
        return when (r.getString("kind")) {
            "card_action" -> {
                val op = r.optJSONObject("operation") ?: return false
                val action = item.getString("action")
                val selectedId = item.optString("subjectCardId").takeIf(String::isNotEmpty)
                if (selectedId != null && ref != selectedId) return false
                if (op.optString("operationId") != revision || !revision.matches(Regex("[0-9a-f]{64}")) || op.optString("cardId") != ref ||
                    op.optString("action") != action || subject !in setOf(op.optString("source"),ref)) return false
                fun version(key: String) = op.optString(key).matches(Regex("[0-9a-f]{64}"))
                when (action) {
                    "card.move" -> op.optString("fromPath") == op.optString("source") && op.optString("toPath") == item.getString("to") && version("beforeRevision") && version("afterRevision")
                    "card.delete" -> op.optString("fromPath") == op.optString("source") && !op.has("toPath") && op.optString("trashId").isNotEmpty() && version("beforeRevision")
                    "card.restore" -> op.optString("toPath") == item.optString("to",op.optString("source")) && op.optString("trashId").isNotEmpty() &&
                        (!item.has("trashId") || op.optString("trashId") == item.getString("trashId")) && version("afterRevision")
                    else -> false
                }
            }
            "card" -> {
                val cards = t.optJSONObject("deliveredCards") ?: return false
                val delivered = cards.optJSONObject(ref) ?: return false
                val title = delivered.getString("title")
                val named = cards.has(subject) || cards.keys().asSequence().any { cards.getJSONObject(it).getString("title") == subject }
                val target = requireNotNull(cardTarget)
                if (target.ambiguous || target.id != null || item.optBoolean("plannedCard") || named || target.canReuse) {
                    if (!target.exact(ref,title) && !target.topical(title)) return false
                }
                if (!CardDeliveries.released(delivered) || delivered.optString("sha256") != revision || !revision.matches(Regex("[0-9a-f]{64}"))) return false
                val file = File(File(folder,"cards"),revision)
                if (!file.isFile) return false
                val bytes = file.readBytes()
                digest(bytes) == revision && (!subject.matches(Regex("[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+")) ||
                    target.exact(ref,title) || target.topical(title) || bytes.toString(Charsets.UTF_8).contains(subject, ignoreCase = true))
            }
            "pdf" -> TicketPaperArtifacts.list(t).any { it.optString("arxivId") == ref && it.optString("pdfSha256") == revision } &&
                runCatching {
                    val requested = runCatching { PaperOriginal.identify(subject) }.getOrNull()
                    require(requested == null || requested == ref || !PaperOriginal.versioned(requested) && ref.substringBeforeLast('v') == requested)
                    PaperOriginal.verifiedOriginal(TicketPaperArtifacts.folder(folder,t,ref).toPath().resolve("original.pdf"),revision)
                }.isSuccess
            "preview" -> t.has("proposalBatch") && t.has("proposals") && revision == previewRevision(t) &&
                (ref == "batch" || (t.optJSONArray("organizationMaterials") ?: t.optJSONArray("materials") ?: JSONArray()).objects().any { it.optString("key") == ref })
            else -> false
        }
    }

    fun summary(progress: JSONObject): String {
        val yes = progress.getJSONArray("fulfilled").objects()
        val no = progress.getJSONArray("missing").objects()
        return "已交付 ${yes.size}/${yes.size + no.size}。" +
            if (no.isEmpty()) "" else "待完成：" + no.joinToString("、") { row ->
                row.getString("subject") + row.optString("reason").let { if (it.isEmpty()) "" else "（$it）" }
            } + "。"
    }
}
