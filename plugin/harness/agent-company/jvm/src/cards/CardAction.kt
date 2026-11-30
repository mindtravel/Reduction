package com.mindtravel.reduction.desktop

import org.json.JSONObject

/** The dispatch table owns both document write scope and ambiguous-retry behavior. */
internal enum class CardEffect { READ, DELIVER, EXPORT, EDIT }

internal enum class CardAction(val field: String, val effect: CardEffect, val atomicReceipt: Boolean = false) {
    CARD_MOVE("card.move", CardEffect.EDIT, atomicReceipt = true),
    CARD_DELETE("card.delete", CardEffect.EDIT, atomicReceipt = true),
    CARD_RESTORE("card.restore", CardEffect.EDIT, atomicReceipt = true),
    DELIVER("deliver", CardEffect.DELIVER),
    LIST("list", CardEffect.READ),
    CREATE("create", CardEffect.EDIT), RENAME("rename", CardEffect.EDIT),
    DELETE("delete", CardEffect.EDIT), REPLACE("replace", CardEffect.EDIT), GITHUB_ACTIVITY("githubActivity", CardEffect.EDIT),
    MOVE("move", CardEffect.EDIT), HELP("help", CardEffect.READ), BLOCKS("blocks", CardEffect.READ),
    COMMENT("comment", CardEffect.EDIT), NOTE("note", CardEffect.EDIT), DATE("date", CardEffect.EDIT),
    PRIVATE("private", CardEffect.EDIT), COMPONENTS("components", CardEffect.EDIT),
    SHARE("share", CardEffect.EXPORT), EXPORT("export", CardEffect.EXPORT),
    IMPORT_MARKDOWN("importMarkdown", CardEffect.EDIT), IMPORT("import", CardEffect.EDIT),
    SOURCE("source", CardEffect.READ), RENDER("render", CardEffect.READ),
    ATTACHMENTS("attachments", CardEffect.READ), READ("read", CardEffect.READ),
    ATTACH("attach", CardEffect.EDIT), SVG("svg", CardEffect.EDIT), MEDIA("media", CardEffect.EDIT),
    ROW("row", CardEffect.EDIT), TARGET("target", CardEffect.EDIT), REF("ref", CardEffect.EDIT),
    QUOTE("quote", CardEffect.EDIT), TIMELINE("timeline", CardEffect.EDIT),
    ROWS("rows", CardEffect.EDIT), URL("url", CardEffect.EDIT), TEXT("text", CardEffect.EDIT);

    companion object {
        val lifecycle = entries.filter { it.atomicReceipt }.associateBy { it.field }

        // Some fields qualify another operation (comment + quote, import + source, ref + text).
        fun decode(op: JSONObject): CardAction {
            if (op.has("action")) {
                val action = op.getString("action")
                return lifecycle[action] ?: if (action == "block.move") MOVE else throw IllegalArgumentException("未知卡片动作")
            }
            return entries.firstOrNull { !it.atomicReceipt && op.has(it.field) }
                ?: throw IllegalArgumentException("缺少卡片操作")
        }
    }
}
