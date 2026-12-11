package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.shellPath
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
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
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** One disconnected Shell process per call. Its only host RPC is this node's card dispatcher. */
internal class WorkspaceBash(
    private val platform: CompanyPlatform,
    private val cancellation: CancelSignal,
    private val checkAccess: () -> Unit,
    private val privateRoots: List<File>,
    private val ticketFolder: File,
    private val originals: WorkspaceShellInputs,
    private val cardsAvailable: () -> Boolean,
    private val cards: WorkspaceCardCommand,
    private val mayManageWorkspace: () -> Boolean = { false },
    private val updateWorkspaceAccess: ((Boolean) -> Unit)? = null,
    private val workingDirectory: File? = null,
    private val environmentVariables: () -> Map<String,String> = { emptyMap() },
    private val onUnconfirmedStop: (() -> Unit)? = null,
    private val supervisor: WorkspaceCommandSupervisor,
    private val shellDefaultTimeoutSeconds: Int = 35,
    private val shellMaximumTimeoutSeconds: Int = 300,
) : WorkspaceShellTool {
    override val metadata = CapabilityMetadata(provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PATHS, CapabilityResource.PROCESS))
    private val nativeWorkPath:String? by lazy { workingDirectory?.let { platform.shellPath(it.path) } }
    override fun beginNode() = cards.beginNode()
    override var diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
    override var processStarted: (() -> Unit)? = null
    override val spec get() = specification

    private fun canManageWorkspace() = updateWorkspaceAccess != null && mayManageWorkspace()

    // Work that may write the user's folder starts in it, so what it writes is what the user sees.
    override fun environment() = originals.description().let { workspace ->
        JSONObject().put("cwd",if(nativeWorkPath!=null && workspace.getBoolean("writable")) "/workspace" else nativeWorkPath ?: "/work")
            .put("input",JSONObject().put("path","/input").put("writable",false))
            .put("work",JSONObject().put("path","/work").put("writable",true)).put("workspace",workspace) }
        .put("network",false).put("defaultTimeoutSeconds",shellDefaultTimeoutSeconds)
        .put("maximumTimeoutSeconds",shellMaximumTimeoutSeconds)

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
        // The command reaches the sandbox as a file, so its length is not limited here.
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
        val work = Files.createDirectories((workingDirectory ?: com.mindtravel.reduction.runtime.workspace.TaskOriginals.workFolder(folder.toFile())).toPath().toAbsolutePath().normalize())
        require(Files.isDirectory(work, NOFOLLOW_LINKS) && work.toRealPath() == work) { "工单工作目录不可用" }
        if(workingDirectory!=null)require(!folder.startsWith(work) && !work.startsWith(folder)) { "Private tool state cannot overlap the working root" }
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
        val process = try {
            supervisor.start()
        } catch (e: Exception) {
            trace?.failure("shell.launch.failed",e)
            fullOutput?.interrupted("executor did not start")
            fullOutput?.finish()
            throw ToolProblem("executor_unavailable", "无法启动受限 Bash：${e.message}")
        }
        trace?.event("shell.started", environment().put("command",command).put("timeoutSeconds",timeout)
            .put("pid",process.pid()).put("scope","executor_process")
            .put("executorHost",if (platform.windows) "windows_wsl_bridge" else "linux_scope_process"))
        val stopped = AtomicReference<Exception?>()
        val stoppingSince = AtomicReference<Long?>()
        fun requestStop(reason: String) {
            if (!stoppingSince.compareAndSet(null, System.nanoTime())) return
            thread(name = "card-bash-stop", isDaemon = true) {
                try {
                    trace?.event("shell.stop.requested", JSONObject().put("reason", reason).put("pid", process.pid()))
                } finally {
                    // EOF lets the Linux supervisor reap its namespace before the launcher leaves.
                    runCatching { process.outputStream.close() }
                }
            }
        }
        val output = StringBuilder()
        var truncated = false
        var outputFailed = false
        val capture = thread(name = "card-bash-output", isDaemon = true) {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { stream ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val size = stream.read(chunk)
                        if (size < 0) break
                        fullOutput?.append(String(chunk,0,size))
                        val keep = minOf(size, 65536 - output.length)
                        output.append(chunk, 0, keep)
                        if (keep < size) truncated = true
                    }
                }
            } catch (error: IOException) {
                outputFailed = true
                fullOutput?.interrupted(error.message.orEmpty())
                trace?.failure("shell.output.interrupted",error)
            } finally {
                fullOutput?.finish()?.let { trace?.event("shell.output", JSONObject().put("evidence",it).put("combinedStreams",true)) }
            }
        }
        val managed = processStarted != null
        val launchConfirmed = AtomicBoolean()
        val watcher = thread(name = "card-bash-lease", isDaemon = true) {
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (managed) 20 else timeout.toLong() + 10)
                while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                    val since = stoppingSince.get()
                    if (since != null) {
                        if (System.nanoTime() - since >= TimeUnit.SECONDS.toNanos(12)) {
                            process.destroyForcibly()
                            break
                        }
                    } else {
                        try {
                            access.check()
                            if (System.nanoTime() >= deadline && (!managed || !launchConfirmed.get()))
                                throw ToolProblem("timeout", if (managed) "受限 Bash 启动未确认" else "Shell 超过本次 $timeout 秒限时")
                        } catch (error: Exception) {
                            stopped.set(error)
                            requestStop("access_or_deadline")
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // The caller finished.
            }
        }
        val cancel = cancellation.onCancel { requestStop("cancelled") }
        val marker = UUID.randomUUID().toString()
        val exitToken = UUID.randomUUID().toString()
        val terminalPrefix = "EXIT $exitToken "
        val rejectionPrefix = "NOT_STARTED $exitToken "
        val stream = process.inputStream.bufferedReader(Charsets.UTF_8)
        var submissionAttempted = false
        var ready = false
        var terminal: JSONObject? = null
        var rejected: JSONObject? = null
        fun takeTerminal(value: String): Boolean {
            if (!ready && !launchConfirmed.get() && value.startsWith(rejectionPrefix)) {
                val receipt = JSONObject(value.removePrefix(rejectionPrefix))
                require(receipt.getString("stage") == "before_worker_spawn" && receipt.getLong("supervisorLinuxPid") > 0 &&
                    receipt.getString("error").isNotBlank())
                rejected = receipt
                return true
            }
            if (!value.startsWith(terminalPrefix)) return false
            val receipt = JSONObject(value.removePrefix(terminalPrefix))
            val pids = receipt.getJSONArray("observedLinuxPids")
            require(receipt.opt("timedOut") is Boolean && receipt.getLong("supervisorLinuxPid") > 0 &&
                pids.length() in 1..128 && (0 until pids.length()).all { pids.opt(it) is Number && pids.getLong(it) > 0 })
            terminal = receipt
            return true
        }
        var failure: Exception? = null
        try {
            val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
            fun send(message: JSONObject) {
                val payload = message.toString()
                submissionAttempted = true
                input.write(payload); input.write("\n"); input.flush()
            }
            send(JSONObject().put("command", command).put("input", inputPath.toString()).put("work", work.toString())
                .put("nativeWork",workingDirectory!=null).put("privateTools",ticketFolder.absolutePath).put("environment",JSONObject(variables))
                .put("outputMarker", marker).put("exitToken", exitToken)
                .put("managedJob", managed)
                .put("private", JSONArray(privateRoots.map { it.absolutePath }))
                .put("timeoutSeconds",timeout).put("workspaceWritable",access.writable).put("excluded",access.excluded)
                .put("workspace",access.root.toString())
                .apply { if (access.additional.isNotEmpty()) put("mounts", JSONArray(access.additional.map { mount ->
                    JSONObject().put("path", mount.path).put("source", mount.source.toString())
                        .put("writable", mount.writable).put("excluded", mount.excluded)
                })) }
                .apply { if (cardsAvailable()) put("cli", cli) })
            val first = frame(stream)
            if (first == "READY") {
                ready = true
                launchConfirmed.set(true)
                trace?.event("shell.sandbox.ready", JSONObject().put("pid", process.pid()))
                processStarted?.invoke()
            } else if (first != null) takeTerminal(first)
            var calls = 0
            while (ready) {
                val frame = frame(stream) ?: break
                if (takeTerminal(frame)) break
                if (stoppingSince.get() != null) continue
                require(++calls <= 24) { "Bash 中单次最多调用 24 个卡片命令" }
                access.check()
                val result = try { cards.execute(JSONObject(frame),trace) }
                    catch (e: org.json.JSONException) { ToolExecution("卡片命令格式无效", status=ToolExecution.Status.FAILED) }
                    catch (e: IllegalArgumentException) { ToolExecution(e.message ?: "卡片命令格式无效", status=ToolExecution.Status.FAILED) }
                send(JSONObject().put("ok", result.status == ToolExecution.Status.SUCCEEDED).put("text", result.text))
            }
        } catch (e: IOException) {
            failure = ToolProblem(if (ready) "executor_error" else "executor_unavailable", "受限 Bash 通道中断：${e.message}")
        } catch (e: Exception) {
            failure = e
        } finally {
            if (failure != null && terminal == null && rejected == null && process.isAlive) {
                requestStop("control_failed")
                // Card RPC may have failed while the command was active. Keep the control
                // reader open long enough to collect the supervisor's exit frame.
                runCatching {
                    while (true) {
                        val value = frame(stream) ?: break
                        if (takeTerminal(value)) break
                    }
                }
            }
            if (!process.waitFor(12, TimeUnit.SECONDS)) process.destroyForcibly()
            val launcherExited = process.waitFor(3, TimeUnit.SECONDS)
            // After launcher exit, waitFor returns immediately on the watcher's next iteration.
            // Interrupting an authorization read here could replace a successful command with an I/O error.
            if (!launcherExited) watcher.interrupt()
            cancel.close()
            runCatching { stream.close() }
            runCatching { process.outputStream.close() }
            capture.join(3000)
            val receipt = terminal
            val transportClosed = launcherExited && !capture.isAlive && !outputFailed
            val confirmed = receipt != null && transportClosed
            val neverStarted = rejected != null && transportClosed && process.exitValue() == 125 && !ready
            val observed = JSONObject().put("pid",process.pid()).put("scope","executor_process")
                .put("cancelRequested",cancellation.isCancelled).put("outputReaderStopped",!capture.isAlive)
                .put("processStopped",launcherExited).put("sandboxReady",ready)
                .put("workerStarted",if (neverStarted) false else if (ready || confirmed) true else JSONObject.NULL)
                .apply { if (!neverStarted) put("processTreeExited",confirmed) }
                .put("executorHost",if (platform.windows) "windows_wsl_bridge" else "linux_scope_process")
            if (launcherExited) observed.put("exitCode", process.exitValue())
            if (receipt != null) observed.put("timedOut", receipt.getBoolean("timedOut"))
                .put("supervisorLinuxPid", receipt.getLong("supervisorLinuxPid"))
                .put("observedLinuxPids", receipt.getJSONArray("observedLinuxPids"))
            if (neverStarted) trace?.event("shell.launch.rejected", observed
                .put("stage","before_worker_spawn").put("supervisorLinuxPid",rejected!!.getLong("supervisorLinuxPid"))
                .putOpt("directoryField",rejected!!.opt("directoryField")).put("reason",rejected!!.getString("error")))
            else if (confirmed) trace?.event("shell.exited", observed.put("modelOutputTruncated",truncated))
            else trace?.event("shell.stop.unconfirmed", observed.put("reason", when {
                !launcherExited -> "launcher_running"
                receipt == null -> "supervisor_receipt_missing"
                else -> "output_incomplete"
            }), "effect_unknown")
            if (capture.isAlive) {
                val unfinished = runCatching { fullOutput?.interrupted("output reader still running after stop"); true }.getOrDefault(false)
                if (unfinished) trace?.event("shell.output.incomplete",JSONObject().put("reason","output thread still active"),"incomplete")
            }
            if (!confirmed && !neverStarted && submissionAttempted) {
                onUnconfirmedStop?.invoke()
                throw ToolProblem("stop_unconfirmed", "未收到受限 Bash 的完整进程退出凭据")
            }
        }
        val collectedCancellation = managed && ready && cancellation.isCancelled
        if (!collectedCancellation) {
            stopped.get()?.let { throw it }
            cancellation.ensureActive()
            failure?.let { throw it }
        }
        if (!ready) throw ToolProblem("executor_unavailable", rejected?.getString("error") ?: output.toString().ifBlank { "受限 Bash 执行端不可用" })
        if (!collectedCancellation) access.check()
        // Windows can report WSL startup diagnostics on stderr before the isolated Bash starts.
        val start = output.indexOf(marker + "\n")
        if (start < 0) throw ToolProblem("executor_error", "受限 Bash 的输出通道未就绪")
        val exit = process.exitValue()
        val report = environment().put("workspace",access.description()).put("timeoutSeconds",if (managed) JSONObject.NULL else timeout)
            .put("exit", exit).put("output", output.substring(start + marker.length + 1)).put("truncated", truncated)
        if (collectedCancellation)
            return ToolExecution(report.put("error","cancelled").toString(), status = ToolExecution.Status.FAILED, errorCode = "cancelled")
        if (requireNotNull(terminal).getBoolean("timedOut"))
            return ToolExecution(report.put("error","timeout").toString(), status = ToolExecution.Status.FAILED, errorCode = "timeout")
        return if (exit == 0) ToolExecution(report.toString())
            else ToolExecution(report.toString(), status = ToolExecution.Status.FAILED, errorCode = "command_failed")
    }

    private fun frame(stream: BufferedReader): String? {
        val text = StringBuilder()
        while (true) {
            val c = stream.read()
            if (c == -1) { require(text.isEmpty()) { "卡片命令传输未完成" }; return null }
            if (c == 10) return text.toString()
            require(text.length < 8 * 1024 * 1024) { "卡片命令过大" }
            text.append(c.toChar())
        }
    }

    companion object {
        fun supervisor(platform: CompanyPlatform) = platform.workspaceSupervisor(bootstrap)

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

        private fun resource(name: String) = requireNotNull(WorkspaceBash::class.java.getResourceAsStream("/card-cli/$name"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        private val cli by lazy { resource("reduction") }
        private val bootstrap by lazy {
            val encoded = Base64.getEncoder().encodeToString(resource("sandbox.py").toByteArray(Charsets.UTF_8))
            "import base64;exec(base64.b64decode('$encoded'))"
        }
    }
}
