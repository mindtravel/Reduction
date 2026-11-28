package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.core.settings.AgentDirectory
import com.mindtravel.reduction.harness.isArtifactPath
import com.mindtravel.reduction.model.chat.ChatImage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Reads and reconciles evidence from existing legacy executions. */
class AgentHarness(
    private val executor: StaffExecutor,
    private val directories: List<AgentDirectory> = emptyList(),
    private val projectWorkspaceScript: (() -> String)? = null
) {
    enum class State { RUNNING, DONE, LOST }

    /** What a run has done so far. */
    class Progress(
        val state: State,
        val exitCode: Int?,
        /** Everything the agent has said, in order. */
        val said: String,
        /** One line per tool call the agent has made. */
        val steps: List<String>,
        /** Errors reported by the run itself, such as the model refusing the request. */
        val errors: List<String>,
        /** What the agent returned as its answer, when its engine says so separately from what it said along the way. */
        val returned: String = "",
        /** What the agent left in its result file. */
        val resultFile: String = "",
        /** The pictures the agent left beside its result file, to be looked at. */
        val images: List<ChatImage> = emptyList(),
        /** Pictures it left that were not brought back: too many, or too large. */
        val skippedImages: List<String> = emptyList(),
        val toolEvidence: Map<String, String> = emptyMap(),
        val mountWarnings: List<String> = emptyList(),
        val diagnostics: List<String> = emptyList(),
        val cancelConfirmed: Boolean = false,
        val sourceEvents: List<String> = emptyList(),
        val readOnlyCommandRecovery: Boolean = false,
        val capturedReceipt: Boolean = false,
        val artifacts: Map<String, String> = emptyMap()
    ) {
        val succeeded: Boolean get() = state == State.DONE && exitCode == 0 && errors.isEmpty()
        val terminationConfirmed: Boolean get() = state == State.DONE || cancelConfirmed || (state == State.LOST && exitCode != null)

        fun succeededFor(write: Boolean) = succeeded || (!write && readOnlyCommandRecovery)

        /** The run was ended for taking too long. */
        val timedOut: Boolean get() = exitCode == TIMEOUT_EXIT

        /**
         * The result, as content only: what the process returned first, then the result file.
         * What was said along the way is the last resort, for engines that return nothing separately.
         */
        val content: String get() = returned.ifBlank { resultFile }.ifBlank { said }.trim()
    }

    val route: StaffExecutorRoute get() = executor.route
    val capturesFinalReceipt: Boolean get() = executor.capturesFinalReceipt

    internal fun routeIssue(expected: StaffExecutorRoute?): String? =
        if (expected != null && (!isConfigured || route != expected)) "原执行主机不可用，请恢复对应的主机设置与配对" else null

    private fun checkRoute(expected: StaffExecutorRoute?) {
        routeIssue(expected)?.let { error(it) }
    }

    fun projectWorkspace(op: String, project: String, workspace: String, scope: List<String>, seal: String = "",
        expected: StaffExecutorRoute? = null): JSONObject {
        checkRoute(expected)
        val script = requireNotNull(projectWorkspaceScript) { "主机缺少项目工作区脚本" }.invoke()
        val bound = workspaceDirectories(project, directories)
        val request = JSONObject().put("op", op).put("project", project).put("workspace", workspace)
            .put("scope", JSONArray(scope)).put("grants", JSONArray(bound.map { it.toJson() })).put("seal", seal)
            .put("excludedDirectories", JSONArray((directories - bound.toSet()).map { it.path }))
        val output = executor.projectWorkspace(script, request)
        val last = output.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty()
        return try {
            JSONObject(last).also { require(it.has("ok")) { "缺少工作区结果" } }
        } catch (e: Exception) {
            throw IllegalStateException("项目工作区没有返回有效结果：" + output.trim().takeLast(600), e)
        }
    }
    fun checkReady() = executor.checkReady()

    val isConfigured: Boolean get() = executor.isConfigured

    fun progress(folder: String, id: String, expected: StaffExecutorRoute? = null): Progress {
        checkRoute(expected)
        return executor.progress(folder, id)
    }

    fun stop(folder: String, id: String, expected: StaffExecutorRoute? = null): Boolean {
        checkRoute(expected)
        return executor.stop(folder, id)
    }

    /** WSL performs the optional diff inside the read-only reporting sandbox. Native staff deliver their own receipt. */
    fun changes(folder: String, expected: StaffExecutorRoute? = null): String {
        checkRoute(expected)
        return executor.changes(folder)
    }

    companion object {
        /** What the launcher's `timeout` exits with. */
        const val TIMEOUT_EXIT = 124
        private const val RESULT_FILE_MARK = "\n=====RESULT FILE=====\n"

        /** "=====IMAGE name type=====" before a picture in base64; "=====IMAGE SKIPPED name=====" for one left behind. */
        private val IMAGE_MARK = Regex("\\n=====IMAGE (SKIPPED )?([A-Za-z0-9._-]+)(?: (image/[a-z]+))?=====\\n")
        const val MAX_IMAGES = 4

        /** A path as the computer's shell should read it: "~/" at its start is the home directory there. */
        fun path(value: String): String = if (value.startsWith("~/")) "\"\$HOME\"/" + quote(value.removePrefix("~/")) else quote(value)

        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /** Withhold an unterminated stdout line while the executor can still append bytes. */
        fun eventFrames(bytes: ByteArray, terminal: Boolean): String = buildString {
            var start = 0
            var seq = 1
            for (end in bytes.indices) {
                if (bytes[end] == 10.toByte()) {
                    appendLine("EVENT64 ${seq++} " + Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end)))
                    start = end + 1
                }
            }
            if (terminal && start < bytes.size)
                appendLine("EVENT64 $seq " + Base64.getEncoder().encodeToString(bytes.copyOfRange(start, bytes.size)))
        }

        /** Reads launcher controls and numbered executor frames. */
        fun parse(output: String, capturedReceipt: Boolean = false): Progress {
            // Pictures come last, each under a line of its own; what is before them is as it always was.
            val images = ArrayList<ChatImage>()
            val skipped = ArrayList<String>()
            val marks = IMAGE_MARK.findAll(output).toList()
            for ((index, mark) in marks.withIndex()) {
                val name = mark.groupValues[2]
                if (mark.groupValues[1].isNotEmpty()) { skipped += name; continue }
                val end = marks.getOrNull(index + 1)?.range?.first ?: output.length
                val data = output.substring(mark.range.last + 1, end).filterNot { it.isWhitespace() }
                if (data.isNotEmpty() && images.size < MAX_IMAGES) images += ChatImage(name, mark.groupValues[3], data) else skipped += name
            }
            val text = if (marks.isEmpty()) output else output.substring(0, marks.first().range.first)
            val (events, resultFile) = text.split(RESULT_FILE_MARK, limit = 2).let { it[0] to it.getOrElse(1) { "" }.trim() }
            val lines = events.lines()
            var returned = ""
            val header = lines.firstOrNull { it.startsWith("STATE ") }?.removePrefix("STATE ")?.trim().orEmpty()
            val state = when {
                header == "running" -> State.RUNNING
                header.matches(Regex("done [0-9]+")) -> State.DONE
                header == "interrupted" || header == "cancelled" || header.matches(Regex("interrupted (130|137|143)")) -> State.LOST
                else -> error("执行主机暂未确认任务状态，将在下次轮询重查")
            }
            val exitCode = header.substringAfter(' ', "").toIntOrNull()

            val said = ArrayList<String>()
            val steps = LinkedHashMap<String, String>()
            val errors = ArrayList<String>()
            val commandErrors = ArrayList<String>()
            var lastCommandSucceeded = false
            var answeredAfterCommand = false
            val toolEvidence = linkedMapOf<String, String>()
            val pending = linkedMapOf<String, String>()
            val diagnostics = ArrayList<String>()
            val mountWarnings = ArrayList<String>()
            val sourceEvents = ArrayList<String>()
            val artifacts = linkedMapOf<String, String>()
            for (wire in lines) {
                if (!wire.startsWith("EVENT64 ")) {
                    when {
                        wire.startsWith("ARTIFACT ") -> {
                            val parts = wire.split(' ', limit = 3)
                            if (parts.size == 3 && parts[1].matches(Regex("[a-f0-9]{64}")) && isArtifactPath(parts[2]))
                                artifacts[parts[2]] = parts[1]
                        }
                        wire.startsWith("STDERR64 ") ->
                            diagnostics += String(Base64.getDecoder().decode(wire.removePrefix("STDERR64 ")), Charsets.UTF_8)
                        wire.startsWith("MOUNT_WARNING ") -> mountWarnings += wire.removePrefix("MOUNT_WARNING ")
                        wire.isBlank() || wire.startsWith("STATE ") || wire.startsWith("TIME ") -> Unit
                        wire.trimStart().startsWith("{") -> error("执行器事件缺少 EVENT64 序号，请同步更新执行主机")
                        wire.startsWith("harness：") || (exitCode != null && exitCode != 0) -> errors += wire
                    }
                    continue
                }
                val fields = wire.split(' ', limit = 3)
                require(fields.size == 3) { "Malformed executor event" }
                val sequence = fields[1].toInt()
                val line = String(Base64.getDecoder().decode(fields[2]), Charsets.UTF_8)
                if (sequence in 1..sourceEvents.size) {
                    check(sourceEvents[sequence - 1] == line) { "Changed executor event $sequence" }
                    continue
                }
                check(sequence == sourceEvents.size + 1) { "Missing executor event before $sequence" }
                sourceEvents += line
                val event = runCatching { JSONObject(line) }.getOrNull()
                if (event == null) {
                    if (line.startsWith("harness：") || (exitCode != null && exitCode != 0 && line.isNotBlank() && !line.startsWith("STATE ") && !line.startsWith("TIME "))) errors += line
                    continue
                }
                if (event.optString("type") == "error") {
                    errors += line
                    continue
                }
                // Claude Code: each turn is a message of blocks, and the last event carries what it returns.
                when (event.optString("type")) {
                    "turn.failed" -> { errors += line; continue }
                    "item.started", "item.completed" -> {
                        val item = event.optJSONObject("item") ?: continue
                        val completed = event.optString("type") == "item.completed"
                        when (item.optString("type")) {
                            "agent_message" -> if (completed) {
                                returned = item.optString("text")
                                answeredAfterCommand = returned.isNotBlank()
                                said += returned
                            }
                            "error" -> {
                                val message = item.optString("message")
                                if (message.startsWith("Model metadata for `") &&
                                    message.contains("` not found. Defaulting to fallback metadata;")) {
                                    said += "执行器提示：$message"
                                } else errors += line
                            }
                            "command_execution" -> {
                                val key = item.optString("id")
                                answeredAfterCommand = false
                                steps[key] = item.optString("command")
                                if (completed) {
                                    pending.remove(key)
                                    lastCommandSucceeded = item.optString("status") == "completed" && item.optInt("exit_code", -1) == 0
                                    if (lastCommandSucceeded) {
                                        toolEvidence["tool/$key"] = line
                                    } else commandErrors += line
                                } else pending[key] = line
                            }
                        }
                        continue
                    }
                    "assistant" -> {
                        val blocks = event.optJSONObject("message")?.optJSONArray("content") ?: continue
                        for (i in 0 until blocks.length()) {
                            val block = blocks.optJSONObject(i) ?: continue
                            when (block.optString("type")) {
                                "text" -> block.optString("text").takeIf { it.isNotBlank() }?.let { said += it }
                                "tool_use" -> {
                                    val input = block.optJSONObject("input")
                                    val what = input?.let { args ->
                                        args.optString("command").ifBlank { args.optString("file_path") }
                                            .ifBlank { args.optString("url") }.ifBlank { args.optString("pattern") }
                                            .ifBlank { args.toString() }
                                    }.orEmpty().replace('\n', ' ').take(120)
                                    steps[block.optString("id").ifBlank { "${steps.size}" }] = "${block.optString("name")}: $what"
                                }
                            }
                        }
                        continue
                    }
                    "result" -> {
                        returned = event.optString("result")
                        if (event.optBoolean("is_error")) errors += line
                        continue
                    }
                }
                val part = event.optJSONObject("part") ?: continue
                when (part.optString("type")) {
                    "text" -> part.optString("text").takeIf { it.isNotBlank() }?.let { returned = it; said += it }
                    "tool" -> {
                        val toolState = part.optJSONObject("state")
                        if (toolState?.optString("status") == "error") errors += line
                        val input = toolState?.optJSONObject("input")
                        val what = input?.let { args ->
                            args.optString("command").ifBlank { args.optString("filePath") }
                                .ifBlank { args.optString("url") }.ifBlank { args.optString("pattern") }
                                .ifBlank { args.toString() }
                        }.orEmpty().replace('\n', ' ').take(120)
                        val key = part.optString("callID").ifBlank { part.optString("id") }.ifBlank { "${steps.size}" }
                        when (toolState?.optString("status")) {
                            "completed" -> {
                                pending.remove(key)
                                if (toolState.optString("output").isNotBlank()) toolEvidence["tool/$key"] = line
                            }
                            "error" -> pending.remove(key)
                            else -> pending[key] = line
                        }
                        steps[key] = "${part.optString("tool")}: $what（${toolState?.optString("status").orEmpty()}）"
                    }
                }
            }
            // A later verified delivery goes to independent review; keep earlier failed attempts in the log.
            val recovered = exitCode == 0 && lastCommandSucceeded && answeredAfterCommand
            val readOnlyRecovery = state == State.DONE && exitCode == 0 && commandErrors.isNotEmpty() &&
                pending.isEmpty() && errors.isEmpty() && toolEvidence.isNotEmpty() && answeredAfterCommand
            if (recovered) diagnostics.addAll(commandErrors) else errors.addAll(commandErrors)
            if (state != State.RUNNING) pending.values.forEach { errors += "工具缺少终态：$it" }
            return Progress(state, exitCode, said.joinToString("\n"), steps.values.toList(), errors, returned, resultFile, images, skipped, toolEvidence, mountWarnings, diagnostics, cancelConfirmed = header == "cancelled", sourceEvents = sourceEvents, readOnlyCommandRecovery = readOnlyRecovery, capturedReceipt = capturedReceipt, artifacts = artifacts)
        }
    }
}
