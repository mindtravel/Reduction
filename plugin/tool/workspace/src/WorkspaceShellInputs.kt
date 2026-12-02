package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Materializes only the ticket's eligible sources before the sandbox can open them. */
class WorkspaceShellInputs(
    private val root: File,
    private val policy: WorkspaceFilePolicy,
    private val originals: TaskOriginals,
    private val ticket: JSONObject
) {
    data class Access(val root: Path?, val writable: Boolean, val excluded: JSONArray, val check: () -> Unit) {
        fun description() = JSONObject().put("path","/workspace").put("writable",writable)
            .put("source",if (root == null) "frozen_inputs" else "workspace")
    }

    private val inputs by lazy { originals.inputReferences(ticket) }
    private val hasSelectedFiles get() = inputs.any { it.source == "workspace" }

    fun access(checkAccess: () -> Unit): Access {
        checkAccess()
        val (writable, checkBinding, allowsPath) = policy.shellBinding()
        val check = { checkAccess(); checkBinding() }
        if (hasSelectedFiles) return Access(null, false, JSONArray(), check)
        val pages = WorkspaceSourcePages(root, policy::requireFile, check)
        return Access(root.toPath().toRealPath(), writable, pages.shellExclusions(allowsPath), check)
    }

    fun description() = JSONObject().put("path","/workspace")
        .put("writable",!hasSelectedFiles && policy.shellBinding().writable)
        .put("source",if (hasSelectedFiles) "frozen_inputs" else "workspace")

    fun copyTo(destination: Path, checkAccess: () -> Unit) {
        val pages = WorkspaceSourcePages(root, policy::requireFile, checkAccess)
        for (ref in inputs.filter { it.source == "workspace" }) {
            checkAccess()
            val original = pages.snapshotPath(ref.path, artifact = false)
            policy.requireSnapshotFile(original.toFile())
            val target = destination.resolve(ref.path)
            Files.createDirectories(target.parent)
            originals.copyInput(ref, target)
            policy.requireSnapshotFile(original.toFile())
        }
        for (ref in inputs.filter { it.source == "chat_attachment" }) {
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

}
