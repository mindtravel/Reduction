package com.mindtravel.reduction.plugin.harness.legacy.host.management

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOutcome
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceQuestions
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Chief task/question management core. Every entry point is an explicit host call: the caller
 * supplies its own authorization, the host freezes a selection, and each resource owner decides
 * its own transaction. The coordinator never claims that tickets.sqlite3 and work-orders.sqlite3
 * commit together.
 */
class TaskManager internal constructor(
    private val store: ChiefTickets,
    private val orders: WorkOrders,
    private val journal: ManagementJournal,
    private val onTaskChanged: (String) -> Unit = {},
    private val onCancellationRequested: (String) -> Unit = {}
) {
    private val inbox = WorkspaceQuestions(store, orders)

    fun list(authorization: ManagementAuthorization, request: TaskListRequest = TaskListRequest()): ManagementListPage {
        require(authorization.permits(ManagementCapability.LIST)) { "没有任务列表权限" }
        val view = request.view.lowercase()
        require(view in setOf("all", "pending", "archived")) { "未知视图：${request.view}" }
        val limit = request.limit.coerceIn(1, 200)
        val entries = mutableListOf<ListEntry>()
        if (ManagementTargetKind.TASK in request.kinds)
            entries += taskEntries(authorization, request.project)
        if (ManagementTargetKind.ORDER in request.kinds)
            entries += orderEntries(authorization, request.project)
        if (ManagementTargetKind.QUESTION in request.kinds)
            entries += questionEntries(authorization, request.project)
        val filtered = entries.filter { entry ->
            when (view) {
                "archived" -> entry.archived
                "pending" -> !entry.archived && when (entry.target.kind) {
                    ManagementTargetKind.TASK -> entry.status in setOf("queued", "running", "paused")
                    ManagementTargetKind.ORDER -> entry.status != "已验收"
                    ManagementTargetKind.QUESTION -> true
                }
                else -> true
            }
        }.sortedBy { it.sortKey }
        val afterCursor = request.cursor?.let { cursor ->
            val last = String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
            filtered.filter { it.sortKey > last }
        } ?: filtered
        val page = afterCursor.take(limit)
        val next = if (afterCursor.size > page.size) encodeCursor(page.last().sortKey) else null
        return ManagementListPage(JSONArray(page.map { it.toJson(authorization) }), next, filtered.size)
    }

    fun read(authorization: ManagementAuthorization, target: ManagementTarget): JSONObject {
        require(authorization.permits(ManagementCapability.READ)) { "没有任务读取权限" }
        require(authorization.covers(target)) { "管理对象不在当前授权范围" }
        return when (target.kind) {
            ManagementTargetKind.TASK -> readTask(authorization, target)
            ManagementTargetKind.ORDER -> readOrder(target)
            ManagementTargetKind.QUESTION -> readQuestion(authorization, target)
        }
    }

    /** Freeze the exact selection. New questions never enter a previously prepared batch. */
    fun prepare(authorization: ManagementAuthorization, command: ManageCommand): OperationView {
        require(authorization.permits(ManagementCapability.MANAGE)) { "没有任务管理权限" }
        require(command.operationId.isNotBlank()) { "缺少操作编号" }
        require(command.targets.isNotEmpty()) { "没有选中任何管理对象" }
        require(authorization.approves(command.action)) { "没有该管理动作权限" }
        val targetKeys = command.targets.map { it.key }
        require(targetKeys.distinct().size == targetKeys.size) { "目标引用重复" }
        val keepKeys = command.keep.map { it.key }
        require(keepKeys.distinct().size == keepKeys.size) { "保留引用重复" }
        require(targetKeys.none { it in keepKeys }) { "同一对象不能同时保留并执行" }
        require(command.targets.none { it.id == "management:${command.operationId}" }) { "管理批次不能选中自身" }
        val management = TaskManagement(command.operationId, command.action, authorization,
            command.targets, command.keep, command.parameters)
        val snapshot = management.snapshot()
        val digest = snapshot.digest()
        // A retry reads the frozen plan; a different plan under the same ID is a conflict.
        val existing = journal.operation(command.operationId)
        if (existing != null) {
            if (existing.action != command.action.wire || existing.digest != digest)
                throw ManagementConflictException("同一操作编号已用于不同的动作、参数或目标")
            return view(existing.operationId)
        }
        for (target in command.targets) validatePreparedTarget(authorization, command.action, target)
        for (target in command.keep) require(authorization.covers(target)) { "保留对象不在当前授权范围" }
        val operation = journal.persist(snapshot)
        return view(operation.operationId)
    }

    /** Apply the frozen plan. A previously stopped operation is not continued implicitly. */
    fun apply(authorization: ManagementAuthorization, operationId: String): OperationView {
        require(authorization.permits(ManagementCapability.MANAGE)) { "没有任务管理权限" }
        return runApply(authorization, operationId, resumed = false)
    }

    /** Explicitly continue the same plan after a user stop and a fresh authorization check. */
    fun resume(authorization: ManagementAuthorization, operationId: String): OperationView {
        require(authorization.permits(ManagementCapability.MANAGE)) { "没有任务管理权限" }
        val operation = journal.operation(operationId) ?: throw ManagementConflictException("找不到管理操作 $operationId")
        if (operation.state in setOf(OperationState.SETTLED, OperationState.REJECTED)) return view(operationId)
        val snapshot = SelectionSnapshot.fromJson(JSONObject(operation.snapshot))
        for (target in snapshot.targets)
            require(authorization.allows(snapshot.action, target)) { "恢复时的授权不再覆盖原目标" }
        journal.clearStop(operationId)
        return runApply(authorization, operationId, resumed = true)
    }

    /** Persist stop intent. Items already committed remain visible; no later item starts. */
    fun stop(authorization: ManagementAuthorization, operationId: String, reason: String = "user_stop"): OperationView {
        require(authorization.permits(ManagementCapability.MANAGE)) { "没有任务管理权限" }
        val operation = journal.operation(operationId) ?: throw ManagementConflictException("找不到管理操作 $operationId")
        require(authorization.approves(ManagementAction.parse(operation.action))) { "没有该管理动作权限" }
        journal.requestStop(operationId, reason.ifBlank { "user_stop" })
        return view(operationId)
    }

    fun operation(authorization: ManagementAuthorization, operationId: String): OperationView {
        require(authorization.permits(ManagementCapability.OPERATION)) { "没有管理回执读取权限" }
        val operation = journal.operation(operationId) ?: throw ManagementConflictException("找不到管理操作 $operationId")
        val action = ManagementAction.parse(operation.action)
        require(authorization.approves(action)) { "没有该管理动作权限" }
        val snapshot = SelectionSnapshot.fromJson(JSONObject(operation.snapshot))
        require(snapshot.targets.all(authorization::covers)) { "原管理目标超出当前读取范围" }
        reconcileOwnerReceipts(authorization, operationId, snapshot, action)
        settleIfComplete(operationId, snapshot)
        return view(operationId)
    }

    private fun runApply(authorization: ManagementAuthorization, operationId: String, resumed: Boolean): OperationView {
        val operation = journal.operation(operationId) ?: throw ManagementConflictException("找不到管理操作 $operationId")
        val action = ManagementAction.parse(operation.action)
        require(authorization.approves(action)) { "没有该管理动作权限" }
        if (!resumed && operation.state == OperationState.PAUSED) return view(operationId)
        if (!resumed && operation.state in setOf(OperationState.SETTLED, OperationState.REJECTED)) return view(operationId)
        val snapshot = SelectionSnapshot.fromJson(JSONObject(operation.snapshot))
        journal.setState(operationId, OperationState.APPLYING)
        reconcileOwnerReceipts(authorization, operationId, snapshot, action)
        for ((ordinal, target) in snapshot.targets.withIndex()) {
            val stop = journal.stopReason(operationId)
            if (stop != null) {
                journal.setState(operationId, OperationState.PAUSED, stop)
                return view(operationId)
            }
            if (!authorization.allows(action, target)) {
                journal.setState(operationId, OperationState.PAUSED, "authorization_changed")
                return view(operationId)
            }
            if (journal.item(operationId, target.key)?.receipt != null) continue
            val reconciled = ownerReceipt(authorization, operationId, target, action)
            if (reconciled != null) {
                journal.saveItem(ordinal, reconciled)
                continue
            }
            val receipt = try {
                executeAction(authorization, operationId, snapshot, target, action)
            } catch (stale: ManagementStaleException) {
                failedReceipt(operationId, target, action, ReceiptResult.STALE, stale.message.orEmpty())
            } catch (denied: ManagementDeniedException) {
                failedReceipt(operationId, target, action, ReceiptResult.DENIED, denied.message.orEmpty())
            } catch (error: Exception) {
                failedReceipt(operationId, target, action, ReceiptResult.FAILED,
                    error.message?.take(400) ?: error.javaClass.simpleName)
            }
            journal.saveItem(ordinal, receipt)
            runCatching {
                journal.enqueueNotification(operationId, target.key, "management.item.settled", receipt.toJson())
            }
        }
        val stop = journal.stopReason(operationId)
        if (!settleIfComplete(operationId, snapshot)) {
            if (stop != null) journal.setState(operationId, OperationState.PAUSED, stop)
            else journal.setState(operationId, OperationState.RECONCILING)
        }
        return view(operationId)
    }

    private fun reconcileOwnerReceipts(authorization: ManagementAuthorization, operationId: String,
                                       snapshot: SelectionSnapshot, action: ManagementAction) {
        journal.reconcile(operationId) { target ->
            if (!authorization.covers(target)) null
            else ownerReceipt(authorization, operationId, target, action)
        }
    }

    private fun settleIfComplete(operationId: String, snapshot: SelectionSnapshot): Boolean {
        val receipts = journal.items(operationId).map { it.targetKey }.toSet()
        if (snapshot.targets.all { it.key in receipts }) {
            journal.setState(operationId, OperationState.SETTLED)
            return true
        }
        return false
    }

    private fun executeAction(authorization: ManagementAuthorization, operationId: String,
                              snapshot: SelectionSnapshot, target: ManagementTarget,
                              action: ManagementAction): ItemReceipt = when (action) {
        ManagementAction.QUESTION_ARCHIVE -> archiveQuestion(operationId, target)
        ManagementAction.QUESTION_RESTORE -> restoreQuestion(operationId, target)
        ManagementAction.TASK_CANCEL -> cancelTask(authorization, operationId, target)
        ManagementAction.TASK_RESUME -> resumeTask(authorization, operationId, target)
        ManagementAction.TASK_ARCHIVE -> archiveTask(authorization, operationId, target)
    }

    private fun archiveQuestion(operationId: String, target: ManagementTarget): ItemReceipt {
        val live = pendingTarget(target.project, target.scope).firstOrNull { it.id == target.id } ?: throw ManagementStaleException("该问题已不是当前待答")
        if (live.version != target.version) throw ManagementStaleException("问题版本已变化")
        if (live.questionKind != "input") throw ManagementDeniedException("只有普通待答可以归档")
        val mutation = orders.archiveQuestion(
            version = live.id, project = live.project,
            item = live.ownerRef.orEmpty(), sourceVersion = live.sourceVersion ?: live.id,
            scope = live.scope, kind = live.questionKind ?: "input", prompt = live.prompt,
            owner = live.owner, ownerRef = live.ownerRef.orEmpty(),
            operationId = operationId, targetKey = target.key, expectedVersion = target.version
        )
        return receiptFromQuestion(operationId, target, ManagementAction.QUESTION_ARCHIVE, mutation.receipt)
    }

    private fun restoreQuestion(operationId: String, target: ManagementTarget): ItemReceipt {
        val record = orders.archivedRecord(target.id) ?: throw ManagementStaleException("该问题不在归档中")
        if (record.project != target.project) throw ManagementStaleException("归档问题属于其他工作区")
        if (record.scope.isNotEmpty() && record.scope != target.scope) throw ManagementStaleException("归档问题属于其他范围")
        val live = stillLive(target)
        if (!live) throw ManagementDeniedException("问题已被回答、替换或不再有效，不能恢复")
        val mutation = orders.restoreQuestion(
            version = record.version, project = record.project, item = record.item,
            sourceVersion = record.source, scope = record.scope.ifEmpty { target.scope },
            kind = record.kind.ifEmpty { target.questionKind ?: "input" }, prompt = record.prompt,
            owner = record.owner.ifEmpty { target.owner }, ownerRef = record.ownerRef.ifEmpty { target.ownerRef.orEmpty() },
            operationId = operationId, targetKey = target.key, expectedVersion = target.version,
            stillValid = live
        )
        return receiptFromQuestion(operationId, target, ManagementAction.QUESTION_RESTORE, mutation.receipt)
    }

    private fun cancelTask(authorization: ManagementAuthorization, operationId: String,
                           target: ManagementTarget): ItemReceipt {
        val current = store.detail(target.id)
        checkTaskScope(current, target)
        val cancellation = current.optJSONObject("cancellation")
        val sameTarget = cancellation != null && cancellation.optInt("targetEpoch", -1) == target.epoch
        if (current.getString("status") == "cancelled" && sameTarget) {
            val facts = cancellationFacts(cancellation, current)
            return cancellationReceipt(operationId, target, ReceiptResult.ALREADY_APPLIED, facts,
                current.optLong("updated").toString(), "owner_receipt", cancellation.optLong("requestedAt"))
        }
        if (current.getString("status") !in setOf("queued", "running", "paused"))
            return failedReceipt(operationId, target, ManagementAction.TASK_CANCEL, ReceiptResult.DENIED, "工单已结束")
        if (target.epoch != current.optInt("epoch"))
            return failedReceipt(operationId, target, ManagementAction.TASK_CANCEL, ReceiptResult.STALE, "执行代次已变化")
        try {
            store.requestCancellation(target.id) { ticket ->
                if (!authorization.allows(ManagementAction.TASK_CANCEL, target))
                    throw ManagementDeniedException("取消授权已变化")
                checkTaskScope(ticket, target)
                if (ticket.optInt("epoch") != target.epoch) throw ManagementStaleException("执行代次已变化")
                if (ticket.getString("status") !in setOf("queued", "running", "paused"))
                    throw ManagementStaleException("工单已结束")
            }
        } catch (stale: ManagementStaleException) {
            return failedReceipt(operationId, target, ManagementAction.TASK_CANCEL, ReceiptResult.STALE, stale.message.orEmpty())
        } catch (denied: ManagementDeniedException) {
            return failedReceipt(operationId, target, ManagementAction.TASK_CANCEL, ReceiptResult.DENIED, denied.message.orEmpty())
        }
        onCancellationRequested(target.id)
        val after = store.detail(target.id)
        val observed = after.optJSONObject("cancellation")
        val facts = cancellationFacts(observed, after)
        return cancellationReceipt(operationId, target, ReceiptResult.APPLIED, facts,
            after.optLong("updated").toString(), "cancellation_requested", observed?.optLong("requestedAt"))
    }

    private fun resumeTask(authorization: ManagementAuthorization, operationId: String,
                           target: ManagementTarget): ItemReceipt {
        val current = store.detail(target.id)
        checkTaskScope(current, target)
        if (current.getString("status") != "paused")
            return failedReceipt(operationId, target, ManagementAction.TASK_RESUME, ReceiptResult.DENIED, "只有暂停的工单可以继续")
        if (current.optInt("epoch") != target.epoch || current.optLong("updated").toString() != target.version)
            return failedReceipt(operationId, target, ManagementAction.TASK_RESUME, ReceiptResult.STALE, "工单版本或执行代次已变化")
        return try {
            store.update(target.id) { ticket ->
                checkTaskScope(ticket, target)
                check(authorization.allows(ManagementAction.TASK_RESUME, target)) { "继续授权已变化" }
                check(ticket.getString("status") == "paused") { "工单状态已变化" }
                check(ticket.optInt("epoch") == target.epoch) { "执行代次已变化" }
                check(ticket.optLong("updated").toString() == target.version) { "工单版本已变化" }
                ticket.put("networkRetries", 0).put("status", "queued").put("phase", "已重新排队").remove("error")
                ticket.remove("userQuestion")
                ticket.remove("questionSource")
                ticket.remove("failedPhase")
                ticket.remove("failureKind")
                marker(ticket, "managementResumes").put(operationId, JSONObject()
                    .put("targetKey", target.key).put("inputVersion", target.version)
                    .put("requestedAt", System.currentTimeMillis()))
            }
            onTaskChanged(target.id)
            val after = store.detail(target.id)
            ItemReceipt(operationId, target.key, target, ManagementAction.TASK_RESUME, target.version,
                after.optLong("updated").toString(), ReceiptResult.APPLIED, detail = "resumed",
                at = System.currentTimeMillis())
        } catch (error: IllegalStateException) {
            failedReceipt(operationId, target, ManagementAction.TASK_RESUME, ReceiptResult.DENIED,
                error.message?.take(400).orEmpty())
        } catch (error: IllegalArgumentException) {
            failedReceipt(operationId, target, ManagementAction.TASK_RESUME, ReceiptResult.DENIED,
                error.message?.take(400).orEmpty())
        }
    }

    private fun archiveTask(authorization: ManagementAuthorization, operationId: String,
                            target: ManagementTarget): ItemReceipt {
        val current = store.detail(target.id)
        checkTaskScope(current, target)
        if (current.getString("status") !in setOf("done", "cancelled"))
            return failedReceipt(operationId, target, ManagementAction.TASK_ARCHIVE, ReceiptResult.DENIED, "活动执行或未结束任务不能归档")
        if (current.optLong("updated").toString() != target.version)
            return failedReceipt(operationId, target, ManagementAction.TASK_ARCHIVE, ReceiptResult.STALE, "工单版本已变化")
        return try {
            store.update(target.id) { ticket ->
                checkTaskScope(ticket, target)
                check(authorization.allows(ManagementAction.TASK_ARCHIVE, target)) { "归档授权已变化" }
                check(ticket.getString("status") in setOf("done", "cancelled")) { "工单状态已变化" }
                check(ticket.optLong("updated").toString() == target.version) { "工单版本已变化" }
                marker(ticket, "managementArchives").put(operationId, JSONObject()
                    .put("targetKey", target.key).put("inputVersion", target.version)
                    .put("archivedAt", System.currentTimeMillis()))
            }
            val after = store.detail(target.id)
            ItemReceipt(operationId, target.key, target, ManagementAction.TASK_ARCHIVE, target.version,
                after.optLong("updated").toString(), ReceiptResult.APPLIED, detail = "archived",
                at = System.currentTimeMillis())
        } catch (error: IllegalStateException) {
            failedReceipt(operationId, target, ManagementAction.TASK_ARCHIVE, ReceiptResult.DENIED,
                error.message?.take(400).orEmpty())
        } catch (error: IllegalArgumentException) {
            failedReceipt(operationId, target, ManagementAction.TASK_ARCHIVE, ReceiptResult.DENIED,
                error.message?.take(400).orEmpty())
        }
    }

    private fun ownerReceipt(authorization: ManagementAuthorization, operationId: String,
                             target: ManagementTarget, action: ManagementAction): ItemReceipt? {
        return when (action) {
            ManagementAction.QUESTION_ARCHIVE, ManagementAction.QUESTION_RESTORE ->
                orders.questionManagementReceipt(operationId, target.key)
                    ?.let { receiptFromQuestion(operationId, target, action, it) }
            ManagementAction.TASK_RESUME, ManagementAction.TASK_ARCHIVE -> {
                val ticket = runCatching { store.detail(target.id) }.getOrNull() ?: return null
                val markers = ticket.optJSONObject(if (action == ManagementAction.TASK_RESUME) "managementResumes" else "managementArchives")
                markers?.optJSONObject(operationId)?.let { marker ->
                    ItemReceipt(operationId, target.key, target, action, target.version,
                        marker.optString("committedVersion").takeIf(String::isNotEmpty)
                            ?: marker.optString("inputVersion").takeIf(String::isNotEmpty),
                        ReceiptResult.ALREADY_APPLIED, detail = "owner_receipt",
                        at = marker.optLong("archivedAt", marker.optLong("requestedAt", 0L)))
                }
            }
            ManagementAction.TASK_CANCEL -> {
                val ticket = runCatching { store.detail(target.id) }.getOrNull() ?: return null
                val cancellation = ticket.optJSONObject("cancellation") ?: return null
                if (cancellation.optInt("targetEpoch", -1) != (target.epoch ?: -1)) return null
                val facts = cancellationFacts(cancellation, ticket)
                cancellationReceipt(operationId, target, ReceiptResult.ALREADY_APPLIED, facts,
                    ticket.optLong("updated").toString(), "owner_receipt", cancellation.optLong("requestedAt"))
            }
        }
    }

    private fun validatePreparedTarget(authorization: ManagementAuthorization, action: ManagementAction,
                                       target: ManagementTarget) {
        require(authorization.allows(action, target)) { "目标不在当前授权范围或缺少动作权限" }
        when (action) {
            ManagementAction.QUESTION_ARCHIVE -> {
                val live = pendingTarget(target.project, target.scope).firstOrNull { it.id == target.id }
                    ?: throw ManagementStaleException("该问题已不是当前待答")
                if (live.version != target.version) throw ManagementStaleException("问题版本已变化")
                if (live.questionKind != "input") throw ManagementDeniedException("只有普通待答可以归档")
            }
            ManagementAction.QUESTION_RESTORE -> {
                val record = orders.archivedRecord(target.id) ?: throw ManagementStaleException("该问题不在归档中")
                if (record.project != target.project) throw ManagementStaleException("归档问题属于其他工作区")
                if (record.active && !stillLive(target))
                    throw ManagementStaleException("问题的当前版本已变化或已被回答")
            }
            ManagementAction.TASK_CANCEL -> {
                val ticket = store.detail(target.id)
                checkTaskScope(ticket, target)
                val cancellation = ticket.optJSONObject("cancellation")
                val already = ticket.getString("status") == "cancelled" && cancellation != null &&
                    cancellation.optInt("targetEpoch", -1) == target.epoch
                if (!already) {
                    if (ticket.getString("status") !in setOf("queued", "running", "paused"))
                        throw ManagementStaleException("工单已结束")
                    if (ticket.optInt("epoch") != target.epoch)
                        throw ManagementStaleException("执行代次已变化")
                }
            }
            ManagementAction.TASK_RESUME -> {
                val ticket = store.detail(target.id)
                checkTaskScope(ticket, target)
                if (ticket.getString("status") != "paused") throw ManagementStaleException("只有暂停的工单可以继续")
                if (ticket.optInt("epoch") != target.epoch || ticket.optLong("updated").toString() != target.version)
                    throw ManagementStaleException("工单版本或执行代次已变化")
            }
            ManagementAction.TASK_ARCHIVE -> {
                val ticket = store.detail(target.id)
                checkTaskScope(ticket, target)
                if (ticket.getString("status") !in setOf("done", "cancelled"))
                    throw ManagementDeniedException("活动执行或未结束任务不能归档")
                if (ticket.optLong("updated").toString() != target.version)
                    throw ManagementStaleException("工单版本已变化")
            }
        }
    }

    private fun taskEntries(authorization: ManagementAuthorization, projectFilter: String?): List<ListEntry> {
        val entries = mutableListOf<ListEntry>()
        for ((project, scope) in bindings(authorization, projectFilter)) {
            val tickets = store.summaries(project, scope)
            for (summary in tickets.objects()) {
                val id = summary.getString("id")
                val detail = runCatching { store.detail(id) }.getOrNull() ?: continue
                if (detail.getString("project") != project || detail.optString("root") != scope) continue
                val target = ManagementTarget(
                    kind = ManagementTargetKind.TASK, owner = "ticket", project = project, scope = scope,
                    id = id, version = detail.optLong("updated").toString(), epoch = detail.optInt("epoch"),
                    label = detail.optString("goal"), createdAt = detail.optLong("updated")
                )
                val archived = (detail.optJSONObject("managementArchives")?.length() ?: 0) > 0
                entries += ListEntry(target, detail.getString("status"), archived, detail.optLong("updated"))
            }
        }
        return entries
    }

    private fun orderEntries(authorization: ManagementAuthorization, projectFilter: String?): List<ListEntry> {
        val entries = mutableListOf<ListEntry>()
        for ((project, scope) in bindings(authorization, projectFilter)) {
            for (row in orders.rows(project)) {
                val target = ManagementTarget(
                    kind = ManagementTargetKind.ORDER, owner = "orders", project = project, scope = scope,
                    id = row.getString("id"), version = row.optLong("updated").toString(),
                    label = row.optString("title"), createdAt = row.optLong("updated")
                )
                entries += ListEntry(target, row.optString("status"), archived = false, row.optLong("updated"))
            }
        }
        return entries
    }

    private fun questionEntries(authorization: ManagementAuthorization, projectFilter: String?): List<ListEntry> {
        val entries = mutableListOf<ListEntry>()
        for ((project, scope) in bindings(authorization, projectFilter))
            for (target in pendingTarget(project, scope))
                entries += ListEntry(target, "pending", archived = false, target.createdAt)
        if (authorization.global && (projectFilter == null || projectFilter.isEmpty()))
            for (target in pendingTarget("", ""))
                entries += ListEntry(target, "pending", archived = false, target.createdAt)
        val archived = orders.archivedQuestions(projectFilter).mapNotNull { record ->
            val scope = record.scope.ifBlank {
                authorization.bindings[record.project]?.singleOrNull().orEmpty()
            }
            if (!authorization.covers(record.project, scope)) return@mapNotNull null
            val target = ManagementTarget(
                kind = ManagementTargetKind.QUESTION,
                owner = record.owner.ifBlank { "orders" }, project = record.project, scope = scope,
                id = record.version, version = record.version, sourceVersion = record.source,
                questionKind = record.kind.ifBlank { "input" }, ownerRef = record.ownerRef.ifBlank { null },
                label = record.prompt.take(80), prompt = record.prompt, createdAt = record.at
            )
            ListEntry(target, "archived", archived = true, record.at)
        }
        return entries + archived
    }

    private fun bindings(authorization: ManagementAuthorization, projectFilter: String?): List<Pair<String, String>> =
        authorization.bindings.toSortedMap().flatMap { (project, scopes) ->
            if (projectFilter != null && project != projectFilter) emptyList()
            else scopes.sorted().map { project to it }
        }

    private fun pendingTarget(project: String, scope: String): List<ManagementTarget> {
        val targets = mutableListOf<ManagementTarget>()
        for (question in orders.pendingQuestions(project, scope)) {
            targets += ManagementTarget(
                kind = ManagementTargetKind.QUESTION, owner = "orders", project = project, scope = scope,
                id = question.getString("version"), version = question.getString("version"),
                sourceVersion = question.getString("version"), questionKind = "input",
                ownerRef = question.optString("order"), label = question.optString("title").take(80),
                prompt = question.optString("text")
            )
        }
        val tickets = store.summaries(project, scope)
        inbox.executionQuestions(project, scope, tickets, includeSource = true, includeOriginal = false) { _, question ->
            val kind = question.optString("kind", "input")
            val subject = question.optString("subject")
            targets += ManagementTarget(
                kind = ManagementTargetKind.QUESTION,
                owner = if (subject == "chief") "ticket" else "order",
                project = project, scope = scope,
                id = question.getString("version"), version = question.getString("version"),
                sourceVersion = question.optString("sourceVersion").takeIf(String::isNotBlank),
                questionKind = kind, ownerRef = question.optString("order"),
                label = question.optString("title").take(80), prompt = question.optString("text")
            )
        }
        return targets
    }

    private fun stillLive(target: ManagementTarget): Boolean = when (target.owner) {
        "orders" -> orders.directQuestionLive(target.id, target.project, target.scope)
        "ticket" -> ticketQuestionVersion(target) == target.id
        "order" -> orderInputQuestionVersions(target).contains(target.id)
        else -> false
    }

    private fun ticketQuestionVersion(target: ManagementTarget): String? {
        val id = target.ownerRef ?: return null
        val ticket = runCatching { store.detail(id) }.getOrNull() ?: return null
        if (ticket.getString("project") != target.project || ticket.optString("root") != target.scope) return null
        val prompt = ChiefOutcome.userQuestion(ticket).takeIf(String::isNotBlank) ?: return null
        if (ticket.getString("id") in store.resolvedInputTickets(target.project, target.scope)) return null
        val source = StaffDeliveries.digest(JSONArray(listOf(target.project, target.scope, ticket.getString("id"),
            ticket.optLong("updated"), prompt)).toString().toByteArray())
        val text = orders.wording(source)?.takeIf { it.kind == "input" }?.text?.takeIf(String::isNotBlank) ?: prompt
        return StaffDeliveries.digest(JSONArray(listOf(source, "input", text)).toString().toByteArray())
    }

    private fun orderInputQuestionVersions(target: ManagementTarget): Set<String> {
        val orderId = target.ownerRef ?: return emptySet()
        val tickets = store.summaries(target.project, target.scope)
        val linked = tickets.objects().filterNot { it.has("supersededBy") }.groupBy { it.optString("orderId") }
        val resolved = store.resolvedInputTickets(target.project, target.scope)
        fun input(job: JSONObject?): String {
            if (job == null || !job.has("userQuestion") || job.getString("id") in resolved) return ""
            return ChiefOutcome.userQuestion(store.detail(job.getString("id")))
        }
        val order = orders.rows(target.project).singleOrNull { it.getString("id") == orderId } ?: return emptySet()
        val jobs = linked[orderId].orEmpty()
        val latest = jobs.maxByOrNull { it.getLong("updated") }
        if (order.getString("status") == "已验收" || jobs.any { it.getString("status") in setOf("queued", "running") })
            return emptySet()
        val delivery = store.orderDelivery(target.project, target.scope, orderId, order.getString("title"))
        if (delivery?.optJSONObject("review")?.optString("decision") == "accepted") return emptySet()
        val question = input(latest)
        val review = question.isEmpty() && delivery?.optBoolean("canReview") == true
        if (!review && question.isEmpty()) return emptySet()
        if (review) return emptySet()
        val evidence = orders.reviewEvidence(orderId, target.scope, null).getJSONArray("items").optJSONObject(0)
        val version = StaffDeliveries.digest(JSONArray(listOf(target.project, target.scope, orderId,
            delivery?.optString("revision").orEmpty(), latest?.optLong("updated") ?: 0,
            evidence?.optLong("at") ?: 0, false)).toString().toByteArray())
        val text = orders.wording(version)?.takeIf { it.kind == "input" }?.text?.takeIf(String::isNotBlank) ?: question
        return setOf(StaffDeliveries.digest(JSONArray(listOf(version, "input", text)).toString().toByteArray()))
    }

    private fun readTask(authorization: ManagementAuthorization, target: ManagementTarget): JSONObject {
        val ticket = store.detail(target.id)
        checkTaskScope(ticket, target)
        val archived = (ticket.optJSONObject("managementArchives")?.length() ?: 0) > 0
        return JSONObject().put("reference", target.toJson())
            .put("currentVersion", ticket.optLong("updated").toString())
            .put("epoch", ticket.optInt("epoch")).put("status", ticket.getString("status"))
            .put("title", ticket.optString("goal")).put("archived", archived)
            .putOpt("cancellation", ticket.optJSONObject("cancellation"))
            .put("availableActions", JSONArray(actionsFor(target, ticket.getString("status"), archived)
                .filter { authorization.allows(it, target) }.map { it.wire }))
            .put("task", ticket)
    }

    private fun readOrder(target: ManagementTarget): JSONObject {
        val record = orders.detail(target.project, target.id)
        return JSONObject().put("reference", target.toJson()).put("order", record)
            .put("availableActions", JSONArray())
    }

    private fun readQuestion(authorization: ManagementAuthorization, target: ManagementTarget): JSONObject {
        val archived = orders.archivedRecord(target.id)
        val active = archived != null && archived.active
        val live = if (active) null else pendingTarget(target.project, target.scope).firstOrNull { it.id == target.id }
        if (!active && live == null) throw ManagementStaleException("该问题已不是当前待答")
        return JSONObject().put("reference", target.toJson())
            .put("currentVersion", target.version).put("status", if (active) "archived" else "pending")
            .put("archived", active).put("text", live?.prompt ?: archived?.prompt.orEmpty())
            .put("answered", orders.answer(target.id) != null)
            .put("availableActions", JSONArray(actionsFor(target, if (active) "archived" else "pending", active)
                .filter { authorization.allows(it, target) }.map { it.wire }))
    }

    private fun actionsFor(target: ManagementTarget, status: String, archived: Boolean): List<ManagementAction> {
        val actions = mutableListOf<ManagementAction>()
        when (target.kind) {
            ManagementTargetKind.TASK -> {
                if (!archived && status in setOf("queued", "running", "paused") &&
                    target.epoch != null) {
                    actions += ManagementAction.TASK_CANCEL
                    if (status == "paused") actions += ManagementAction.TASK_RESUME
                }
                if (!archived && status in setOf("done", "cancelled")) actions += ManagementAction.TASK_ARCHIVE
            }
            ManagementTargetKind.QUESTION -> {
                if (archived) actions += ManagementAction.QUESTION_RESTORE
                else if (target.questionKind == "input") actions += ManagementAction.QUESTION_ARCHIVE
            }
            ManagementTargetKind.ORDER -> Unit
        }
        return actions
    }

    private fun receiptFromQuestion(operationId: String, target: ManagementTarget,
                                    action: ManagementAction, receipt: JSONObject): ItemReceipt =
        ItemReceipt(
            operationId = operationId, targetKey = target.key, target = target, action = action,
            inputVersion = target.version, committedVersion = receipt.optString("committedVersion").takeIf(String::isNotEmpty),
            result = ReceiptResult.parse(receipt.optString("result", "failed")),
            detail = receipt.optString("detail"), at = receipt.optLong("at", System.currentTimeMillis())
        )

    private fun cancellationReceipt(operationId: String, target: ManagementTarget, result: ReceiptResult,
                                    facts: CancellationFacts, committedVersion: String?, detail: String,
                                    at: Long?): ItemReceipt = ItemReceipt(
        operationId = operationId, targetKey = target.key, target = target, action = ManagementAction.TASK_CANCEL,
        inputVersion = target.version, committedVersion = committedVersion, result = result,
        observation = facts.observation, cancellation = facts, detail = detail,
        at = at?.takeIf { it > 0 } ?: System.currentTimeMillis()
    )

    private fun cancellationFacts(cancellation: JSONObject?, ticket: JSONObject): CancellationFacts {
        if (cancellation == null) return CancellationFacts(null, false, false, false, false, CancellationObservation.AWAITING)
        val evidence = cancellation.optJSONObject("evidence")
        val requestSubmitted = cancellation.optString("requestId").isNotBlank()
        val ownerReturned = evidence?.optBoolean("ownerReturned") == true
        val workloadStopped = evidence?.optBoolean("workloadStopObserved") == true ||
            evidence?.optBoolean("notStarted") == true || cancellation.optBoolean("stopped")
        val effectKnown = cancellation.optBoolean("effectKnown")
        val observed = cancellation.has("observedAt")
        val observation = when {
            !observed -> CancellationObservation.AWAITING
            workloadStopped && effectKnown -> CancellationObservation.STOPPED
            else -> CancellationObservation.UNKNOWN
        }
        return CancellationFacts(cancellation.optString("requestId").takeIf(String::isNotBlank), requestSubmitted,
            ownerReturned, workloadStopped, effectKnown, observation)
    }

    private fun failedReceipt(operationId: String, target: ManagementTarget, action: ManagementAction,
                              result: ReceiptResult, detail: String): ItemReceipt = ItemReceipt(
        operationId = operationId, targetKey = target.key, target = target, action = action,
        inputVersion = target.version, committedVersion = null, result = result, detail = detail,
        at = System.currentTimeMillis()
    )

    private fun view(operationId: String): OperationView {
        val operation = journal.operation(operationId) ?: throw ManagementConflictException("找不到管理操作 $operationId")
        val action = ManagementAction.parse(operation.action)
        val snapshot = SelectionSnapshot.fromJson(JSONObject(operation.snapshot))
        val items = journal.items(operationId).mapNotNull { item ->
            item.receipt?.takeIf(String::isNotBlank)?.let { ItemReceipt.fromJson(JSONObject(it)) }
        }
        val live = mutableMapOf<String, CancellationFacts>()
        if (action == ManagementAction.TASK_CANCEL) for (item in items) {
            val ticket = runCatching { store.detail(item.target.id) }.getOrNull() ?: continue
            val cancellation = ticket.optJSONObject("cancellation") ?: continue
            if (cancellation.optInt("targetEpoch", -1) != (item.target.epoch ?: -1)) continue
            live[item.targetKey] = cancellationFacts(cancellation, ticket)
        }
        return OperationView(operation.operationId, action, operation.state, snapshot.targets.size, items,
            operation.stopReason, live)
    }

    private fun checkTaskScope(ticket: JSONObject, target: ManagementTarget) {
        if (ticket.getString("project") != target.project || ticket.optString("root") != target.scope)
            throw ManagementDeniedException("工单与当前工作区不匹配")
    }

    private fun marker(ticket: JSONObject, name: String): JSONObject =
        ticket.optJSONObject(name) ?: JSONObject().also { ticket.put(name, it) }

    private fun encodeCursor(key: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8))

    private data class ListEntry(val target: ManagementTarget, val status: String, val archived: Boolean, val updated: Long) {
        val sortKey: String get() = listOf(target.kind.wire, target.project, target.scope, target.id).joinToString("\u0000")

        fun toJson(authorization: ManagementAuthorization): JSONObject = JSONObject()
            .put("reference", target.toJson()).put("kind", target.kind.wire)
            .put("title", target.label).put("status", status).put("archived", archived)
            .put("updated", updated)
            .put("availableActions", JSONArray(
                actionsForStatic(target, status, archived).filter { authorization.allows(it, target) }.map { it.wire }
            ))

        private companion object {
            fun actionsForStatic(target: ManagementTarget, status: String, archived: Boolean): List<ManagementAction> {
                val actions = mutableListOf<ManagementAction>()
                when (target.kind) {
                    ManagementTargetKind.TASK -> {
                        if (!archived && status in setOf("queued", "running", "paused") && target.epoch != null) {
                            actions += ManagementAction.TASK_CANCEL
                            if (status == "paused") actions += ManagementAction.TASK_RESUME
                        }
                        if (!archived && status in setOf("done", "cancelled")) actions += ManagementAction.TASK_ARCHIVE
                    }
                    ManagementTargetKind.QUESTION -> {
                        if (archived) actions += ManagementAction.QUESTION_RESTORE
                        else if (target.questionKind == "input") actions += ManagementAction.QUESTION_ARCHIVE
                    }
                    ManagementTargetKind.ORDER -> Unit
                }
                return actions
            }
        }
    }
}
