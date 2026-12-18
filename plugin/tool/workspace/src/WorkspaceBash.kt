package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRefused
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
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
    private val inputDirectory: File = File(ticketFolder, "input"),
) : WorkspaceShellTool {
    override val metadata = CapabilityMetadata(provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PATHS, CapabilityResource.PROCESS))
    override fun beginNode() = cards.beginNode()
    override var diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
    override var processStarted: (() -> Unit)? = null
    override val spec get() = specification

    private fun canManageWorkspace() = updateWorkspaceAccess != null && mayManageWorkspace()

    // Both platforms run in the real folders and report those paths; the model sees what it acts on.
    private fun workspaceDescription(access: WorkspaceShellInputs.Access): JSONObject =
        JSONObject().put("path", access.root.toString()).put("writable", access.writable)

    private fun environment(access: WorkspaceShellInputs.Access?, input: Path?, work: Path?): JSONObject =
        realEnvironment(access, input, work)
            .put("network", true).put("defaultTimeoutSeconds", shellDefaultTimeoutSeconds)

    private fun realEnvironment(access: WorkspaceShellInputs.Access?, input: Path?, work: Path?): JSONObject {
        val root = access?.root?.toString() ?: workingDirectory.canonicalPath
        val inputPath = input?.toString() ?: "/input"
        val workPath = work?.toString() ?: workingDirectory.canonicalPath
        return JSONObject().put("cwd", root)
            .put("input", JSONObject().put("path", inputPath).put("writable", false))
            .put("work", JSONObject().put("path", workPath).put("writable", true))
            .put("workspace", JSONObject().put("path", root).put("writable", access?.writable ?: true))
    }

    override fun environment(): JSONObject = environment(null, null, null)

    private data class Mounts(val input: Path, val work: Path)
    private var mounted: Mounts? = null

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val args = JSONObject(argumentsJson)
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
        val timeout: Int? = if (processStarted != null) null else {
            val requested = args.opt("timeoutSeconds") ?: 35
            require(requested is Int && requested >= 1) { "timeoutSeconds 必须为正整数" }
            requested
        }
        val variables=executionEnvironment()
        val access = WorkspaceStageProbe.measure("shell.access") {
            originals.access {
                checkAccess()
                if(executionEnvironment()!=variables)throw ToolProblem("permission","Shell execution environment changed")
            }
        }
        val mounts = mounts()
        return run(command, mounts.input, mounts.work, access, timeout,variables)
    }
    private fun executionEnvironment()=environmentVariables().toMap().filterKeys { name->
        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
        !Regex("KEY|PASSWORD|SECRET|TOKEN",RegexOption.IGNORE_CASE).containsMatchIn(name)
    }.also { values->require(values.values.none{it.contains('\u0000')}) }

    @Synchronized private fun mounts(): Mounts = WorkspaceStageProbe.measure("shell.mounts") {
        mounted?.let { return@measure it }
        val folder = Files.createDirectories(ticketFolder.toPath()).toRealPath()
        val work = Files.createDirectories(workingDirectory.toPath().toAbsolutePath().normalize())
        require(Files.isDirectory(work, NOFOLLOW_LINKS) && work.toRealPath() == work) { "任务工作目录不可用" }
        require(!folder.startsWith(work) && !work.startsWith(folder)) { "Private tool state cannot overlap the working root" }
        val input = try {
            val path = Files.createDirectories(inputDirectory.toPath().toAbsolutePath().normalize())
            require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) { "任务输入目录不可用" }
            require(!path.startsWith(work) && !work.startsWith(path)) { "任务输入目录不能和任务工作目录重叠" }
            WorkspaceStageProbe.measure("shell.inputs") { originals.copyTo(path, checkAccess) }
            path
        } catch (problem: ToolProblem) { throw problem }
        catch (problem: IllegalArgumentException) { throw problem }
        catch (error: Exception) {
            throw ToolProblem("input_unreadable", "无法读取输入目录：${error.message ?: error.javaClass.simpleName}")
        }
        return@measure Mounts(input, work).also { mounted = it }
    }

    private fun run(command: String, inputPath: Path, work: Path, access: WorkspaceShellInputs.Access, timeout: Int?, variables:Map<String,String>): ToolExecution {
        val trace = diagnostic?.child("shell.process")
        val launchStarted = System.nanoTime()
        fun reportFirstOutput(result: com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult) {
            result.firstOutputAtNanos?.let { at ->
                trace?.event("shell.first_output", JSONObject().put("elapsedNs", (at - launchStarted).coerceAtLeast(0L)))
            }
        }
        // Record the folder the command really starts in; the no-argument environment only knows the ticket draft.
        val commandDirectory = sandbox.commandDirectory(access.root.toFile())
        trace?.event("shell.launch.requested",environment(access, inputPath, work).put("workspace", workspaceDescription(access))
            .put("command",command).put("actualWorkDirectory",commandDirectory)
            .put("inputDirectory",inputPath.toString()).put("timeoutSeconds",timeout ?: JSONObject.NULL))
        val fullOutput = trace?.openTextCapture("shell-combined-output")
        val mounts = linkedMapOf<String, WorkspaceMountRequest>()
        fun mount(source: Path, writable: Boolean, protectGit: Boolean) {
            val path = source.toAbsolutePath().normalize()
            mounts.getOrPut(path.toString()) { WorkspaceMountRequest(path.toString(), path.toFile(), writable, protectGit) }
        }
        mount(access.root, access.writable, access.protectGit)
        mount(work, true, true)
        mount(inputPath, false, false)
        for (additional in access.additional) mount(additional.source, additional.writable, additional.protectGit)
        // A worker's environment names its prepared folder by its real path.
        variables["DSH_SUPERAGENT_DIR"]?.let { raw ->
            val real = runCatching { File(raw).canonicalFile }.getOrNull()
            if (real != null && real.isDirectory) mount(real.toPath(), true, true)
        }
        val excluded = linkedSetOf<File>()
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
        val result = try {
            runner.executeShell("shell", mounts.values.toList(), excluded.toList(), commandDirectory,
                listOf("/bin/sh", "-c", command), variables, cancellation, timeout?.toLong(), stateDirectory, channel,
                checkCurrent = { access.check(); cancellation.ensureActive() },
                onStarted = { pid ->
                    processStarted?.invoke()
                    trace?.event("shell.started", JSONObject().put("pid", pid).put("scope", "supervisor"))
                },
                fullAccess = access.access == com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission.FULL,
                scratchRoot = work.toFile(), hiddenRoots = privateRoots)
        } catch (refused: WorkspaceCommandRefused) {
            fullOutput?.interrupted(refused.message.orEmpty()); fullOutput?.finish()
            trace?.failure("shell.launch.rejected", refused)
            val detail = refused.message.orEmpty().ifBlank { "受限 Bash 未启动" } + (refused.path?.let { " ($it)" } ?: "")
            throw ToolProblem(refused.code, detail)
        } catch (cancelled: WorkspaceCommandCancelled) {
            fullOutput?.interrupted("cancelled"); fullOutput?.finish()
            reportFirstOutput(cancelled.result)
            trace?.event("shell.exited", JSONObject().put("pid", cancelled.result.supervisorPid)
                .put("exitCode", cancelled.result.exitCode).put("timedOut", cancelled.result.timedOut)
                .put("stdoutTruncated", cancelled.result.stdoutTruncated)
                .put("stderrTruncated", cancelled.result.stderrTruncated).put("cancelRequested", true)
                .put("processTreeExited", cancelled.result.processTreeExited))
            if (cancelled.result.timedOut) {
                val report = environment(access, inputPath, work).put("workspace", workspaceDescription(access))
                    .put("timeoutSeconds", timeout ?: JSONObject.NULL)
                    .put("exit", cancelled.result.exitCode).put("output", cancelled.result.stdout + cancelled.result.stderr)
                return ToolExecution(report.put("error", "timeout").toString(), status = ToolExecution.Status.FAILED, errorCode = "timeout")
            }
            throw cancelled
        } catch (failure: Exception) {
            fullOutput?.interrupted(failure.message.orEmpty()); fullOutput?.finish()
            throw failure
        }
        reportFirstOutput(result)
        fullOutput?.append(result.stdout); fullOutput?.append(result.stderr)
        fullOutput?.finish()?.let { trace?.event("shell.output", JSONObject().put("evidence",it).put("combinedStreams",true)) }
        trace?.event("shell.exited", JSONObject().put("pid", result.supervisorPid).put("exitCode", result.exitCode)
            .put("timedOut", result.timedOut)
            .put("stdoutTruncated", result.stdoutTruncated).put("stderrTruncated", result.stderrTruncated)
            .put("cancelRequested", cancellation.isCancelled).put("processTreeExited", result.processTreeExited))
        val report = environment(access, inputPath, work).put("workspace", workspaceDescription(access)).put("timeoutSeconds",timeout ?: JSONObject.NULL)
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

    }
}
