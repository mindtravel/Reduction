package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray

/**
 * The inner workspace tool protocol the desktop and its paired phone both speak.
 *
 * The field sets below are the single definition both sides validate against. A change to the
 * tool names, an argument set, a required list, or a nested attachment/reference shape is a
 * protocol change: bump [PROTOCOL] and refresh [SHAPE_DIGEST] in the same edit.
 * See docs/app/desktop-host/phone-workspace-protocol.md.
 */
object WorkspaceAssistantProtocol {
    const val PROTOCOL = "superagent-assistant-v1"
    const val SEND_REQUEST = "send_request"
    const val READ_RESULT = "read_result"

    /** Exact argument fields for each workspace tool. */
    val fields: Map<String, Set<String>> = linkedMapOf(
        SEND_REQUEST to setOf("project", "attachments"),
        READ_RESULT to setOf("project", "query", "reference"),
    )

    /** Exact fields every workspace tool requires. */
    val required: Set<String> = setOf("project")

    /** Exact fields on one `send_request` attachment item. */
    val attachmentFields: Set<String> = setOf("name", "text")

    /** Exact fields one attachment item requires. */
    val attachmentRequired: Set<String> = setOf("name", "text")

    /** Exact fields on a nested `read_result` result reference. */
    val referenceFields: Set<String> = WorkspaceResultRef.wireFields

    /** The field names in a declaration's `required` array. */
    fun requiredFields(array: JSONArray): Set<String> = (0 until array.length()).map { array.getString(it) }.toSet()
}
