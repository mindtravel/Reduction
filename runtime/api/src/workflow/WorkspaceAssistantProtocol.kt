package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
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
}
