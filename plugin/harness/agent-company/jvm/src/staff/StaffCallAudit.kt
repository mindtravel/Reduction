package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.*
import com.mindtravel.reduction.feature.chat.model.tools.cardOperation
import com.mindtravel.reduction.model.chat.ToolParam
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

internal enum class WorkspaceActor(val value: String) { CHIEF("chief"), STAFF("staff") }
internal enum class CallDisposition { EXECUTE, COMMITTED, UNCERTAIN }

internal class WorkspaceCallAudit(private val store: ChiefTickets, private val ticketId: String, private val epoch: Int,
                                 private val authorize: (String, JSONObject) -> Unit,
                                 private val describeEffect: (String, JSONObject) -> WorkspaceToolEffect) {
    lateinit var node: JSONObject
    private val evidence = mutableSetOf<ToolReceipt>()
    private val failures = mutableMapOf<String,Int>()
    private val pendingFailures = mutableListOf<JSONObject>()
    private val successfulCalls = mutableSetOf<String>()
    var needsSupervision = false
        private set
    private var outstanding: Set<String>? = null
    private var activeCall = ""
    private var activeSlot = ""
    private var card: ToolReceipt? = null
    private lateinit var actor: WorkspaceActor
    private var activeOperation = ""
    private var checkedTableWrite: Pair<String,String>? = null
    var diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext? = null

    @Synchronized fun begin(value: JSONObject, actor: WorkspaceActor, missing: JSONArray? = null) {
        check(activeCall.isEmpty()) { "上一项操作尚未结束" }
        outstanding = missing?.objects()?.map { it.getString("id") }?.toSet()
        node = value
        this.actor = actor
        failures.clear()
        pendingFailures.clear()
        successfulCalls.clear()
        checkedTableWrite = null
        needsSupervision = false
        evidence.clear()
    }

    /** A repetition signal asks the Chief; it never decides whether execution ends. */
    fun supervisionEvidence(): JSONArray = JSONArray(pendingFailures.map { JSONObject(it.toString()) })
    fun acknowledgeSupervision() { failures.clear(); pendingFailures.clear(); needsSupervision = false }

    fun requireRunningCall() = store.requireRunningCall(activeCall)

    fun stamp(row: JSONObject) {
        if (activeCall.isEmpty()) return
        row.put("node",node.getString("id")).put("slot",activeSlot).put("callId",activeCall)
            .put("actor",actor.value).put("operationId",activeOperation).put("pendingRelease",true)
        card = ToolReceipt("card",row.getString("id"),row.getString("sha256"))
    }

    private fun kind(name: String) = when(name) {
        "card" -> "card"; "arxiv_pdf" -> "pdf"; "organize_cards" -> "preview"; else -> ""
    }
    private fun targets(tool: String) = (node.optJSONArray("deliverables") ?: JSONArray()).objects()
        .filter { (it.getString("kind") == kind(tool) || tool == "card" && it.getString("kind") in setOf("card_action","file","zip")) &&
            outstanding?.contains(it.getString("id")) != false }

    fun declaration(spec: ToolSpec): ToolSpec {
        val targets = targets(spec.name)
        if (targets.size < 2) return spec
        val choices = targets.map { it.getString("id") }
        return spec.copy(parameters = spec.parameters +
            ToolParam("deliverable","写入或交付的目标编号；只读或临时材料可省略",false,choices))
    }

    private fun operationFromHash(name: String, hash: String): String =
        StaffDeliveries.digest(JSONArray(listOf(ticketId,node.getString("id"),name,hash)).toString().toByteArray())

    fun lifecycleOperationId(arguments: JSONObject): String {
        val args = JSONObject(arguments.toString()).apply { remove("summary"); remove("deliverable") }
        val op = cardOperation(args)
        if (op != null) args.put("do",op)
        val identity = requireNotNull(ManagedCardRequest.parse(args,requireNotNull(op))).identity()
        return operationFromHash("card", StaffDeliveries.digest(StaffDeliveries.canonical(identity).toByteArray()))
    }

    fun call(name: String, raw: String, execute: (String) -> ToolExecution): ToolExecution =
        callWithContext(name, raw, diagnostic, execute)

    @Synchronized fun callWithContext(name: String, raw: String, executionContext: com.mindtravel.reduction.diagnostics.DiagnosticContext?,
                                     execute: (String) -> ToolExecution): ToolExecution {
        val args = runCatching { JSONObject(raw) }.getOrNull()
        val explicit = args?.opt("deliverable")?.toString()
        var effect = WorkspaceToolEffect.UNKNOWN
        val denial = try {
            if (args == null) throw IllegalArgumentException("工具参数需要 JSON 对象")
            authorize(name,args)
            args.remove("deliverable")
            args.remove("summary")
            effect = describeEffect(name,args)
            null
        } catch (e: ToolProblem) {
            ToolExecution(e.message.orEmpty(),status=ToolExecution.Status.FAILED,errorCode=e.code)
        } catch (e: IllegalArgumentException) {
            ToolExecution(e.message.orEmpty(),status=ToolExecution.Status.FAILED,errorCode="invalid_arguments")
        } catch (e: org.json.JSONException) {
            ToolExecution(e.message.orEmpty(),status=ToolExecution.Status.FAILED,errorCode="invalid_arguments")
        } catch (_: java.nio.file.NoSuchFileException) {
            ToolExecution("找不到请求的文件",status=ToolExecution.Status.FAILED,errorCode="not_found")
        } catch (_: java.nio.file.AccessDeniedException) {
            ToolExecution("无法访问请求的文件",status=ToolExecution.Status.FAILED,errorCode="permission")
        } catch (_: SecurityException) {
            ToolExecution("无法访问请求的资源",status=ToolExecution.Status.FAILED,errorCode="permission")
        } catch (_: java.io.IOException) {
            ToolExecution("无法核对请求的资源",status=ToolExecution.Status.FAILED,errorCode="resource_unavailable")
        }
        args?.remove("deliverable")
        args?.remove("summary")
        val action = effect.cardAction
        val managed = action?.atomicReceipt == true
        val targets = targets(name).filter { item ->
            if (managed) item.optString("kind") == "card_action" && item.optString("action") == action?.field
            else item.optString("kind") != "card_action"
        }
        val allowed = targets.map { it.getString("id") }
        val target = effect.cardTarget
        val slot = explicit ?: allowed.singleOrNull().orEmpty()
        effect.cardOperation?.let { args?.put("do", it) }
        fun targetHash(reference: String): String {
            val identity = JSONObject(requireNotNull(args).toString()).put("card",reference)
            return StaffDeliveries.digest(StaffDeliveries.canonical(identity).toByteArray())
        }
        val creationId = target?.takeIf { it.id == null }?.let { UUID.nameUUIDFromBytes(operationFromHash("new-card",targetHash(it.path)).toByteArray()).toString() }
        val hash = target?.let { targetHash(it.id ?: requireNotNull(creationId)) } ?: StaffDeliveries.digest((args?.let(StaffDeliveries::canonical) ?: raw).toByteArray())
        val nodeId = node.getString("id")
        val operation = if (managed && denial == null) lifecycleOperationId(requireNotNull(args)) else operationFromHash(name,hash)
        val validSlot = (slot.isEmpty() || slot in allowed) && (explicit == null || explicit == slot && explicit in allowed)
        val reserve = denial == null && validSlot && effect.needsReconciliation
        val id = UUID.randomUUID().toString()
        val trace = executionContext?.child("tool.audit",JSONObject().put("callId",id).put("operationId",operation)
            .put("executionCallId", executionContext.businessRefs.optString("executionCallId").ifBlank { id })
            .put("tool",name).put("node",nodeId).put("epoch",epoch).put("attempt",node.getInt("attempts")))
        trace?.event("tool.authorization",JSONObject().put("requestedArguments",raw).put("effectiveArguments",args)
            .put("scope", "target_effect")
            .put("allowed",denial==null&&validSlot).put("denial",denial?.text).put("errorCode",denial?.errorCode)
            .put("effectNeedsReconciliation",effect.needsReconciliation).put("slot",slot))
        val aliases = target?.aliases.orEmpty().map { operationFromHash(name,targetHash(it)) }.toSet()
        val requestedAlias = target?.takeIf { it.reference != it.id }?.let { operationFromHash(name,targetHash(it.reference)) }
        val decision = store.startCall(id,ticketId,nodeId,epoch,node.getInt("attempts"),actor,name,hash,slot,operation,reserve,
            aliases,requestedAlias)
        val executionArgs = if (target?.id != null) JSONObject(requireNotNull(args).toString()).put("card",target.id) else args
        trace?.event("tool.reservation",JSONObject().put("decision",decision.name).put("executionArguments",executionArgs)
            .put("reserved",reserve))
        fun canRelease(succeeded: Boolean = false) = denial != null || !validSlot || try {
            authorize(name,requireNotNull(executionArgs))
            if (succeeded && target != null) target.requireCurrent(target.id ?: requireNotNull(creationId))
            true
        } catch (_: Exception) {
            false
        }
        activeCall = id
        activeSlot = slot
        activeOperation = operation
        card = null
        try {
            val output = when {
                denial != null -> denial
                !validSlot -> ToolExecution("交付编号不属于本节点",status=ToolExecution.Status.FAILED,errorCode="invalid_slot")
                managed -> execute(requireNotNull(args).toString()) // Atomic storage receipts reconcile this exact id on retry.
                action in setOf(CardAction.TABLE_CELL,CardAction.TABLE_BATCH) && target?.id != null && decision != CallDisposition.EXECUTE -> {
                    val token = CardTableProtocol.operationId(target.id,requireNotNull(effect.cardOperation))
                    if (decision == CallDisposition.COMMITTED ||
                        target.reference == target.id && checkedTableWrite == (target.id to token)) {
                        target.runBound(null) { execute(requireNotNull(executionArgs).toString()) }
                    } else ToolExecution("reconcile_write：请按卡片 ID ${target.id} 调用 " +
                        JSONObject().put("action",CardTableProtocol.query).put("operationId",token) +
                        "。confirmed 即完成；无回执先读 blocks。",status=ToolExecution.Status.FAILED,errorCode="reconcile_write")
                }
                decision == CallDisposition.COMMITTED -> ToolExecution("宿主已核对该操作的提交记录。")
                decision == CallDisposition.UNCERTAIN -> ToolExecution("该操作已发起，请先核对已有产物或写入结果。",
                    status=ToolExecution.Status.FAILED,errorCode="reconcile_write")
                target != null -> target.runBound(creationId) { execute(requireNotNull(executionArgs).toString()) }
                else -> execute(args?.toString() ?: raw)
            }
            val receipts = output.receipts.toMutableList()
            card?.let(receipts::add)
            if (output.status == ToolExecution.Status.SUCCEEDED && name in setOf("arxiv_pdf","organize_cards")) {
                val data = JSONObject(output.text)
                if (name == "arxiv_pdf") {
                    val sha = data.getString("pdfSha256")
                    receipts += ToolReceipt("pdf",data.getString("arxivId"),sha)
                }
                else {
                    val current = store.detail(ticketId)
                    check(data.getString("batch") == current.getString("proposalBatch")) { "整理建议的批次已变化" }
                    val revision = StaffDeliveries.previewRevision(current)
                    val selected = current.optJSONArray("organizationMaterials") ?: current.optJSONArray("materials") ?: JSONArray()
                    selected.objects().filter { it.optString("kind") == "card" && !it.optBoolean("approved") }.forEach {
                        receipts += ToolReceipt("preview",it.getString("key"),revision)
                    }
                    if(receipts.isEmpty()) receipts += ToolReceipt("preview","batch",revision)
                }
            }
            val result = output.copy(receipts = receipts)
            val failed = result.status == ToolExecution.Status.FAILED || result.errorCode != null
            val code = result.errorCode ?: if (failed) "tool_failure" else null
            // Treat the result as private until the live grant for the original operation is checked again.
            val authorizedAtReturn = canRelease(!failed)
            val outcome = if (failed) "failed" else "ok"
            if (!store.finishCall(id,outcome,code,JSONArray(receipts.map(ToolReceipt::json)),authorizedAtReturn,trace,result.text)) {
                throw CancellationException("工具返回时执行已失效")
            }
            if (!authorizedAtReturn) throw CancellationException("工具返回前授权已变化，本轮结果未交付")
            if (!failed && action == CardAction.TABLE_RECONCILE) {
                checkedTableWrite = requireNotNull(args).optString("card") to requireNotNull(effect.cardOperation).getString("operationId")
            }
            val key = "$name/$hash/$code/" + if (failed) StaffDeliveries.digest(result.text.toByteArray()) else ""
            if (failed) {
                failures[key] = (failures[key] ?: 0) + 1
                pendingFailures += JSONObject().put("callId", id).put("tool", name)
                    .put("arguments", JSONObject(raw)).put("errorCode", code).put("result", result.text)
            } else if (successfulCalls.add("$name/$hash") || receipts.any { it !in evidence }) {
                failures.clear()
                pendingFailures.clear()
            }
            evidence.addAll(receipts)
            needsSupervision = failures.values.any { it >= 3 }
            return result
        } catch (e: CancellationException) {
            trace?.event("tool.audit.cancelled", JSONObject().put("reason", e.message.orEmpty())
                .put("executionStopped", true).put("effectStatus", "requires_receipt_check"), "cancelled")
            store.finishCall(id,"cancelled","cancelled",JSONArray(),diagnostic=trace,resultText=e.message.orEmpty()); throw e
        } catch (e: Exception) {
            trace?.failure("tool.audit.failed",e)
            if (!canRelease()) {
                store.finishCall(id,"failed","permission",JSONArray(listOfNotNull(card?.json())),diagnostic=trace,resultText=e.message.orEmpty())
                throw CancellationException("工具返回前授权已变化，本轮结果未交付")
            }
            store.finishCall(id,"failed","tool_failure",JSONArray(),diagnostic=trace,resultText=e.message.orEmpty())
            throw e
        } finally { activeCall = ""; activeOperation = ""; activeSlot = ""; card = null }
    }
}
