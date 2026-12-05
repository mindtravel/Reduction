package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.api.materials.CardLifecycleReceipt
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardTarget
import com.mindtravel.reduction.runtime.loading.tool.proof
import com.mindtravel.reduction.runtime.api.card.ManagedCardRequest
import com.mindtravel.reduction.runtime.api.card.cardLifecycleActions

import com.mindtravel.reduction.runtime.loading.tool.deliverySnapshot

import com.mindtravel.reduction.plugin.standard.cards.tools.CardCommit
import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.plugin.standard.cards.tools.read
import com.mindtravel.reduction.plugin.standard.cards.tools.edit
import com.mindtravel.reduction.plugin.standard.cards.tools.save

import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CardOperationProof
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.runtime.api.card.cardOperation
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.data.storage.library.CardLifecycleException
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.data.storage.library.TrashedCardInfo
import org.json.JSONObject

/** The personal database transaction commits the change and its evidence together. */
class ManagedCardOperations(repository: () -> CardRepository, private val policy: WorkspaceCardPolicy, private val prompts: PromptCatalog,
                            private val handover: ((String, String) -> JSONObject)? = null) : com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardPlan {
    private val cards by lazy(repository)
    private val bound = ThreadLocal<Pair<WorkspaceCardTarget, String?>>()

    private fun describe(args: JSONObject): WorkspaceToolEffect {
        val effect = WorkspaceToolEffect.card(args)
        val action = requireNotNull(effect.cardAction)
        if (action == CardAction.HANDOVER || action.atomicReceipt || action.effect == CardEffect.READ) return effect
        val reference = args.getString("card")
        if (action != CardAction.CREATE && reference.isNotBlank() && cards.cardTransaction { hasCardId(CardId(reference)) && card(CardId(reference)) == null })
            throw ToolProblem("not_found","目标卡片已不存在")
        val row = if (action == CardAction.CREATE) null else resolve(reference)
        val path = row?.path ?: requireNotNull(CardRepository.cleanName(reference))
        val source = policy.check(args,path)
        val historical = row?.let { cards.cardTransaction { historicalCardPaths(it.id) } }.orEmpty()
        val aliases = historical.flatMap { listOf(it,it.substringAfterLast('/')) }.toSet() + setOfNotNull(reference,path,row?.title?.takeIf { title ->
            runCatching { cards.resolve(title)?.id == row.id }.getOrDefault(false)
        })
        lateinit var target: WorkspaceCardTarget
        target = WorkspaceCardTarget(reference,row?.id?.value,path,aliases,source, { stableId ->
            val current = cardById(stableId) ?: throw ToolProblem("not_found","目标卡片已不存在")
            policy.requireBinding()
            if (policy.check(args,current.path) != source) throw ToolProblem("permission","导入源文件的绑定已变化")
        }) { creationId, work ->
            val outer = bound.get()
            bound.set(target to creationId)
            try { work() } finally { if (outer == null) bound.remove() else bound.set(outer) }
        }
        return effect.copy(cardTarget=target)
    }

    private fun commitFor(catalog: WorkspaceToolCatalog, args: JSONObject, target: WorkspaceCardTarget,
                          creationId: String?, action: CardAction, requireAttempt: () -> Unit): CardCommit {
        val id = target.id
        if (id != null && cardById(id) == null)
            throw ToolProblem("not_found","目标卡片已不存在")
        return CardCommit(target.source,creationId?.let(::CardId), {
            if (id == null && action != CardAction.CREATE && resolve(target.reference) != null)
                throw ToolProblem("version_conflict","目标位置已被另一张卡占用")
        }) { actual ->
            catalog.requireEnabled("card")
            if (action == CardAction.GITHUB_ACTIVITY) catalog.requireEnabled("github_repository")
            requireAttempt()
            policy.requireBinding()
            val path = if (id != null) {
                if (actual != id) throw ToolProblem("permission","写入对象与请求不一致")
                cardById(id)?.path ?: throw ToolProblem("not_found","目标卡片已不存在")
            } else if (actual == target.path || actual == target.reference) target.path
            else cardById(actual)?.path?.takeIf { it == target.path }
                ?: throw ToolProblem("permission","写入目标与请求不一致")
            if (policy.check(args,path) != target.source)
                throw ToolProblem("permission","导入源文件的绑定已变化")
            if (action.effect == CardEffect.EDIT) {
                if (cards.isProgramCard(actual) || cards.isProgramCard(path)) throw ToolProblem("permission","程序卡只读")
                WorkflowPromptCards.requireAgentEditable(path, creatingDraft = action == CardAction.CREATE)
            }
        }
    }

    private fun handoverMaterial(op: JSONObject): Pair<String, String> {
        if (handover == null) throw ToolProblem("permission", "当前工作区不能交付写卡材料")
        CardAction.HANDOVER.requireArguments(op)
        val name = op.optString("name").trim()
        val text = op.optString("text")
        val missing = when {
            name.isEmpty() && text.isBlank() -> "建议卡名和卡片正文"
            name.isEmpty() -> "建议卡名"
            text.isBlank() -> "卡片正文"
            else -> null
        }
        if (missing != null) throw ToolProblem("invalid_arguments", "交付写卡材料缺少$missing")
        return name to text
    }

    private fun handover(op: JSONObject): ToolExecution {
        val deliver = requireNotNull(handover)
        val (name, text) = handoverMaterial(op)
        return ToolExecution(deliver(name, text).toString())
    }

    fun register(catalog: WorkspaceToolCatalog, openTool: () -> CardTool, operationId: (JSONObject) -> String,
                 delivery: (String,CardSnapshot?) -> Unit, reconcile: (String,String?) -> Unit, requireAttempt: () -> Unit = {}) {
        val boundTool = lazy(openTool)
        catalog.registerCard(object : ChatTool {
            override val spec = CardTool.workspaceDeclaration(prompts)
            override fun pictures() = if (boundTool.isInitialized()) boundTool.value.pictures() else emptyList()
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val args = JSONObject(argumentsJson)
                val op = cardOperation(args) ?: JSONObject().put("source",true)
                if (runCatching { CardAction.decode(op) }.getOrNull() == CardAction.HANDOVER) return handover(op)
                val tool = boundTool.value
                val request = ManagedCardRequest.parse(args,op)
                if (request == null) {
                    val action = CardAction.decode(op)
                    if (action == CardAction.HELP) return ToolExecution(tool.help(op, policy.declaration(spec)))
                    val invocation = bound.get()
                    val target = invocation?.first ?: describe(args).cardTarget
                    if (target != null) {
                        val commit = commitFor(catalog,args,target,invocation?.second,action,requireAttempt)
                        val reference = target.id ?: target.path
                        commit.check(reference)
                        if (action == CardAction.GITHUB_ACTIVITY) {
                            action.requireArguments(op)
                            return refreshGithub(op.getString(action.field), catalog, target, commit, delivery)
                        }
                        return ToolExecution(tool.execute(args.put("card",reference).toString(),commit,delivery))
                    }
                    val namedRead = action.effect == CardEffect.READ && action !in setOf(CardAction.LIST,CardAction.HELP)
                    val row = if (namedRead) resolve(args.optString("card")) else null
                    if (row == null) return ToolExecution(tool.execute(argumentsJson,delivery))
                    policy.requireRead(row.path)
                    val output = tool.execute(args.put("card",row.id.value).toString(),delivery)
                    if (cards.resolve(row.id.value) != row) return ToolExecution(output)
                    policy.requireRead(row.path)
                    val answer = if (action == CardAction.SOURCE) JSONObject(output)
                        .put("href",com.mindtravel.reduction.runtime.api.card.CardLinks.href(row.id.value)).toString() else output
                    return ToolExecution(answer,receipts=listOf(ToolReceipt("card_reference",row.id.value,
                        com.mindtravel.reduction.runtime.api.CanonicalJson.digest(row.document.toByteArray(Charsets.UTF_8)),cardTitle=row.path)))
                }
                val result = this@ManagedCardOperations.execute(request,operationId(args)) { catalog.requireEnabled("card"); requireAttempt() }
                val cardId = result.receipts.single().ref
                reconcile(cardId,currentPath(cardId))
                return result
            }
        }, policy, ::describe) { args ->
            val lifecycle = cardOperation(args)?.optString("action") in cardLifecycleActions
            authorize(args,if (lifecycle) operationId(args) else "")
        }
    }

    private fun cardById(id: String): Card? = cards.cardTransaction { card(CardId(id)) }

    private fun refreshGithub(repo: String, catalog: WorkspaceToolCatalog, target: WorkspaceCardTarget, commit: CardCommit,
                              delivery: (String, CardSnapshot?) -> Unit): ToolExecution {
        val scope = cards.cardWriteScope()
        val feedback = GitHubFeedbackCard.read(repo) { page -> catalog.invokeWithOutcome("github_repository", page) }
        val id = commit.edit(cards, target.id ?: target.path) {
            check(cards.cardWriteScope() == scope) { "卡库已切换，请重新刷新" }
            // Fetching public records does not depend on the card body. Read its
            // source and full revision together only when merging the stamped area,
            // so notes typed during the fetch remain part of the submitted version.
            val write = CardWriteTarget.read(cards,target.id ?: target.path,allowCreate=target.id == null)
            val next = feedback.merge(write.source)
            if (next != write.source)
                check(commit.save(cards,write,next) == "saved") { "卡片已变化，请重新读取" }
            write.cardId ?: requireNotNull(cards.resolve(write.path)).id.value
        }
        commit.check(id)
        delivery(id, cards.deliverySnapshot(id))
        return ToolExecution(JSONObject().put("id", id).put("count", feedback.count).toString(), receipts = feedback.sources)
    }

    private fun resolve(reference: String): Card? = try { cards.resolve(reference) }
        catch (_: IllegalArgumentException) { throw ToolProblem("invalid_arguments","请提供唯一卡片 ID 或规范全名") }

    private data class Target(val id: CardId, val path: String)

    private fun PersonalTransaction.restoreSource(trashId: String): TrashedCardInfo {
        if (!policy.enabled(CardEffect.EDIT)) throw ToolProblem("permission","工作区没有恢复卡片的权限")
        return trashInfo(trashId)?.takeIf { policy.canEdit(it.path) }
            ?: throw ToolProblem("trash_not_found","授权范围内未找到该删除回执")
    }

    private fun PersonalTransaction.target(request: ManagedCardRequest, previous: CardLifecycleReceipt?): Target {
        if (request.action == "card.restore") {
            val trash = requireNotNull(request.trashId)
            if (previous != null && previous.action == "restore" && previous.trashId == trash) {
                return Target(previous.cardId, requireNotNull(previous.originalPath))
            }
            val source = restoreSource(trash)
            val frozen = checkNotNull(trashedCard(trash)).card
            check(source.cardId == frozen.id && source.path == frozen.path) { "回收记录与原卡不一致" }
            return Target(frozen.id,frozen.path)
        }
        if (previous != null) return Target(previous.cardId, requireNotNull(previous.fromPath))
        val card = resolve(request.reference) ?: throw ToolProblem("not_found","源卡片不存在")
        return Target(card.id,card.path)
    }

    private fun verify(request: ManagedCardRequest, target: Target) {
        cardById(target.id.value)?.let { policy.requireEdit(it.path) }
        policy.requireEdit(target.path)
        if (request.reference == target.path && resolve(target.path)?.let { it.id != target.id } == true)
            throw ToolProblem("version_conflict","原路径已被另一张卡占用，请使用原卡 ID 核对")
        if (request.reference.isNotEmpty() && request.reference !in setOf(target.id.value,target.path))
            throw ToolProblem("version_conflict","引用与卡片当前位置不一致，请重新读取完整卡名或 ID")
        if (request.from != null && request.from != target.path)
            throw ToolProblem("version_conflict","原路径已变化")
        val destination = request.to ?: target.path
        policy.requireEdit(destination)
        if (cards.isProgramCard(target.id.value) || cards.isProgramCard(destination)) throw ToolProblem("permission","程序卡只读")
        WorkflowPromptCards.requireAgentEditable(target.path)
        WorkflowPromptCards.requireAgentEditable(destination)
    }

    fun currentPath(id: String): String? = cardById(id)?.path

    override fun normalizePlanSubject(item: JSONObject): Boolean {
        val raw = item.getString("subject")
        val boundId = item.optString("subjectCardId").takeIf(String::isNotEmpty)
        val trash = item.optString("trashId")
        if (item.optString("action") == "card.restore" && trash.isNotEmpty()) {
            val info = cards.cardTransaction { restoreSource(trash) }
            require(raw in setOf(trash, info.cardId.value, info.path)) { "恢复计划的源卡与删除回执不一致" }
            require(boundId == null || boundId == info.cardId.value) { "恢复计划的卡片 ID 与删除回执不一致" }
            item.put("subject",info.path).put("subjectCardId",info.cardId.value)
            return false
        }
        val row = cards.cardTransaction {
            if (boundId != null) return@cardTransaction requireNotNull(card(CardId(boundId))) { "目标卡片已不存在" }
            card(CardId(raw)) ?: findByTitle(raw.substringAfterLast('/')).filter { it.path == raw }.let { matches ->
                require(matches.size <= 1) { "计划中的卡名不唯一，请指定卡片 ID" }
                matches.singleOrNull()
            }
        } ?: return false
        policy.requireRead(row.path)
        item.put("subject",row.path)
        item.put("subjectCardId",row.id.value)
        return true
    }

    fun authorize(args: JSONObject, operationId: String) {
        val op = cardOperation(args) ?: JSONObject().put("source",true)
        if (runCatching { CardAction.decode(op) }.getOrNull() == CardAction.HANDOVER) {
            policy.check(args, handoverMaterial(op).first)
            return
        }
        val request = ManagedCardRequest.parse(args,op)
        if (request == null) {
            val action = CardAction.decode(op)
            if (action == CardAction.RENAME || action == CardAction.DELETE) throw ToolProblem("invalid_arguments","请使用 card.move 或 card.delete 与 lifecycleRevision")
            val raw = args.optString("card")
            val source = if (raw.isBlank() || action == CardAction.CREATE) raw else resolve(raw)?.path ?: raw
            policy.check(args,source)
            return
        }
        cards.cardTransaction { verify(request,target(request,lifecycleReceipt(operationId))) }
    }

    fun execute(request: ManagedCardRequest, operationId: String, checkActive: () -> Unit = {}): ToolExecution {
        var firstCommit = false
        val (receipt, source) = try {
            cards.cardTransaction {
                policy.requireBinding()
                val previous = lifecycleReceipt(operationId)
                val target = target(request,previous)
                verify(request,target)
                val dest = request.to
                val receipt = when (request.action) {
                    "card.move" -> moveCard(target.id,requireNotNull(dest).substringBeforeLast('/',""),dest.substringAfterLast('/'),requireNotNull(request.revision),operationId)
                    "card.delete" -> trashCard(target.id,requireNotNull(request.revision),operationId)
                    else -> restoreCard(requireNotNull(request.trashId),operationId,dest?.substringBeforeLast('/',""),dest?.substringAfterLast('/'))
                }
                check(receipt.cardId == target.id && receipt.operationId == operationId && "card." + receipt.action == request.action)
                checkActive()
                policy.requireBinding()
                verify(request,target)
                firstCommit = previous == null
                receipt to target.path
            }
        } catch (e: CardLifecycleException) { throw ToolProblem(e.code,e.message.orEmpty()) }
        if (firstCommit) runCatching { cards.onChange(receipt.cardId.value) }
        return ToolExecution(receipt.proof(source).toString(),receipts=listOf(
            ToolReceipt("card_action",receipt.cardId.value,operationId,CardOperationProof(receipt,source))))
    }
}

fun CardTool.managed(policy: WorkspaceCardPolicy) = ManagedCardOperations({ cards }, policy, prompts)
