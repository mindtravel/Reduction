package com.mindtravel.reduction.plugin.device.mika

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Delivers one already validated Mika call; transports differ only in how they reach Mika. */
interface MikaTransport {
    fun check(): JSONObject
    fun run(requestId: String, goal: String): JSONObject
    fun status(taskId: String, waitSeconds: Int?): JSONObject
    fun reply(taskId: String, action: String, text: String): JSONObject
    fun cancel(taskId: String): JSONObject
}

/** The single declaration, validation and receipt judgement for both the computer and Android ends. */
class MikaPhoneTools(private val transport: MikaTransport) {
    private val taskId = ToolParam("task_id", "提交任务时返回的 task_id")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun tools(): List<ChatTool> = listOf(
        tool(ToolSpec("mika_phone_task", "让已配对的 Android 手机上的 Mika 操作应用。提交后按 task_id 查询和核对结果。", listOf(
            ToolParam("goal", "具体目标和完成条件，最多 4000 字"),
            ToolParam("request_id", "可省略。要在断线后重试时使用该任务独有的重试标识，保持原值。查询请用回执里的 task_id。", false)
        )), metadata = CapabilityMetadata(provider = CapabilityProvider.DEVICE, resources = setOf(CapabilityResource.SCREEN, CapabilityResource.PROCESS))) { args ->
            val key = args.text("request_id")?.trim().orEmpty()
            require(key.length <= 256) { "request_id 最长为 256 个字符" }
            val id = when {
                key.isEmpty() -> UUID.randomUUID()
                uuid.matches(key.lowercase()) -> UUID.fromString(key)
                else -> UUID.nameUUIDFromBytes(("reduction.mika:" + key).toByteArray(Charsets.UTF_8))
            }.toString()
            call(id) { transport.run(id, args.requiredText("goal", 4000)) }
        },
        tool(ToolSpec("mika_phone_status", "查询手机任务。可等待状态变化，done 时读取结果。省略 task_id 可检查手机连接。", listOf(
            taskId.copy(required = false), ToolParam("wait_seconds", "等待状态变化的秒数，范围 1 至 50。省略时立即查询。", false, jsonType = JsonType.Integer)
        )), metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.DEVICE)) { args ->
            val id = args.text("task_id")?.also(::checkId)
            val wait = args.opt("wait_seconds")?.takeUnless { it == JSONObject.NULL }
            when {
                wait != null -> {
                    val seconds = (wait as? Number)?.toString()?.toIntOrNull()
                    require(id != null && seconds != null && seconds in 1..50) { "等待需要 task_id 和 1 至 50 的整数秒数" }
                    call(id) { transport.status(id, seconds) }
                }
                id != null -> call(id) { transport.status(id, null) }
                else -> call(null) { transport.check() }
            }
        },
        tool(ToolSpec("mika_phone_reply", "回应 Mika 的文字追问，或给执行中的任务补充指令。需要在手机确认的步骤由用户处理。", listOf(
            taskId, ToolParam("action", "answer 用于 waiting_for_answer，steer 用于补充指令", choices = listOf("answer", "steer")),
            ToolParam("text", "回复或补充指令")
        ))) { args ->
            val id = args.requiredText("task_id", 36).also(::checkId)
            val action = args.getString("action")
            require(action in setOf("answer", "steer")) { "action 应为 answer 或 steer" }
            val text = args.requiredText("text", if (action == "answer") 2000 else 4000)
            call(id, receipt = true) { transport.reply(id, action, text) }
        },
        tool(ToolSpec("mika_phone_cancel", "请求停止指定手机任务，随后查询最终状态。", listOf(taskId)),
            metadata = CapabilityMetadata(provider = CapabilityProvider.DEVICE, resources = setOf(CapabilityResource.SCREEN, CapabilityResource.PROCESS))) { args ->
            val id = args.requiredText("task_id", 36).also(::checkId)
            call(id, receipt = true) { transport.cancel(id) }
        }
    )

    private fun JSONObject.text(key: String): String? = if (isNull(key)) null else getString(key)
    private fun JSONObject.requiredText(key: String, max: Int): String = getString(key).trim().also {
        require(it.isNotEmpty() && it.length <= max) { "$key 需要 1 至 $max 个字符" }
    }
    private fun checkId(id: String) = require(uuid.matches(id)) { "需要 Mika 的小写 UUID" }

    private fun call(taskId: String?, receipt: Boolean = false, request: () -> JSONObject): ToolExecution =
        complete(request(), taskId, receipt)

    private fun complete(response: JSONObject, taskId: String?, receipt: Boolean): ToolExecution {
        val error = response.optJSONObject("error")?.optString("code")?.takeIf(String::isNotBlank)
        if (error != null) {
            if (taskId != null && !response.has("task_id")) response.put("task_id", taskId)
            return ToolExecution(response.toString(), status = ToolExecution.Status.FAILED, errorCode = error)
        }
        if (taskId != null && response.optString("task_id") != taskId)
            return failure("mika_protocol", "Mika 返回的任务编号与请求不一致", taskId)
        if (receipt) {
            val accepted = response.opt("accepted")
            if (accepted !is Boolean) return failure("mika_protocol", "Mika 返回的任务状态或回执无效", taskId)
            return if (accepted) ToolExecution(response.toString())
                else ToolExecution(response.toString(), status = ToolExecution.Status.FAILED, errorCode = "mika_rejected")
        }
        if (taskId == null) return ToolExecution(response.toString())
        val status = (response.opt("status") as? String)?.takeIf(String::isNotBlank)
            ?: return failure("mika_protocol", "Mika 返回的任务状态或回执无效", taskId)
        return if (status == "failed" || status == "cancelled")
            ToolExecution(response.toString(), status = ToolExecution.Status.FAILED, errorCode = "mika_$status")
        else ToolExecution(response.toString())
    }

    private fun failure(code: String, message: String, id: String?): ToolExecution {
        val error = JSONObject().put("error", JSONObject().put("code", code).put("message", message))
        if (id != null) error.put("task_id", id)
        return ToolExecution(error.toString(), status = ToolExecution.Status.FAILED, errorCode = code)
    }

    private fun tool(declaration: ToolSpec, metadata: CapabilityMetadata = CapabilityMetadata(provider = CapabilityProvider.DEVICE), execute: (JSONObject) -> ToolExecution) = object : ChatTool {
        override val metadata = metadata
        override val spec = declaration
        override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            val args = JSONObject(argumentsJson)
            // The desktop chat registry adds a user-facing summary to every built-in tool.
            args.remove("summary")
            require(args.keySet().all { key -> declaration.parameters.any { it.name == key } }) { "未知的 Mika 参数" }
            return try {
                execute(args)
            } catch (problem: ToolProblem) {
                ToolExecution(ToolFailures.textFor(problem, declaration.name, ToolFailures.schemaOf(declaration)),
                    status = ToolExecution.Status.FAILED, errorCode = problem.code)
            }
        }
    }
}

/** The official CLI handles USB device selection, authentication, temporary forwards and redaction. */
internal class MikaCliTransport(private val readEndpoint: () -> ToolEndpoint = { ToolEndpoint("", "") }) : MikaTransport {
    // Each CLI can wait for its stdin while another invocation is draining stdout.
    private val pipes = Executors.newCachedThreadPool { Thread(it, "mika-cli-io").apply { isDaemon = true } }

    private data class Command(val args: List<String>, val input: String? = null)

    override fun check(): JSONObject = invoke(Command(listOf("doctor")))
    override fun run(requestId: String, goal: String): JSONObject =
        invoke(Command(listOf("task", "run", "--request-id", requestId, "--goal-file", "-"), goal))
    override fun status(taskId: String, waitSeconds: Int?): JSONObject =
        if (waitSeconds != null) invoke(Command(listOf("task", "wait", taskId, "--timeout", waitSeconds.toString())))
        else invoke(Command(listOf("task", "status", taskId)))
    override fun reply(taskId: String, action: String, text: String): JSONObject =
        invoke(Command(listOf("task", action, taskId, "--text-file", "-"), text))
    override fun cancel(taskId: String): JSONObject = invoke(Command(listOf("task", "cancel", taskId)))

    private fun invoke(command: Command): JSONObject {
        val executable = System.getenv("REDUCTION_MIKA_CLI")?.takeIf(String::isNotBlank) ?: "mika"
        val (address, tokenFile) = readEndpoint()
        val args = buildList {
            add(executable)
            add("--json")
            if (address.isNotBlank() && tokenFile.isNotBlank()) addAll(listOf("--url", address, "--token-file", tokenFile))
            addAll(command.args)
        }
        val builder = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeAll(setOf("REDUCTION_TASK_MODEL_API","REDUCTION_MIKA_URL","REDUCTION_MIKA_TOKEN_FILE"))
        val process = try {
            builder.start()
        } catch (_: IOException) {
            throw ToolProblem("cli_unavailable", "无法启动官方 Mika CLI。请安装 mika-phone-cli 或设置 REDUCTION_MIKA_CLI。")
        }
        val limit = 512 * 1024
        val output = CompletableFuture.supplyAsync({
            process.inputStream.use { stream ->
                stream.readNBytes(limit + 1).also { if (it.size > limit) process.destroyForcibly() }
            }
        }, pipes)
        val input = CompletableFuture.runAsync({
            process.outputStream.use { stream -> command.input?.let { stream.write(it.toByteArray(Charsets.UTF_8)) } }
        }, pipes)
        try {
            if (!process.waitFor(85, TimeUnit.SECONDS)) {
                throw ToolProblem("cli_timeout", "等待 Mika CLI 超时。请使用原 task_id 查询手机上的任务状态。")
            }
            val bytes = output.get(3, TimeUnit.SECONDS)
            if (bytes.size > limit) throw ToolProblem("cli_output", "Mika CLI 返回内容过大")
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                ?: throw ToolProblem("cli_output", "Mika CLI 未返回有效 JSON。请核对已安装的 CLI 版本。")
            input.get(3, TimeUnit.SECONDS)
            return json
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (problem: ToolProblem) {
            throw problem
        } catch (_: Exception) {
            throw ToolProblem("cli_io", "未能读取 Mika 回执。请按原 task_id 查询。")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
