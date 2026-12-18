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

import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CardOperationProof
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.runtime.api.card.cardOperation
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.data.storage.library.CardLifecycleException
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.data.storage.library.TrashedCardInfo
import org.json.JSONObject

/** The personal database transaction commits the change and its evidence together. */
class ManagedCardOperations(repository: () -> CardRepository, private val policy: WorkspaceCardPolicy, private val prompts: PromptCatalog,
                            private val writer: WorkflowPromptCards.Writer = WorkflowPromptCards.Writer.AGENT,
                            private val replyKey: () -> String = { "" },
                            private val taskTitle: () -> String? = { null },
                            /** Card changes made under one key, such as one task, form one undoable batch. */
                            private val batchKey: () -> String? = { null },
                            /** The task came from the user's own message; otherwise the user's blocks are protected. */
                            private val userAsked: () -> Boolean = { false }) {
    private val cards by lazy(repository)
    private val bound = ThreadLocal<Pair<WorkspaceCardTarget, String?>>()

    private fun describe(args: JSONObject): WorkspaceToolEffect {
        val effect = WorkspaceToolEffect.card(args)
        val action = requireNotNull(effect.cardAction)
        if (action.atomicReceipt || action.effect == CardEffect.READ) return effect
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
                WorkflowPromptCards.requireEditable(path, writer, creatingDraft = action == CardAction.CREATE)
            }
        }
    }

    fun register(catalog: WorkspaceToolCatalog, openTool: () -> CardTool, operationId: (JSONObject) -> String,
                 delivery: (String,CardSnapshot?) -> Unit, reconcile: (String,String?) -> Unit, requireAttempt: () -> Unit = {}) {
        val boundTool = lazy(openTool)
        catalog.registerCard(object : ChatTool {
            override val metadata = CapabilityMetadata(provider = CapabilityProvider.CARD,
                resources = setOf(CapabilityResource.PATHS))
            override val spec = CardTool.workspaceDeclaration(prompts)
            override fun pictures() = if (boundTool.isInitialized()) boundTool.value.pictures() else emptyList()
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val args = JSONObject(argumentsJson)
                val op = cardOperation(args) ?: JSONObject().put("source",true)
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
                        val before = target.id?.let(::cardById)
                        // A name that already named a card before this call is that card's earlier version.
                        val prior = before ?: runCatching { cards.resolve(reference) }.getOrNull()?.let { cardById(it.id.value) }
                        if (action == CardAction.GITHUB_ACTIVITY) {
                            action.requireArguments(op)
                            val result = refreshGithub(op.getString(action.field), catalog, target, commit, delivery)
                            val after = target.id?.let(::cardById)
                            track(CardChangeSource.assistant(taskTitle()), prior, after)
                            val edited = if (action != CardAction.UNDO && CardEffect.EDIT == action.effect)
                                editReceipt(before, after) else emptyList()
                            return if (edited.isEmpty()) result else result.copy(receipts = result.receipts + edited)
                        }
                        val source = if (action == CardAction.IMPORT || action == CardAction.IMPORT_MARKDOWN) CardChangeSource.import()
                            else CardChangeSource.assistant(taskTitle())
                        val output = cards.withChangeSource(source, CardRepository.WriteOrigin(from = batchKey(), userAsked = userAsked())) { tool.execute(args.put("card",reference).toString(),commit,delivery) }
                        val after = target.id?.let(::cardById) ?: cards.resolve(reference)?.let { cardById(it.id.value) }
                        track(source, prior, after)
                        val edited = if (action != CardAction.UNDO && action.effect == CardEffect.EDIT)
                            editReceipt(before, after) else emptyList()
                        return ToolExecution(output, receipts = edited)
                    }
                    val namedRead = action.effect == CardEffect.READ && action !in setOf(CardAction.LIST,CardAction.HELP)
                    val row = if (namedRead) resolve(args.optString("card")) else null
                    if (row == null) return ToolExecution(tool.execute(argumentsJson,delivery))
                    policy.requireRead(row.path)
                    val output = tool.execute(args.put("card",row.id.value).toString(),delivery)
                    if (cards.resolve(row.id.value) != row) return ToolExecution(output)
                    policy.requireRead(row.path)
                    return ToolExecution(output,receipts=listOf(ToolReceipt("card_reference",row.id.value,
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

    private fun track(source: CardChangeSource, before: Card?, after: Card?) {
        if (before != null && after != null && before.id != after.id) return
        batchKey()?.let { cards.recordBatchChange(it, source, before, after) }
    }

    private fun editReceipt(before: Card?, after: Card?): List<ToolReceipt> {
        if (before == null || after == null || before.lifecycleRevision() == after.lifecycleRevision())
            return emptyList()
        cards.recordAssistantUndo(before, after, replyKey())
        return listOf(ToolReceipt("card_edit", after.id.value, after.lifecycleRevision(),
            cardTitle = after.path, previousRevision = before.lifecycleRevision()))
    }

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
                if (commit.save(cards,write,next) != "saved") throw ToolProblem("version_conflict","卡片在你读过之后被改了，重新读取后再改；不要用旧内容覆盖。")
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
    }

    fun currentPath(id: String): String? = cardById(id)?.path

    fun authorize(args: JSONObject, operationId: String) {
        val op = cardOperation(args) ?: JSONObject().put("source",true)
        val request = ManagedCardRequest.parse(args,op)
        if (request == null) {
            val action = CardAction.decode(op)
            if (action == CardAction.DELETE) throw ToolProblem("invalid_arguments","请使用 card.delete 与读卡得到的 revision")
            val raw = args.optString("card")
            val source = if (!action.needsTarget || raw.isBlank() || action == CardAction.CREATE) raw else resolve(raw)?.path ?: raw
            policy.check(args,source)
            return
        }
        cards.cardTransaction { verify(request,target(request,lifecycleReceipt(operationId))) }
    }

    fun execute(request: ManagedCardRequest, operationId: String, checkActive: () -> Unit = {}): ToolExecution {
        val changeSource = CardChangeSource.assistant(taskTitle())
        return cards.withChangeSource(changeSource, CardRepository.WriteOrigin(from = batchKey(), userAsked = userAsked())) {
        var firstCommit = false
        val (receipt, source) = try {
            cards.cardTransaction {
                policy.requireBinding()
                val previous = lifecycleReceipt(operationId)
                val target = target(request,previous)
                verify(request,target)
                val prior = card(target.id)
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
                cards.recordChangeSource(listOf(receipt.cardId.value), changeSource)
                if (firstCommit) track(changeSource, prior, card(target.id))
                receipt to target.path
            }
        } catch (e: CardLifecycleException) { throw ToolProblem(e.code,e.message.orEmpty()) }
        if (firstCommit) runCatching { cards.notifyChanges(listOf(receipt.cardId.value)) }
        ToolExecution(receipt.proof(source).toString(),receipts=listOf(
            ToolReceipt("card_action",receipt.cardId.value,operationId,CardOperationProof(receipt,source))))
        }
    }
}

fun CardTool.managed(policy: WorkspaceCardPolicy) = ManagedCardOperations({ cards }, policy, prompts)
