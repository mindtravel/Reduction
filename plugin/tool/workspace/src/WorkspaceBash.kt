package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRefused
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceShellTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.JsonType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** One disconnected Shell process per call. Its only host RPC is this node's card dispatcher. */
internal class WorkspaceBash(
    private val sandbox: WorkspaceSandbox,
    private val cancellation: CancelSignal,
    private val checkAccess: () -> Unit,
    private val privateRoots: List<File>,
    private val ticketFolder: File,
    private val originals: WorkspaceShellInputs,
    private val cardsAvailable: () -> Boolean,
    private val cards: WorkspaceCardCommand,
    private val mayManageWorkspace: () -> Boolean = { false },
    private val updateWorkspaceAccess: ((Boolean) -> Unit)? = null,
    private val workingDirectory: File,
    private val environmentVariables: () -> Map<String,String> = { emptyMap() },
    private val onUnconfirmedStop: (() -> Unit)? = null,
    private val stateDirectory: File? = null,
    private val shellDefaultTimeoutSeconds: Int = 35,
    private val shellMaximumTimeoutSeconds: Int = 300,
) : WorkspaceShellTool {
    override val metadata = CapabilityMetadata(provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PATHS, CapabilityResource.PROCESS))
    override fun beginNode() = cards.beginNode()
    override var diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
    override var processStarted: (() -> Unit)? = null
    override val spec get() = specification

    private fun canManageWorkspace() = updateWorkspaceAccess != null && mayManageWorkspace()

    // A read-restricting sandbox names the mounts /workspace, /work and /input. A whole-disk
    // sandbox runs in the real folders and reports those paths; the model sees what it acts on.
    private fun workspaceDescription(access: WorkspaceShellInputs.Access): JSONObject =
        if (sandbox.readsRestricted) access.description()
        else JSONObject().put("path", access.root.toString()).put("writable", access.writable)

    private fun environment(access: WorkspaceShellInputs.Access?, input: Path?, work: Path?): JSONObject =
        if (sandbox.readsRestricted) namedEnvironment() else realEnvironment(access, input, work)

    private fun realEnvironment(access: WorkspaceShellInputs.Access?, input: Path?, work: Path?): JSONObject {
        val root = access?.root?.toString() ?: workingDirectory.canonicalPath
        val inputPath = input?.toString() ?: "/input"
        val workPath = work?.toString() ?: workingDirectory.canonicalPath
        return JSONObject().put("cwd", root)
            .put("input", JSONObject().put("path", inputPath).put("writable", false))
            .put("work", JSONObject().put("path", workPath).put("writable", true))
            .put("workspace", JSONObject().put("path", root).put("writable", access?.writable ?: true))
            .put("network", true).put("defaultTimeoutSeconds", shellDefaultTimeoutSeconds)
            .put("maximumTimeoutSeconds", shellMaximumTimeoutSeconds)
    }

    // Both execution layers start in /workspace: the ticket's primary workspace, or its draft.
    private fun namedEnvironment() = originals.description().let { workspace ->
        JSONObject().put("cwd","/workspace")
            .put("input",JSONObject().put("path","/input").put("writable",false))
            .put("work",JSONObject().put("path","/work").put("writable",true)).put("workspace",workspace) }
        .put("network",false).put("defaultTimeoutSeconds",shellDefaultTimeoutSeconds)
        .put("maximumTimeoutSeconds",shellMaximumTimeoutSeconds)

    override fun environment(): JSONObject = if (sandbox.readsRestricted) namedEnvironment() else realEnvironment(null, null, null)

    private data class Mounts(val input: Path, val work: Path)
    private var mounted: Mounts? = null

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val args = JSONObject(argumentsJson)
        val known = setOf("command","summary","timeoutSeconds","workspaceWritable","run_in_background")
        require(args.keySet().all { it in known }) { "shell 不接受参数 " + (args.keySet() - known).joinToString("、") }
        if (args.has("run_in_background")) {
            require(args.get("run_in_background") is Boolean) { "run_in_background 必须为布尔值" }
            if (args.getBoolean("run_in_background")) throw ToolProblem("permission", "此执行入口没有授权后台作业")
        }
        if (args.has("workspaceWritable")) {
            if (!canManageWorkspace()) throw ToolProblem("permission", "只有当前工作区的 Orchestrator 可以修改工作区读写设置")
            require(!args.has("command") && !args.has("timeoutSeconds") && args.get("workspaceWritable") is Boolean) {
                "workspaceWritable 必须是布尔值，并且单独调用，不能同时带 command 或 timeoutSeconds"
            }
            checkAccess()
            requireNotNull(updateWorkspaceAccess).invoke(args.getBoolean("workspaceWritable"))
            return ToolExecution(environment().put("workspaceAccessSaved",true).toString())
        }
        val command = args.optString("command")
        require(command.isNotBlank()) { "command 不能为空" }
        val timeout = if (processStarted != null) 300 else args.opt("timeoutSeconds") ?: 35
        require(timeout is Int && timeout in 1..300) { "timeoutSeconds 必须为 1 至 300 的整数" }
        val variables=executionEnvironment()
        val access = originals.access {
            checkAccess()
            if(executionEnvironment()!=variables)throw ToolProblem("permission","Shell execution environment changed")
        }
        val mounts = mounts()
        access.check()
        return run(command, mounts.input, mounts.work, access, timeout,variables)
    }
    private fun executionEnvironment()=environmentVariables().toMap().filterKeys { name->
        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
        !Regex("KEY|PASSWORD|SECRET|TOKEN",RegexOption.IGNORE_CASE).containsMatchIn(name)
    }.also { values->require(values.values.none{it.contains('\u0000')}) }

    @Synchronized private fun mounts(): Mounts {
        checkAccess()
        mounted?.let { return it }
        val folder = Files.createDirectories(ticketFolder.toPath()).toRealPath()
        discardInputs(folder.toFile())
        val work = Files.createDirectories(workingDirectory.toPath().toAbsolutePath().normalize())
        require(Files.isDirectory(work, NOFOLLOW_LINKS) && work.toRealPath() == work) { "工单工作目录不可用" }
        require(!folder.startsWith(work) && !work.startsWith(folder)) { "Private tool state cannot overlap the working root" }
        val input = Files.createTempDirectory(folder, ".shell-input-")
        try {
            originals.copyTo(input, checkAccess)
        } catch (error: Exception) {
            deleteInput(input)
            throw error
        }
        return Mounts(input, work).also { mounted = it }
    }

    private fun run(command: String, inputPath: Path, work: Path, access: WorkspaceShellInputs.Access, timeout: Int, variables:Map<String,String>): ToolExecution {
        access.check()
        val trace = diagnostic?.child("shell.process")
        trace?.event("shell.launch.requested",environment().put("command",command).put("actualWorkDirectory",work.toString())
            .put("inputDirectory",inputPath.toString()).put("timeoutSeconds",timeout))
        val fullOutput = trace?.openTextCapture("shell-combined-output")
        val mounts = mutableListOf(
            WorkspaceMountRequest("/workspace", access.root.toFile(), access.writable),
            WorkspaceMountRequest("/work", work.toFile(), true),
            WorkspaceMountRequest("/input", inputPath.toFile(), false),
        )
        for (mount in access.additional) {
            mounts.add(WorkspaceMountRequest(mount.path, mount.source.toFile(), mount.writable))
        }
        // A worker's environment names its prepared folder by its real path. A read-restricting
        // sandbox also exposes that folder under the same name so prepared commands can cd to it.
        variables["DSH_SUPERAGENT_DIR"]?.let { raw ->
            val real = runCatching { File(raw).canonicalFile }.getOrNull()
            if (real != null && real.isDirectory && mounts.none { it.path == real.path }) {
                mounts.add(WorkspaceMountRequest(real.path, real, true))
            }
        }
        val excluded = linkedSetOf<File>()
        excluded += privateRoots
        excluded += absoluteExcluded(access.root, access.excluded)
        for (mount in access.additional) excluded += absoluteExcluded(mount.source, mount.excluded)
        val channel = if (cardsAvailable()) {
            WorkspaceCardChannel("reduction-card-" + UUID.randomUUID().toString().replace("-", ""),
                UUID.randomUUID().toString(), cliText) { frame ->
                access.check()
                val result = try { cards.execute(frame, trace) }
                    catch (e: org.json.JSONException) { ToolExecution("卡片命令格式无效", status=ToolExecution.Status.FAILED) }
                    catch (e: IllegalArgumentException) { ToolExecution(e.message ?: "卡片命令格式无效", status=ToolExecution.Status.FAILED) }
                JSONObject().put("ok", result.status == ToolExecution.Status.SUCCEEDED).put("text", result.text)
            }
        } else null
        val runner = WorkspaceProcessRunner(sandbox, {})
        val managed = processStarted != null
        val result = try {
            runner.executeShell("shell", mounts, excluded.toList(), sandbox.commandDirectory(access.root.toFile()),
                listOf("/bin/sh", "-c", command), variables, cancellation, timeout.toLong(), stateDirectory, channel,
                checkCurrent = { access.check(); cancellation.ensureActive() },
                onStarted = { pid ->
                    processStarted?.invoke()
                    trace?.event("shell.started", JSONObject().put("pid", pid).put("scope", "supervisor"))
                })
        } catch (refused: WorkspaceCommandRefused) {
            fullOutput?.interrupted(refused.message.orEmpty()); fullOutput?.finish()
            trace?.failure("shell.launch.rejected", refused)
            val detail = refused.message.orEmpty() + (refused.path?.let { " ($it)" } ?: "")
            throw ToolProblem("executor_unavailable", detail.ifBlank { "受限 Bash 未启动" })
        } catch (cancelled: WorkspaceCommandCancelled) {
            fullOutput?.interrupted("cancelled"); fullOutput?.finish()
            trace?.event("shell.exited", JSONObject().put("pid", cancelled.result.supervisorPid)
                .put("exitCode", cancelled.result.exitCode).put("stdoutTruncated", cancelled.result.stdoutTruncated)
                .put("stderrTruncated", cancelled.result.stderrTruncated).put("cancelRequested", true)
                .put("processTreeExited", cancelled.result.processTreeExited))
            if (cancelled.result.timedOut) {
                val report = environment(access, inputPath, work).put("workspace", workspaceDescription(access))
                    .put("timeoutSeconds", if (managed) JSONObject.NULL else timeout)
                    .put("exit", cancelled.result.exitCode).put("output", cancelled.result.stdout + cancelled.result.stderr)
                return ToolExecution(report.put("error", "timeout").toString(), status = ToolExecution.Status.FAILED, errorCode = "timeout")
            }
            throw cancelled
        } catch (failure: Exception) {
            fullOutput?.interrupted(failure.message.orEmpty()); fullOutput?.finish()
            throw failure
        }
        fullOutput?.append(result.stdout); fullOutput?.append(result.stderr)
        fullOutput?.finish()?.let { trace?.event("shell.output", JSONObject().put("evidence",it).put("combinedStreams",true)) }
        trace?.event("shell.exited", JSONObject().put("pid", result.supervisorPid).put("exitCode", result.exitCode)
            .put("stdoutTruncated", result.stdoutTruncated).put("stderrTruncated", result.stderrTruncated)
            .put("cancelRequested", cancellation.isCancelled).put("processTreeExited", result.processTreeExited))
        val report = environment(access, inputPath, work).put("workspace", workspaceDescription(access)).put("timeoutSeconds",if (managed) JSONObject.NULL else timeout)
            .put("exit", result.exitCode).put("output", result.stdout + result.stderr)
        return if (result.exitCode == 0) ToolExecution(report.toString())
            else ToolExecution(report.toString(), status = ToolExecution.Status.FAILED, errorCode = "command_failed")
    }

    private fun absoluteExcluded(root: Path, excluded: JSONArray): List<File> = (0 until excluded.length()).mapNotNull { index ->
        val entry = excluded.optJSONObject(index) ?: return@mapNotNull null
        val relative = entry.optString("path").ifBlank { return@mapNotNull null }
        runCatching { root.resolve(relative).toFile() }.getOrNull()
    }

    companion object {
        fun sandbox(platform: CompanyPlatform) = platform.workspaceSandbox()

        /** The `reduction` CLI text a read-restricting sandbox writes beside the command. */
        val cliText: String? by lazy {
            WorkspaceBash::class.java.getResourceAsStream("/card-cli/reduction")
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }

        val specification = ToolSpec("shell", ModelText.text("tool/shell/description"), listOf(
            ToolParam("command", ModelText.text("tool/shell/param/command"), false),
            ToolParam("summary", ModelText.text("tool/shell/param/summary"), false),
            ToolParam("timeoutSeconds", ModelText.text("tool/shell/param/timeoutSeconds"), false, jsonType = JsonType.Integer),
            ToolParam("workspaceWritable", ModelText.text("tool/shell/param/workspaceWritable"), false, jsonType = JsonType.Boolean),
            ToolParam("run_in_background", ModelText.text("tool/shell/param/run_in_background"), false, jsonType = JsonType.Boolean)
        ))

        fun discardInputs(ticketFolder: File) {
            val folder = ticketFolder.toPath()
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return
            Files.newDirectoryStream(folder, ".shell-input-*").use { paths ->
                for (path in paths) deleteInput(path)
            }
        }

        private fun deleteInput(path: Path) {
            Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

    }
}
