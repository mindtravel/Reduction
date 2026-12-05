package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * What a finished piece of work hands over, checked against what is really there. A file is in
 * the user's workspace folder, a card is in the card library, and an attachment is a text file in
 * the draft folder of a workspace that may not write its own folder.
 */
internal class ReportDeliverables(
    private val workspace: () -> WorkspaceAccess,
    private val draft: File?,
    private val cardExists: (String) -> Boolean
) {
    class Refused(message: String) : Exception(message)
    data class Verified(val kind: String, val name: String, val size: Long, val text: String? = null)

    fun verify(items: JSONArray): List<Verified> {
        val access = workspace()
        val seen = mutableSetOf<String>()
        return (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val kind = item.getString("kind")
            val name = item.getString("name").trim()
            fun refuse(reason: String): Nothing = throw Refused("交付物 ${index + 1}（$kind「${name.take(80)}」）：$reason")
            if (!seen.add("$kind\n$name")) refuse("重复声明")
            when (kind) {
                FILE -> {
                    if (!access.writable) refuse("这个工作区只读，文件不会出现在工作区文件夹里；把成果写成草稿目录里的文本文件，改用 attachment 声明")
                    val file = inside(File(access.root), name.removePrefix("/workspace/"))
                        ?: refuse("路径必须是工作区文件夹内的相对路径")
                    if (!file.isFile) refuse("工作区文件夹里没有这个文件。成果要写在工作区文件夹（/workspace）里，写在别处的先移过来再报告")
                    if (file.length() == 0L) refuse("文件是空的")
                    Verified(FILE, File(access.root).toPath().relativize(file.toPath()).joinToString("/"), file.length())
                }
                CARD -> {
                    if (!cardExists(name)) refuse("卡库里没有这张卡。写成之后用完整卡名再报告")
                    Verified(CARD, name, 0)
                }
                ATTACHMENT -> {
                    val file = draft?.let { inside(it, name) } ?: refuse("路径必须是草稿目录内的相对路径")
                    if (!file.isFile) refuse("草稿目录里没有这个文件")
                    if (file.length() == 0L) refuse("文件是空的")
                    if (file.length() > MAX_ATTACHMENT_BYTES) refuse("超过 $MAX_ATTACHMENT_BYTES 字节，附件只带得走文本")
                    val text = try {
                        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(file.readBytes())).toString()
                    } catch (_: CharacterCodingException) { refuse("不是 UTF-8 文本，附件只带得走文本") }
                    Verified(ATTACHMENT, file.name, file.length(), text)
                }
                else -> refuse("kind 只能是 file、card 或 attachment")
            }
        }
    }

    /** A real file under [root]; null when the path leaves it, also through a link. */
    private fun inside(root: File, path: String): File? {
        if (path.isEmpty() || path.any { it.isISOControl() } || File(path).isAbsolute) return null
        val base = root.toPath().toAbsolutePath().normalize()
        val target = base.resolve(path).normalize()
        if (target == base || !target.startsWith(base)) return null
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !target.toRealPath().startsWith(base.toRealPath())) return null
        return target.toFile()
    }

    companion object {
        const val FILE = "file"
        const val CARD = "card"
        const val ATTACHMENT = "attachment"
        const val MAX_ATTACHMENT_BYTES = 400_000L

        /** What the user is shown: only what was verified, written by the host. */
        fun listing(verified: List<Verified>): String {
            if (verified.isEmpty()) return ""
            val lines = verified.joinToString("\n") { when (it.kind) {
                FILE -> "- 文件：${it.name}（工作区文件夹，${it.size} 字节）"
                CARD -> "- 卡片：「${it.name}」"
                else -> "- 附件：${it.name}（全文见下，${it.size} 字节）"
            } }
            val texts = verified.filter { it.text != null }.joinToString("") { "\n\n---\n\n附件 ${it.name}：\n\n${it.text}" }
            return "\n\n$HEADING\n$lines$texts"
        }
        const val HEADING = "交付物（已核实）："
    }
}

/**
 * The report tool as the model sees it: finishing work states its deliverables, and the report is
 * accepted only when each of them exists. A refused report changes nothing and says which item failed.
 */
internal class VerifiedReportTools(
    private val core: HarnessTools,
    private val deliverables: ReportDeliverables
) : HarnessTools by core {
    override fun declarations(): List<ToolSpec> = core.declarations().map { if (it.name == REPORT) declared(it) else it }

    override fun prepare(calls: List<ToolCall>) = core.prepare(calls.map { if (it.name == REPORT) it.copy(arguments = split(it).first.toString()) else it })

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        if (call.name != REPORT) return core.execute(call, executionId, requestId)
        val (arguments, declared) = split(call)
        if (arguments.optString("state") == "ready") {
            if (declared == null) return HarnessToolResult(
                "state=ready 必须带 deliverables：列出这次交付的文件、卡片或附件；只有文字答复时传 []。", false, "invalid_arguments")
            val verified = try { deliverables.verify(declared) } catch (refused: ReportDeliverables.Refused) {
                return HarnessToolResult(refused.message.orEmpty() + "。报告没有提交，工作仍在进行。", false, "deliverable_missing")
            }
            arguments.put("summary", arguments.optString("summary") + ReportDeliverables.listing(verified))
        }
        return core.execute(call.copy(arguments = arguments.toString()), executionId, requestId)
    }

    private fun split(call: ToolCall): Pair<JSONObject, JSONArray?> {
        val arguments = JSONObject(call.arguments)
        return arguments to (arguments.remove("deliverables") as? JSONArray)
    }

    private fun declared(spec: ToolSpec): ToolSpec {
        val function = JSONObject(spec.toJson().getJSONObject("function").toString())
        function.put("description", function.optString("description") + " With state=ready, deliverables lists what this work hands over; " +
            "the host checks each item and refuses the report when one is missing. Only what is listed and verified counts as delivered, " +
            "so the summary must not promise a file or card that is not listed. List only what this work made itself: " +
            "something handed to another workspace with send_request is that workspace's to report, so do not wait for it.")
        function.getJSONObject("parameters").getJSONObject("properties").put("deliverables", JSONObject().put("type", "array").put("maxItems", 16)
            .put("description", "Required with state=ready; [] when the answer is the summary text alone. " +
                "file: a path inside the workspace folder (/workspace). card: the complete card name. " +
                "attachment: a UTF-8 text file in the ticket's draft directory, for a workspace whose folder is read-only; its text is delivered with the report.")
            .put("items", JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", JSONArray(listOf("kind", "name")))
                .put("properties", JSONObject()
                    .put("kind", JSONObject().put("type", "string").put("enum", JSONArray(listOf(
                        ReportDeliverables.FILE, ReportDeliverables.CARD, ReportDeliverables.ATTACHMENT))))
                    .put("name", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 400)))))
        return ToolSpec.fromDeclaration(JSONObject().put("type", "function").put("function", function))
    }

    companion object { const val REPORT = "orchestrator_report" }
}
