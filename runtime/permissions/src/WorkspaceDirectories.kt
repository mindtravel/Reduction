package com.mindtravel.reduction.runtime.permissions


import java.util.Locale

/** Select the declared project and its permission overrides before choosing a host executor. */
fun workspaceDirectories(root: String, directories: List<AgentDirectory>): List<AgentDirectory> {
    fun key(raw: String): String {
        val path = raw.replace('\\', '/').trimEnd('/')
        val drive = Regex("^/mnt/([a-zA-Z])(/.*)?$").matchEntire(path)
        val local = if (drive == null) path else drive.groupValues[1] + ":" + drive.groupValues[2]
        return if (Regex("^[A-Za-z]:.*").matches(local)) local.lowercase(Locale.ROOT) else local
    }
    val workspace = key(root)
    val owner = directories.filter { key(it.path) == workspace }
    require(owner.size <= 1) { "工作区的根目录授权重复" }
    if (owner.isEmpty()) return emptyList() // Unbound scratch jobs only receive their executor-owned folder.
    val scoped = directories.filter { key(it.path) == workspace || key(it.path).startsWith("$workspace/") }
    require(scoped.none { key(it.path) != workspace && it.projectId.isNotBlank() && it.projectId != owner.single().projectId }) {
        "原生执行器无法把嵌套的其他工作区排除在当前目录外"
    }
    return scoped.sortedBy { key(it.path) }
}
