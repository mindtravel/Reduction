package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.loading.tool.PdfSource
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Read-only browsing of several authorized workspaces by name. The root reference lists the
 * workspace names only; every entry below a name is resolved inside that workspace, so a model
 * never receives a disk path. A workspace that is no longer present is simply absent.
 */
class WorkspaceNamedSources(
    roots: List<Pair<String, File>>,
    private val authorize: (File) -> File,
    private val checkActive: () -> Unit
) {
    private val pages: Map<String, WorkspaceSourcePages>
    private val names: List<String>

    init {
        val loaded = linkedMapOf<String, WorkspaceSourcePages>()
        for ((name, root) in roots) {
            if (name.isBlank() || name in loaded) continue
            runCatching { WorkspaceSourcePages(root, authorize, checkActive, name) }
                .onSuccess { loaded[name] = it }
        }
        pages = loaded
        names = loaded.keys.toList()
    }

    fun page(ref: String, offset: Int, directoryOnly: Boolean = false): JSONObject {
        checkActive()
        require(offset >= 0) { "源码读取位置无效" }
        val name = nameOf(ref)
        if (name == null) return listing(offset)
        return pages[name]?.page(ref, offset, directoryOnly) ?: throw unknown(name)
    }

    fun <T> inspectPdf(ref: String, inspect: (PdfSource) -> T): T {
        checkActive()
        val name = nameOf(ref) ?: throw IllegalArgumentException("未知项目源码引用")
        return pages[name]?.inspectPdf(ref, inspect) ?: throw unknown(name)
    }

    private fun unknown(name: String) = ToolProblem("permission",
        "工作区不存在或未授权：$name；请先读取 ${WorkspaceSourcePages.ROOT} 查看可用的工作区名")

    private fun nameOf(ref: String): String? {
        if (ref == WorkspaceSourcePages.ROOT) return null
        require(WorkspaceSourcePages.handles(ref)) { "未知项目源码引用" }
        val tail = ref.removePrefix(WorkspaceSourcePages.ROOT)
        val rest = when {
            tail.startsWith("/path/") -> tail.removePrefix("/path/")
            tail.startsWith("/version/") -> tail.removePrefix("/version/").substringAfter('/', "")
            else -> throw IllegalArgumentException("未知项目源码引用")
        }
        val name = rest.substringBefore('/')
        require(name.isNotEmpty()) { "未知项目源码引用" }
        return name
    }

    /** One page of names; listing a folder never scans below the workspace root. */
    private fun listing(offset: Int): JSONObject {
        require(offset <= names.size) { "目录读取位置无效" }
        val end = minOf(offset.toLong() + PAGE, names.size.toLong()).toInt()
        val rows = names.subList(offset, end).map { name ->
            JSONObject().put("name", name).put("kind", "directory")
                .put("ref", WorkspaceSourcePages.ROOT + "/path/" + name)
        }
        val signature = JSONArray(names.map { JSONArray(listOf(it, true)) })
        val revision = CanonicalJson.digest(signature.toString().toByteArray())
        return JSONObject().put("kind", "directory").put("total", names.size)
            .put("entries", JSONArray(rows)).put("sha256", revision).put("ref", WorkspaceSourcePages.ROOT)
            .apply { if (end < names.size) put("nextOffset", end) }
    }

    private companion object {
        const val PAGE = 40
    }
}
