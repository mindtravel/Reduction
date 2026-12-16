package com.mindtravel.reduction.runtime.api.card

import org.json.JSONObject

/** Shared card path validation for grants and repository operations. */
object CardNames {
    const val MAX_LENGTH = 60

    fun cleanName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty() || name.length > MAX_LENGTH) return null
        if (name.any { it.isISOControl() }) return null
        // Folder and name are told apart by "/": tidied, so that the same place is always written the same way.
        val parts = name.split('/').map { it.trim() }
        if (parts.any { it.isEmpty() || it == "." || it == ".." || '\\' in it }) return null
        return parts.joinToString("/")
    }

    /** Directory-boundary match: "工作" covers "工作" and "工作/...", never "工作区/x". */
    fun isWithin(path: String, prefix: String): Boolean = path == prefix || path.startsWith("$prefix/")

    /** The full path a model rename or folder move produces from the path it read. */
    fun renamedPath(currentPath: String, action: CardAction, op: JSONObject): String {
        require(currentPath.isNotBlank()) { "需要有效的卡片路径" }
        val title = currentPath.substringAfterLast('/')
        val folder = currentPath.substringBeforeLast('/', "")
        val target = when (action) {
            CardAction.RENAME -> {
                val raw = op.getString("rename")
                require('/' !in raw) { "改名只改卡名，不含文件夹；换文件夹请使用 moveFolder" }
                val leaf = cleanName(raw) ?: throw IllegalArgumentException("卡名无效")
                if (folder.isEmpty()) leaf else "$folder/$leaf"
            }
            CardAction.MOVE_FOLDER -> {
                val raw = op.getString("moveFolder").trim()
                val clean = if (raw.isEmpty() || raw == "/") "" else {
                    val probe = cleanName(raw + "/x") ?: throw IllegalArgumentException("目标文件夹无效")
                    probe.removeSuffix("/x").trimEnd('/')
                }
                if (clean.isEmpty()) title else "$clean/$title"
            }
            else -> throw IllegalArgumentException("不是改名动作")
        }
        return cleanName(target) ?: throw IllegalArgumentException("卡片路径无效")
    }
}
