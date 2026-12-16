package com.mindtravel.reduction.runtime.api.card

import org.json.JSONObject

/** The dispatch table owns both document write scope and ambiguous-retry behavior. */
enum class CardEffect { READ, DELIVER, EXPORT, EDIT }

enum class CardAction(
    val field: String,
    val effect: CardEffect,
    vararg qualifiers: String,
    val atomicReceipt: Boolean = false,
    /** False for actions that do not name an existing target card. */
    val needsTarget: Boolean = true,
) {
    CARD_MOVE("card.move", CardEffect.EDIT, "from", "to", "revision", atomicReceipt = true),
    CARD_DELETE("card.delete", CardEffect.EDIT, "from", "revision", atomicReceipt = true),
    CARD_RESTORE("card.restore", CardEffect.EDIT, "from", "to", "trashId", atomicReceipt = true),
    TABLE_CELL("table.cell.replace",CardEffect.EDIT,"tableRef","row","column","cellRef","old","text","revision"),
    TABLE_BATCH("table.cells.replace",CardEffect.EDIT,"tableRef","changes","revision"),
    TABLE_MERGE("table.merge",CardEffect.EDIT,"tableRef","revision","selection","text"),
    TABLE_UNMERGE("table.unmerge",CardEffect.EDIT,"tableRef","revision","selection"),
    TABLE_DESCRIBE("table.range.describe",CardEffect.READ,"tableRef","revision","selection"),
    TABLE_RECONCILE("table.reconcile",CardEffect.READ,"operationId"),
    DELIVER("deliver", CardEffect.DELIVER),
    LIST("list", CardEffect.READ, "folder", needsTarget = false),
    CREATE("create", CardEffect.EDIT), RENAME("rename", CardEffect.EDIT, "revision"), MOVE_FOLDER("moveFolder", CardEffect.EDIT, "revision"),
    DELETE("delete", CardEffect.EDIT), REPLACE("replace", CardEffect.EDIT, "revision"), UNDO("undo", CardEffect.EDIT), GITHUB_ACTIVITY("githubActivity", CardEffect.EDIT),
    MOVE("move", CardEffect.EDIT, "at"), HELP("help", CardEffect.READ, needsTarget = false), BLOCKS("blocks", CardEffect.READ),
    COMMENT("comment", CardEffect.EDIT, "quote", "pdf", "page"),
    NOTE("note", CardEffect.EDIT, "ref"), DATE("date", CardEffect.EDIT),
    PRIVATE("private", CardEffect.EDIT, "ref"), COMPONENTS("components", CardEffect.EDIT, "at"),
    SHARE("share", CardEffect.EXPORT), EXPORT("export", CardEffect.EXPORT, "page"),
    IMPORT_MARKDOWN("importMarkdown", CardEffect.EDIT, "source"), IMPORT("import", CardEffect.EDIT, "source"),
    QUOTE("quote", CardEffect.EDIT, "source", "at"),
    SOURCE("source", CardEffect.READ), RENDER("render", CardEffect.READ, "revision", "page", "view"),
    ATTACHMENTS("attachments", CardEffect.READ), READ("read", CardEffect.READ),
    ATTACH("attach", CardEffect.EDIT), ATTACHMENT_DELETE("attachment.delete", CardEffect.EDIT, "id", "revision"),
    SVG("svg", CardEffect.EDIT, "at"), MEDIA("media", CardEffect.EDIT, "caption", "at"),
    ROW("row", CardEffect.EDIT, "table", "column", "text"),
    TARGET("target", CardEffect.EDIT, "text", "view", "old"), REF("ref", CardEffect.EDIT, "text", "view", "old"),
    TIMELINE("timeline", CardEffect.EDIT, "at"),
    ROWS("rows", CardEffect.EDIT, "columns", "caption", "view", "at"),
    URL("url", CardEffect.EDIT, "text", "at"), TEXT("text", CardEffect.EDIT, "style", "at");

    val arguments: Set<String> = qualifiers.toSet() + (if ('.' in field) "action" else field) +
        if (effect == CardEffect.EDIT && field !in setOf("create", "card.restore", "undo", "githubActivity")) setOf("revision") else emptySet()

    fun requireArguments(op: JSONObject) {
        val extra = op.keys().asSequence().toSet() - arguments
        require(extra.isEmpty()) {
            if (this in setOf(REF, TARGET) && "style" in extra)
                "ref 或 target 只改现有组件内容。改标题级别请读取 source 和 revision，再用 replace 提交完整正文。$CARD_READ_FORMS"
            else "${field} 不接受字段 ${extra.joinToString()}。每次只提交一种操作。$CARD_READ_FORMS"
        }
    }

    fun modelArguments(): Set<String> = when (this) {
        MOVE -> setOf("action", "ref", "at", "revision")
        DELETE, SHARE -> emptySet()
        else -> arguments
    }

    companion object {
        val lifecycle = entries.filter { it.atomicReceipt }.associateBy { it.field }

        /** Dotted actions are declared once here and projected into every tool/policy surface. */
        fun declaredActions(effect: CardEffect? = null): List<String> {
            val dotted = entries.filter { '.' in it.field && it != CARD_MOVE && (effect == null || it.effect == effect) }.map { it.field }
            return dotted + if (effect == null || effect == CardEffect.EDIT) listOf("block.move") else emptyList()
        }

        // Prefer the operation that owns a shared field (comment + quote, quote + source, ref + text).
        fun decode(op: JSONObject): CardAction {
            if (op.has("action")) {
                val action = op.getString("action")
                return entries.firstOrNull { '.' in it.field && it.field == action }
                    ?: if (action == "block.move") MOVE else throw IllegalArgumentException("未知卡片动作。$CARD_READ_FORMS")
            }
            return entries.firstOrNull { '.' !in it.field && op.has(it.field) }
                ?: throw IllegalArgumentException("缺少卡片操作。$CARD_READ_FORMS")
        }
    }
}
