package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.platform.PlatformPaths

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy

import com.mindtravel.reduction.runtime.workspace.WorkspaceFileAccess
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAuthorization
import com.mindtravel.reduction.runtime.api.card.CardNames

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
    },
    writePrefix: String? = null,
    /** A harness whose bound root sits under an application directory opts in; default unchanged. */
    allowBoundOverProtected: Boolean = false,
    /**
     * The directories this tool may open right now. A caller without a ticket context must pass its
     * scope explicitly; the empty default reaches nothing.
     */
    roots: () -> List<Pair<java.nio.file.Path, Boolean>> = { emptyList() },
    /** The authorized folders that invalidate the binding when they change; defaults to [roots]. */
    bindingRoots: (() -> List<Pair<java.nio.file.Path, Boolean>>)? = null,
    /** Ticket-owned scratch paths reachable even under a protected application directory. */
    scratchRoots: () -> List<java.nio.file.Path> = { emptyList() }
) : WorkspaceCardAuthorization, WorkspaceFilePolicy by WorkspaceFileAccess(paths::localPath, project, root, settings, protectedRoots,
    roots = roots, bindingRoots = bindingRoots ?: roots, scratchRoots = scratchRoots,
    allowBoundOverProtected = allowBoundOverProtected) {

    private val initial = permissions()

    /**
     * A plain folder prefix handed in by the caller. Writes are limited to this folder and its
     * descendants; reads are never limited. Null keeps today's unrestricted write scope.
     */
    private val writePrefix = writePrefix?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty)

    private fun withinWritePrefix(path: String): Boolean {
        val prefix = this.writePrefix ?: return true
        // A name prefix is not a folder boundary: "工作" must not admit "工作区/x".
        return CardNames.isWithin(path.trim().trimEnd('/'), prefix)
    }

    private fun permittedEffects(grant: WorkspaceGrant) = initial.card.intersect(grant.card)
    val bashCanMutateCards get() = enabled(CardEffect.EDIT)

    override fun cardPermissions(): JSONObject = cardPermissions(permissions())

    private fun cardPermissions(current: WorkspaceGrant): JSONObject {
        val initialNames = initial.cardNames
        val currentNames = current.cardNames
        val names = when {
            // A missing cardNames is an unrestricted scope, whatever the workspace is called.
            initialNames == null -> currentNames
            currentNames == null -> initialNames
            else -> initialNames.intersect(currentNames)
        }
        val effects = permittedEffects(current)
        return initial.copy(card = effects, cardNames = names, denyTools = initial.denyTools + current.denyTools).cardPermissions()
    }

    private fun namesAllow(grant: WorkspaceGrant, name: String): Boolean {
        val names = grant.cardNames
        return names == null || name in names
    }

    private fun allowed(effect: CardEffect, name: String): Boolean {
        val action = effect.name.lowercase()
        val current = permissions()
        return namesAllow(initial, name) && namesAllow(current, name) &&
            initial.permits(action, name) && current.permits(action, name)
    }

    override fun enabled() = enabled(CardEffect.READ)

    fun enabled(effect: CardEffect): Boolean {
        val current = permissions()
        if (!initial.permitsTool("card") || !current.permitsTool("card") || "read" !in initial.card || "read" !in current.card) return false
        val action = effect.name.lowercase()
        if (action !in initial.card || action !in current.card) return false
        val names = initial.cardNames ?: current.cardNames ?: return true
        return names.any { initial.permits(action, it) && current.permits(action, it) }
    }

    fun canEdit(name: String) = withinWritePrefix(name) && allowed(CardEffect.READ, name) && allowed(CardEffect.EDIT, name)

    override fun requireRead(name: String) = requireCard(CardEffect.READ, name)
    override fun requireEdit(name: String) { requireRead(name); requireCard(CardEffect.EDIT,name) }
    override fun requireDelivery(name: String) { requireRead(name); requireCard(CardEffect.DELIVER,name) }

    private fun requireCard(effect: CardEffect, raw: String) {
        val title = CardNames.cleanName(raw) ?: throw IllegalArgumentException("需要有效的卡名")
        if (effect == CardEffect.EDIT && !withinWritePrefix(title))
            throw ToolProblem("permission", "写入超出授权目录：只能写“$writePrefix”下的卡片，不能写“$title”")
        if (!allowed(effect, title)) throw ToolProblem("permission", "工作区没有对该卡执行此动作的权限")
    }

    override fun declaration(spec: ToolSpec): ToolSpec {
        val grant = permissions()
        val effects = permittedEffects(grant)
        val namesLimited = initial.cardNames != null || grant.cardNames != null
        val visibleFields = CardAction.entries
            .filter { it.effect.name.lowercase() in effects && !(namesLimited && it == CardAction.LIST) }
            .flatMap { it.modelArguments() }.toSet()
        val editable = "edit" in effects
        val actions = if (editable) CardAction.declaredActions() else CardAction.declaredActions(CardEffect.READ)
        val doFields = spec.parameters.map { param ->
            if (param.name != "do") return@map param
            val fields = param.fields.filter { it.name in visibleFields }.map { field ->
                when {
                    !editable && field.name=="action" -> field.copy(description="table.reconcile 按 operationId 查询本卡表格提交回执；table.range.describe 核对当前选区。")
                    !editable && field.name=="source" -> field.copy(description="放在 do 内：{\"card\":\"卡名\",\"do\":{\"source\":true}} 读取完整 CARD 正文及版本。",otherTypes=emptyList())
                    else -> field
                }
            }
            CardTableProtocol.project(param.copy(fields=fields),actions)
        }
        val guide = if (editable && doFields.any { it.name=="do" && it.fields.any { field -> field.name=="tableRef" } })
            """编辑表格先调用 {"card":"卡片ID","do":{"blocks":true}}。若刚读过源码，直接用 tableDirectory。下一次调用应写入：单格用 table.cell.replace，多格用 table.cells.replace；复制表格的 revision、tableRef、cellRef 和原值 old。相同的读取不提供新信息。""" + "\n"
            else ""
        return spec.copy(parameters = doFields, description = guide + (if (effects.isEmpty()) "" else spec.description) +
            "\n本次卡片权限：" + cardPermissions(grant) +
            "。cardNames 为 null 时卡名不限；列出时只读写 cardNames 中的完整卡名。新建卡也必须满足此范围。")
    }

    override fun authorizeArguments(arguments: JSONObject) { check(arguments) }

    fun check(args: JSONObject, name: String = args.optString("card")): File? {
        val op = cardOperation(args) ?: JSONObject().put("source", true)
        val action = CardAction.decode(op)
        if (action == CardAction.LIST) {
            // A workspace lists the shared library only while its grant leaves cardNames unrestricted.
            if (!enabled() || initial.cardNames != null || permissions().cardNames != null)
                throw ToolProblem("permission", "按名授权的工作区不能列出整个卡库")
            return null
        }
        if (!action.needsTarget) {
            if (!enabled(CardEffect.READ)) throw ToolProblem("permission", "工作区没有对该卡执行此动作的权限")
            return null
        }
        requireCard(CardEffect.READ, name)
        requireCard(action.effect, name)
        if (action == CardAction.RENAME || action == CardAction.MOVE_FOLDER) {
            val destination = try { CardNames.renamedPath(name, action, op) }
            catch (error: IllegalArgumentException) {
                throw ToolProblem("invalid_arguments", error.message ?: "卡片名称或文件夹无效")
            }
            requireCard(CardEffect.EDIT, destination)
            return null
        }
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
