package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.runtime.permissions.grants.AgentDirectory
import org.json.JSONArray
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

/** A remote home directory is resolved by the executor. Check a mixed spelling conservatively on revocation. */
fun mayBeHomeAlias(root: String, other: String): Boolean {
    val rootPath = root.replace('\\', '/').trimEnd('/')
    val path = other.replace('\\', '/').trimEnd('/')
    val relative: String
    val absolute: String
    if (rootPath.startsWith("~/") && !path.startsWith("~/")) {
        relative = rootPath.removePrefix("~/")
        absolute = path
        return ("/" + absolute.lowercase(Locale.ROOT).trim('/') + "/").contains("/" + relative.lowercase(Locale.ROOT) + "/")
    }
    if (!rootPath.startsWith("~/") && path.startsWith("~/")) {
        relative = path.removePrefix("~/").lowercase(Locale.ROOT)
        absolute = rootPath.lowercase(Locale.ROOT)
        return relative.split('/').indices.any { index ->
            absolute.endsWith("/" + relative.split('/').take(index + 1).joinToString("/"))
        }
    }
    return false
}

fun directoryBinding(directories: List<AgentDirectory>): String =
    JSONArray(directories.map { JSONArray(listOf(it.path, it.projectId, it.writable && it.hasWriteFlag)) }).toString()
