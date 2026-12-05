package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.platform.PlatformPaths

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy

import com.mindtravel.reduction.runtime.workspace.WorkspaceFileAccess
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAuthorization
import com.mindtravel.reduction.runtime.api.card.CardNames
import com.mindtravel.reduction.runtime.api.card.cardLifecycleActions

import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTableProtocol

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.card.cardOperation
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.io.File

/** Card effects authorize changes to the library. Imports also require a live grant to the source file. */
class WorkspaceCardPolicy(
    paths: PlatformPaths,
    private val project: String,
    root: File,
    private val settings: () -> WorkspaceDirectoryGrants,
    private val mounts: WorkspaceSourceMounts,
    protectedRoots: List<File>,
    private val permissions: () -> WorkspaceGrant = {
        WorkflowPolicy.cardGrant(project)
    }
) : WorkspaceCardAuthorization, WorkspaceFilePolicy by WorkspaceFileAccess(paths::localPath, project, root, settings, protectedRoots) {
    private val initial = permissions()

    private companion object {
        const val HANDOVER_GUIDE = "卡片用来总结和记录用户说过的事，由 personal 工作区管理和维护。这个工作区不写卡：" +
            "用户要写卡、总结或记录时，先在这里把内容整理完整，再调用一次 " +
            """{"do":{"action":"card.handover","name":"建议的完整卡名","text":"完整正文"}} 交给 personal。""" +
            "personal 读不到这个工作区的文件，所以 text 要自带全部内容。不需要卡片权限，也不要先试别的写卡操作。" +
            "调用成功只表示材料已交出，卡片要等 personal 写成，由它自己向用户报告。"
    }
    private fun roleAllows(effect: CardEffect) = effect != CardEffect.EDIT || project == "personal"
    private fun permittedEffects(grant: WorkspaceGrant) = initial.card.intersect(grant.card).filterTo(linkedSetOf()) {
        roleAllows(CardEffect.valueOf(it.uppercase()))
    }
    val bashCanMutateCards get() = enabled(CardEffect.EDIT)

    override fun cardPermissions(): JSONObject {
        val current = permissions()
        val initialNames = initial.cardNames
        val currentNames = current.cardNames
        val names = when {
            // Only personal may see the whole library by leaving cardNames out. A non-personal
            // workspace reads exactly the cards its grant names, and none when it names none.
            project != "personal" -> initialNames.orEmpty().intersect(currentNames.orEmpty())
            initialNames == null -> currentNames
            currentNames == null -> initialNames
            else -> initialNames.intersect(currentNames)
        }
        val effects = permittedEffects(current)
        return initial.copy(card = effects, cardNames = names, denyTools = initial.denyTools + current.denyTools).cardPermissions()
    }

    private fun namesAllow(grant: WorkspaceGrant, name: String): Boolean {
        val names = grant.cardNames
        return if (project == "personal") names == null || name in names else names?.contains(name) == true
    }

    private fun allowed(effect: CardEffect, name: String): Boolean {
        val action = effect.name.lowercase()
        val current = permissions()
        return roleAllows(effect) && namesAllow(initial, name) && namesAllow(current, name) &&
            initial.permits(action, name) && current.permits(action, name)
    }

    /** The tool is usable when the workspace may read cards or may hand material to personal. */
    override fun enabled() = mayHandOver() || enabled(CardEffect.READ)

    /**
     * Handing material over touches no card, so it needs no card grant: every workspace other
     * than personal may do it unless the card tool itself is denied there.
     */
    private fun mayHandOver() = project != "personal" && initial.permitsTool("card") && permissions().permitsTool("card")

    fun enabled(effect: CardEffect): Boolean {
        if (!roleAllows(effect)) return false
        val current = permissions()
        if (!initial.permitsTool("card") || !current.permitsTool("card") || "read" !in initial.card || "read" !in current.card) return false
        val action = effect.name.lowercase()
        if (action !in initial.card || action !in current.card) return false
        val names = initial.cardNames ?: current.cardNames ?: return true
        return names.any { initial.permits(action, it) && current.permits(action, it) }
    }

    fun canEdit(name: String) = allowed(CardEffect.READ, name) && allowed(CardEffect.EDIT, name)

    override fun requireRead(name: String) = requireCard(CardEffect.READ, name)
    override fun requireEdit(name: String) { requireRead(name); requireCard(CardEffect.EDIT,name) }
    override fun requireDelivery(name: String) { requireRead(name); requireCard(CardEffect.DELIVER,name) }

    private fun requireCard(effect: CardEffect, raw: String) {
        if (!roleAllows(effect)) throw ToolProblem("permission", "只有 personal 工作区的 Orchestrator 和 Worker 可以写入卡片")
        val title = CardNames.cleanName(raw) ?: throw IllegalArgumentException("需要有效的卡名")
        if (!allowed(effect, title)) throw ToolProblem("permission", "工作区没有对该卡执行此动作的权限")
    }

    /** Handing material to personal is delivery, not a write, and its suggested card need not exist yet. */
    private fun requireHandover() {
        if (!mayHandOver()) throw ToolProblem("permission", "工作区没有交付写卡材料的权限")
    }

    override fun declaration(spec: ToolSpec): ToolSpec {
        val grant = permissions()
        val effects = permittedEffects(grant)
        val namesLimited = project != "personal" || initial.cardNames != null || grant.cardNames != null
        val visibleFields = CardAction.entries
            .filter { if (it == CardAction.HANDOVER) mayHandOver()
                      else it.effect.name.lowercase() in effects && !(namesLimited && it == CardAction.LIST) }
            .flatMap { it.modelArguments() }.toSet()
        val editable = "edit" in effects
        val actions = if (editable) cardLifecycleActions.toList()+"block.move"+CardTableProtocol.actions else
            (if ("read" in effects) listOf(CardTableProtocol.query,CardTableProtocol.describe) else emptyList()) +
                (if (mayHandOver()) listOf(CardAction.HANDOVER.field) else emptyList())
        val doFields = spec.parameters.map { param ->
            if (param.name != "do") return@map param
            val fields = param.fields.filter { it.name in visibleFields }.map { field ->
                when {
                    !editable && field.name=="action" -> field.copy(description="table.reconcile 按 operationId 查询本卡表格提交回执；table.range.describe 核对当前选区。")
                    !editable && field.name=="source" -> field.copy(description="传 true 读取完整 CARD 正文及版本。",otherTypes=emptyList())
                    else -> field
                }
            }
            CardTableProtocol.project(param.copy(fields=fields),actions)
        }
        val guide = if (editable && doFields.any { it.name=="do" && it.fields.any { field -> field.name=="tableRef" } })
            """编辑表格先调用 {"card":"卡片ID","do":{"blocks":true}}。若刚读过源码，直接用 tableDirectory。下一次调用应写入：单格用 table.cell.replace，多格用 table.cells.replace；复制表格的 revision、tableRef、cellRef 和原值 old。相同的读取不提供新信息。""" + "\n"
            else ""
        // A workspace that only hands material over is shown that one call, not the CARD editing guide.
        val handover = if (mayHandOver()) HANDOVER_GUIDE + "\n" else ""
        return spec.copy(parameters = doFields, description = handover + guide + (if (effects.isEmpty()) "" else spec.description) +
            "\n本次卡片权限：" + cardPermissions() +
            "。personal 的 cardNames 为 null 时卡名不限；其他工作区只读写 cardNames 中列出的完整卡名，没有列出时什么也不读。新建卡也必须满足此范围。")
    }

    override fun authorizeArguments(arguments: JSONObject) { check(arguments) }

    fun check(args: JSONObject, name: String = args.optString("card")): File? {
        val op = cardOperation(args) ?: JSONObject().put("source", true)
        val action = CardAction.decode(op)
        if (action == CardAction.HANDOVER) {
            requireHandover()
            return null
        }
        if (action == CardAction.LIST) {
            // Only personal may list the shared library; a non-personal workspace sees just named cards.
            if (!enabled() || project != "personal" || initial.cardNames != null || permissions().cardNames != null)
                throw ToolProblem("permission", "按名授权的工作区不能列出整个卡库")
            return null
        }
        requireCard(CardEffect.READ, name)
        requireCard(action.effect, name)
        if (action == CardAction.RENAME) requireCard(CardEffect.EDIT, op.getString("rename"))
        return when (action) {
            CardAction.ATTACH -> requireFile(File(op.getString("attach")))
            CardAction.MEDIA -> {
                val media = op.getString("media")
                val file = File(media)
                if (file.isAbsolute || Regex("""^[A-Za-z]:[\\/].*""").matches(media)) requireFile(file) else null
            }
            CardAction.IMPORT, CardAction.IMPORT_MARKDOWN -> {
                val folder = if (op.has("source")) op.getString("source") else {
                    mounts.folderNames().filter { name.startsWith("$it/") }
                        .maxByOrNull(String::length) ?: throw IllegalArgumentException("请指定 source 卡片目录")
                }
                requireFile(mounts.resolve(folder, op.getString(action.field), settings()))
            }
            else -> null
        }
    }
}
