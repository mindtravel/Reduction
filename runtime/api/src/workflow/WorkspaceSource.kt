package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONObject

/** Persistent workspace identity; authorization generations are supplied separately by the host. */
data class WorkspaceRef(val id: String, val bindingId: String) {
    init { sourceIdentity(id, "workspace"); sourceIdentity(bindingId, "workspace binding") }
}

/** A resource belongs to its creating harness and persistent workspace. */
data class WorkspaceResultRef(val harnessId: String, val workspace: WorkspaceRef, val resource: String) {
    init {
        require(harnessId.matches(Regex("[a-z][a-z0-9-]{0,63}"))) { "Invalid workspace harness identifier" }
        sourceIdentity(resource, "resource")
        require(resource.length <= 1024) { "Workspace resource exceeds 1024 characters" }
    }

    fun toJson(): JSONObject = JSONObject().put("harnessId", harnessId)
        .put("workspaceId", workspace.id).put("workspaceIdentity", workspace.bindingId).put("resource", resource)

    companion object {
        val wireFields: Set<String> = setOf("harnessId", "workspaceId", "workspaceIdentity", "resource")

        fun fromJson(value: JSONObject): WorkspaceResultRef {
            require(value.keySet() == wireFields) {
                "Invalid workspace result reference fields"
            }
            return WorkspaceResultRef(value.getString("harnessId"),
                WorkspaceRef(value.getString("workspaceId"), value.getString("workspaceIdentity")), value.getString("resource"))
        }
    }
}

data class OriginalMessageRef(val libraryId: String, val conversationId: String, val messageId: String) {
    init {
        sourceIdentity(libraryId, "library"); sourceIdentity(conversationId, "conversation"); sourceIdentity(messageId, "message")
    }
}

enum class SourceMessageRole { USER, ASSISTANT, SYSTEM, TOOL }

data class OriginalAttachment(val id: String, val name: String, val mediaType: String, val sha256: String) {
    init {
        sourceIdentity(id, "attachment"); sourceIdentity(name, "attachment name"); sourceIdentity(mediaType, "attachment media type")
        require(sha256.matches(Regex("[a-f0-9]{64}"))) { "Attachment SHA256 must identify verified original bytes" }
    }
}

/** Immutable facts re-read from the chat host; never populated from model arguments. */
data class PersistedSourceMessage(
    val ref: OriginalMessageRef,
    val role: SourceMessageRole,
    val actorId: String,
    val atMillis: Long,
    val text: String,
    val originals: List<OriginalAttachment> = emptyList()
)

/**
 * Authenticate the caller and re-read the saved message and verified original bytes.
 * Invoke accept synchronously, once, while workspace and device authority remain
 * current through the receiver's commit. Do not wait for asynchronous work in accept.
 */
interface WorkspaceOriginalAccess {
    fun <T> withAuthorizedMessage(workspace: WorkspaceRef, reference: OriginalMessageRef,
                                  accept: (PersistedSourceMessage) -> T): T
}

private fun sourceIdentity(value: String, label: String) {
    require(value.isNotBlank() && value.none(Char::isISOControl)) { "Invalid $label identity" }
}
