package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * The inner workspace tool protocol the desktop and its paired phone both speak.
 *
 * The field sets below are the single definition both sides validate against. A change to the
 * tool names, an argument set, a required list, or a nested attachment/reference shape is a
 * protocol change: bump [PROTOCOL] and refresh [SHAPE_DIGEST] in the same edit.
 * See docs/app/desktop-host/phone-workspace-protocol.md.
 */
object WorkspaceAssistantProtocol {
    const val PROTOCOL = "superagent-assistant-v2"

    /**
     * Digest of [shapeManifest]. A mismatch means the declared shape changed: bump [PROTOCOL]
     * and update this constant, then update docs/app/desktop-host/phone-workspace-protocol.md.
     */
    const val SHAPE_DIGEST = "e0065a0158912509b109352e2fca2dc497e8caf450763df822175feaaad7f669"

    const val SEND_REQUEST = "send_request"
    const val READ_RESULT = "read_result"
    const val ASK_WORKSPACE = "ask_workspace"

    /** Exact argument fields for each workspace tool. */
    val fields: Map<String, Set<String>> = linkedMapOf(
        SEND_REQUEST to setOf("project", "brief", "attachments"),
        READ_RESULT to setOf("project", "query", "reference"),
        ASK_WORKSPACE to setOf("project", "question"),
    )

    /** Exact fields each workspace tool requires. A hand-over is a complete brief, never a bare pointer. */
    val required: Map<String, Set<String>> = linkedMapOf(
        SEND_REQUEST to setOf("project", "brief"),
        READ_RESULT to setOf("project"),
        ASK_WORKSPACE to setOf("project", "question"),
    )

    /**
     * Exact fields on one `send_request` attachment item. The assistant also names a file it
     * already receives as `{name, ref}`, where `ref` is the attachment id from the user's
     * attachment manifest or the `media:<id>` a card reader shows.
     */
    val attachmentFields: Set<String> = setOf("name", "text", "ref")

    /** Exact fields one attachment item requires; [attachmentFields] says which form it takes. */
    val attachmentRequired: Set<String> = setOf("name")

    /** Exact fields on a nested `read_result` result reference. */
    val referenceFields: Set<String> = WorkspaceResultRef.wireFields

    /** The field names in a declaration's `required` array. */
    fun requiredFields(array: JSONArray): Set<String> = (0 until array.length()).map { array.getString(it) }.toSet()

    /** Deterministic text form of the declared shape; see [SHAPE_DIGEST]. */
    fun shapeManifest(): String = buildString {
        for (tool in fields.keys.sorted()) {
            append("tool ").append(tool).append('\n')
            append("fields ").append(fields.getValue(tool).sorted().joinToString(",")).append('\n')
            append("required ").append(required.getValue(tool).sorted().joinToString(",")).append('\n')
        }
        append("attachments.fields ").append(attachmentFields.sorted().joinToString(",")).append('\n')
        append("attachments.required ").append(attachmentRequired.sorted().joinToString(",")).append('\n')
        append("reference.fields ").append(referenceFields.sorted().joinToString(",")).append('\n')
        append("reference.required ").append(referenceFields.sorted().joinToString(",")).append('\n')
    }

    fun shapeDigest(): String = MessageDigest.getInstance("SHA-256")
        .digest(shapeManifest().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    const val ATTACHMENT_NAME_MAX = 120
    const val ATTACHMENT_REF_MAX = 256

    /**
     * The first problem with a `send_request` attachment list, as the message the user sees, or
     * null when it is well formed. [files] admits the `{name, path}` form, [references] the
     * `{name, ref}` form. Both the desktop and the paired phone report this one wording.
     */
    fun attachmentsProblem(items: JSONArray, files: Boolean, references: Boolean): String? {
        if (items.length() == 0) return "attachments 不能是空数组；没有附件时不要带这个参数"
        val seen = mutableSetOf<String>()
        for (index in 0 until items.length()) {
            val item = index + 1
            val value = items.opt(index) as? JSONObject ?: return "附件 $item：每项必须是对象"
            val shape = value.keys().asSequence().toSet()
            val byPath = files && shape == setOf("name", "path")
            val byRef = references && shape == setOf("name", "ref")
            if (shape != setOf("name", "text") && !byPath && !byRef) return when {
                files -> "附件 $item：写 name 和 text（你写的正文），或 name 和 path（已有的文件），二选一"
                references -> "附件 $item：写 name 和 text（你写的正文），或 name 和 ref（你已经在清单或卡文里看到的文件），二选一"
                else -> "附件 $item：只能包含 name 和 text"
            }
            val name = value.opt("name") as? String ?: return "附件 $item：name 必须是文本"
            val label = "附件 $item「${name.take(20)}」"
            when {
                name.isEmpty() -> return "$label：name 不能为空"
                name.length > ATTACHMENT_NAME_MAX -> return "$label：name 最多 $ATTACHMENT_NAME_MAX 个字符"
                name == "." || name == ".." -> return "$label：name 不能是 . 或 .."
                name.any { it == '/' || it == '\\' } -> return "$label：name 不能包含 / 或 \\"
                name.any { it.isISOControl() } -> return "$label：name 不能包含控制字符"
            }
            if (!seen.add(name)) return "$label：name 与前面的附件重复"
            if (byPath) {
                (value.opt("path") as? String)?.takeIf { it.isNotBlank() }
                    ?: return "$label：path 必须是文件路径"
                continue
            }
            if (byRef) {
                val raw = value.opt("ref")
                if (raw is JSONObject) {
                    // A deliverable reference, exactly as read_result returned it.
                    try { WorkspaceResultRef.fromJson(raw) } catch (_: IllegalArgumentException) {
                        return "$label：ref 的结果引用格式无效"
                    } catch (_: org.json.JSONException) {
                        return "$label：ref 的结果引用格式无效"
                    }
                    continue
                }
                if (raw !is String) return "$label：ref 必须是附件 id 或结果引用"
                val ref = raw.trim().takeIf { it.isNotEmpty() } ?: return "$label：ref 必须是附件 id"
                if (ref.length > ATTACHMENT_REF_MAX || ref.any { it.isISOControl() }) return "$label：ref 无效"
                continue
            }
            val text = value.opt("text") as? String ?: return "$label：text 必须是文本"
            if (text.isBlank()) return "$label：text 不能为空"
        }
        return null
    }
}
