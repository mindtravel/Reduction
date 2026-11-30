package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Materializes only the ticket's eligible sources before the sandbox can open them. */
internal class WorkspaceShellInputs(
    private val root: File,
    private val policy: WorkspaceCardPolicy,
    private val originals: TaskOriginals,
    private val ticket: JSONObject
) {
    data class Access(val root: Path?, val writable: Boolean, val excluded: JSONArray, val check: () -> Unit) {
        fun description() = JSONObject().put("path","/workspace").put("writable",writable)
            .put("source",if (root == null) "frozen_inputs" else "workspace")
    }

    private fun selectedFiles() = (ticket.optJSONArray("sources") ?: JSONArray()).objects().filterNot { it.has("reportProject") }

    fun access(checkAccess: () -> Unit): Access {
        checkAccess()
        val (writable, checkBinding) = policy.shellBinding()
        val check = { checkAccess(); checkBinding() }
        if (selectedFiles().isNotEmpty()) return Access(null, false, JSONArray(), check)
        val pages = WorkspaceSourcePages(root, policy::requireFile, check)
        return Access(root.toPath().toRealPath(), writable, pages.shellExclusions(), check)
    }

    fun description() = JSONObject().put("path","/workspace")
        .put("writable",selectedFiles().isEmpty() && policy.shellBinding().first)
        .put("source",if (selectedFiles().isEmpty()) "workspace" else "frozen_inputs")

    fun copyTo(destination: Path, checkAccess: () -> Unit) {
        val pages = WorkspaceSourcePages(root, policy::requireFile, checkAccess)
        val sources = selectedFiles()
        if (sources.isEmpty()) {
            copyWorkspace(pages, destination, checkAccess)
        } else {
            val frozen = originals.references(ticket).filter { it.kind == "input" }.associateBy(TaskOriginals.Ref::path)
            for (source in sources) {
                val relative = source.getString("path")
                val original = pages.snapshotPath(relative, artifact = false)
                checkAccess()
                policy.requireSnapshotFile(original.toFile())
                val target = destination.resolve(relative)
                Files.createDirectories(target.parent)
                val ref = frozen[relative]
                if (ref == null) {
                    val bytes = source.getString("text").toByteArray(Charsets.UTF_8)
                    require(StaffDeliveries.digest(bytes) == source.getString("sha256")) { "随单文件摘要不匹配：$relative" }
                    Files.write(target, bytes)
                } else originals.copyInput(ref, target)
                policy.requireSnapshotFile(original.toFile())
            }
        }
        for (ref in originals.references(ticket).filter { it.source == "chat_attachment" }) {
            checkAccess()
            policy.requireBinding()
            val target = destination.resolve(ref.path).normalize()
            require(target.startsWith(destination.normalize())) { "随单附件路径无效" }
            Files.createDirectories(target.parent)
            // Input snapshots must not overwrite an identically named project file.
            require(!Files.exists(target,java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "随单附件与项目输入路径冲突" }
            originals.copyInput(ref,target)
            checkAccess()
            policy.requireBinding()
        }
        checkAccess()
    }

    private fun copyWorkspace(pages: WorkspaceSourcePages, destination: Path, checkAccess: () -> Unit) {
        val directories = ArrayDeque<String>()
        directories.add(WorkspaceSourcePages.ROOT)
        while (directories.isNotEmpty()) {
            var reference = directories.removeFirst()
            var offset = 0
            do {
                val page = pages.originalOptions(reference, offset)
                val relative = page.getString("path")
                Files.createDirectories(destination.resolve(relative))
                for (entry in page.getJSONArray("items").objects()) {
                    checkAccess()
                    val name = entry.getString("ref")
                    if (entry.getBoolean("directory")) directories.add(name)
                    else copySource(pages, destination, name)
                }
                reference = page.getString("ref")
                offset = page.optInt("nextOffset", 0)
            } while (offset != 0)
        }
    }

    private fun copySource(pages: WorkspaceSourcePages, destination: Path, relative: String) {
        val target = destination.resolve(relative)
        try {
            pages.inspectSource(relative, Long.MAX_VALUE) { snapshot -> Files.move(snapshot.toPath(), target) }
        } catch (error: IOException) {
            throw ToolProblem("not_found", "无法读取工作区原件：$relative")
        }
    }
}
