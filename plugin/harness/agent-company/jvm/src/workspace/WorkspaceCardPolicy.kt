package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.WorkflowPolicy
import com.mindtravel.reduction.core.settings.WorkspaceGrant
import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.model.tools.cardOperation
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Card effects authorize changes to the library. Imports also require a live grant to the source file. */
internal class WorkspaceCardPolicy(
    private val project: String,
    root: File,
    private val settings: () -> AppSettings,
    private val mounts: CardSources,
    protectedRoots: List<File>,
    private val permissions: () -> WorkspaceGrant = {
        WorkflowPolicy.cardGrant(project)
    }
) {
    private val bound = root.toPath().toRealPath()
    private val protectedPaths = protectedRoots.map { it.canonicalFile.toPath() }
    private val initial = permissions()
    val usePersonalCards get() = initial.usePersonalCards
    private fun roleAllows(effect: CardEffect) = effect != CardEffect.EDIT || project == "personal"
    private fun permittedEffects(grant: WorkspaceGrant) = initial.card.intersect(grant.card).filterTo(linkedSetOf()) {
        roleAllows(CardEffect.valueOf(it.uppercase()))
    }
    val bashCanMutateCards get() = enabled(CardEffect.EDIT)

    fun cardPermissions(): JSONObject {
        val current = permissions()
        val initialNames = initial.cardNames
        val currentNames = current.cardNames
        val names = when {
            initialNames == null -> currentNames
            currentNames == null -> initialNames
            else -> initialNames.intersect(currentNames)
        }
        val effects = if (current.usePersonalCards == usePersonalCards) permittedEffects(current) else emptySet()
        return initial.copy(card = effects, cardNames = names, denyTools = initial.denyTools + current.denyTools).cardPermissions()
    }

    private fun allowed(effect: CardEffect, name: String): Boolean {
        val action = effect.name.lowercase()
        val current = permissions()
        return roleAllows(effect) && current.usePersonalCards == usePersonalCards && initial.permits(action, name) && current.permits(action, name)
    }

    fun enabled(effect: CardEffect = CardEffect.READ): Boolean {
        if (!roleAllows(effect)) return false
        val current = permissions()
        if (current.usePersonalCards != usePersonalCards) return false
        if (!initial.permitsTool("card") || !current.permitsTool("card") || "read" !in initial.card || "read" !in current.card) return false
        val action = effect.name.lowercase()
        if (action !in initial.card || action !in current.card) return false
        val names = initial.cardNames ?: current.cardNames ?: return true
        return names.any { initial.permits(action, it) && current.permits(action, it) }
    }

    fun canEdit(name: String) = allowed(CardEffect.READ, name) && allowed(CardEffect.EDIT, name)

    fun requireRead(name: String) = requireCard(CardEffect.READ, name)
    fun requireEdit(name: String) { requireRead(name); requireCard(CardEffect.EDIT,name) }
    fun requireDelivery(name: String) { requireRead(name); requireCard(CardEffect.DELIVER,name) }

    private fun requireCard(effect: CardEffect, raw: String) {
        if (!roleAllows(effect)) throw ToolProblem("permission", "只有 personal 工作区的 Chief 和 Staff 可以写入卡片")
        val title = CardRepository.cleanName(raw) ?: throw IllegalArgumentException("需要有效的卡名")
        if (!allowed(effect, title)) throw ToolProblem("permission", "工作区没有对该卡执行此动作的权限")
    }

    fun declaration(spec: ToolSpec): ToolSpec {
        val grant = permissions()
        val effects = permittedEffects(grant)
        val namesLimited = initial.cardNames != null || grant.cardNames != null
        val visibleFields = CardAction.entries
            .filter { it.effect.name.lowercase() in effects && !(namesLimited && it == CardAction.LIST) }
            .flatMap { it.modelArguments() }.toSet()
        val editable = "edit" in effects
        val actions = if (editable) cardLifecycleActions.toList()+"block.move"+CardTableProtocol.actions else listOf(CardTableProtocol.query,CardTableProtocol.describe)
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
        return spec.copy(parameters = doFields, description = guide + spec.description +
            "\n本次卡片权限：" + cardPermissions() +
            "。cardNames 为 null 时卡名不限，为数组时只允许列出的完整卡名；新建卡也必须满足此范围。")
    }

    fun check(args: JSONObject, name: String = args.optString("card")): File? {
        val op = cardOperation(args) ?: JSONObject().put("source", true)
        val action = CardAction.decode(op)
        if (action == CardAction.LIST) {
            if (!enabled() || initial.cardNames != null || permissions().cardNames != null)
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
                    val folders = JSONArray(mounts.folders())
                    (0 until folders.length()).map(folders::getString).filter { name.startsWith("$it/") }
                        .maxByOrNull(String::length) ?: throw IllegalArgumentException("请指定 source 卡片目录")
                }
                requireFile(mounts.resolve(folder, op.getString(action.field), settings()))
            }
            else -> null
        }
    }

    fun requireBinding(cfg: AppSettings = settings()) {
        val projectGrant = cfg.agentDirectories.singleOrNull { it.projectId == project }
        if (projectGrant == null || CompanyHost.platform.localPath(projectGrant.path).toPath().toRealPath() != bound)
            throw ToolProblem("permission", "工作区绑定已变化")
    }

    fun shellBinding(): Pair<Boolean, () -> Unit> {
        val before = settings()
        requireBinding(before)
        val access = requireNotNull(WorkspaceDirectoryAccess.read(project,before))
        val writable = before.agentDirectories.single { it.projectId == project }.writable
        return writable to {
            val current = settings()
            requireBinding(current)
            if (WorkspaceDirectoryAccess.read(project,current) != access)
                throw ToolProblem("permission", "Shell 运行期间工作区授权已变化，命令已停止")
        }
    }

    fun requireFile(file: File): File {
        val cfg = settings()
        requireBinding(cfg)
        val resolved = (if (file.isAbsolute) file.toPath() else bound.resolve(file.path)).toRealPath()
        requireFileRange(resolved, cfg)
        return resolved.toFile()
    }

    fun requireSnapshotFile(file: File) {
        val cfg = settings()
        requireBinding(cfg)
        val path = file.toPath().toAbsolutePath().normalize()
        requireFileRange(path, cfg)
        val current = try { path.toRealPath() } catch (_: java.nio.file.NoSuchFileException) { return }
        if (current != path || !java.nio.file.Files.isReadable(current))
            throw ToolProblem("permission", "当前工作区无权读取该原件")
        requireFileRange(current, cfg)
    }

    private fun requireFileRange(resolved: java.nio.file.Path, cfg: AppSettings) {
        val otherProject = cfg.agentDirectories.any {
            if (it.projectId.isBlank() || it.projectId == project) false else {
                val other = CompanyHost.platform.localPath(it.path).canonicalFile.toPath()
                other.startsWith(bound) && resolved.startsWith(other)
            }
        }
        if (!resolved.startsWith(bound) || protectedPaths.any(resolved::startsWith) || otherProject)
            throw ToolProblem("permission", "源文件超出本工作区读取范围")
    }
}
