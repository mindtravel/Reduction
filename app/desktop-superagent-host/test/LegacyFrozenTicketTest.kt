package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceConversationSource
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * A ticket written before hand-overs named their files still opens. Its frozen snapshot is
 * verified against the trigger's own stored manifest, not against the live user message.
 */
class LegacyFrozenTicketTest {
    @get:Rule val folder = TemporaryFolder()

    private fun digest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun anOldTicketSnapshotIsVerifiedAgainstItselfAfterTheMessageIsGone() {
        val root = folder.newFolder()
        val store = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))
        val binding = DesktopWorkspaceBinding("personal", AssistantWorkspaceRef("personal", "binding-1"),
            folder.newFolder("workspace"), "library")
        val reference = AssistantMessageRef("library", "assistant-main", "message-1")
        val thread = AssistantIngress.thread(reference).id
        val at = 123456L
        val bytes = "旧工单冻结的原件".toByteArray()
        val attachment = OriginAttachment("attachment-1", "旧报告.txt", "text/plain", digest(bytes))
        val objects = folder.newFolder("objects")
        val origin = DispatchOrigin(reference.messageId, at, listOf(attachment),
            libraryId = reference.libraryId, conversationId = reference.conversationId)
        val captured = File.createTempFile("legacy", ".txt").apply { writeBytes(bytes) }
        val row = TaskOriginals.captureAttachment(objects, origin, attachment, captured)
        val manifest = listOf(linkedMapOf(
            "id" to attachment.id, "name" to attachment.name,
            "mediaType" to attachment.mediaType, "sha256" to attachment.sha256))
        val trigger = Trigger(
            id = AssistantIngress.triggerId(reference), source = AssistantIngress.SOURCE,
            threads = listOf(ThreadRef(AssistantIngress.SOURCE, thread)),
            actor = ActorRef(AssistantIngress.SOURCE, "library-owner"), human = true,
            at = instantTime(java.time.Instant.ofEpochMilli(at)),
            text = "这张工单在改规则之前就写好了，冻结快照要能自己对自己校验。",
            meta = linkedMapOf("libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                "originMessageId" to reference.messageId, "workspaceId" to binding.workspace.id,
                "workspaceBinding" to binding.workspace.bindingId, "attachments" to manifest),
            channel = ChannelRef(AssistantIngress.SOURCE, thread, linkedMapOf(
                "libraryId" to reference.libraryId, "conversationId" to reference.conversationId,
                "originMessageId" to reference.messageId, "originAt" to at.toString())))
        val saved = JSONObject().put("libraryId", binding.libraryId)
            .put("workspaceId", binding.workspace.id).put("workspaceBinding", binding.workspace.bindingId)
            .put("triggerId", trigger.id).put("messageId", reference.messageId).put("at", at)
            .put("textDigest", key(trigger.text)).put("chatAttachments", JSONArray().put(row))
        val source = WorkspaceConversationSource(binding, store, object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T = error("not used")
        }, { error("not used") }, WorkspaceAttachmentCapture { _, _, _ -> JSONArray() }, {}, { null })

        val frozen = source.verifiedFrozenOriginal(trigger, reference, saved, objects)
        assertEquals(1, frozen.size)
        assertEquals(attachment.sha256, frozen.single().getString("sha256"))

        val tampered = JSONObject(saved.toString())
        tampered.getJSONArray("chatAttachments").getJSONObject(0).put("name", "换了名字.txt")
        assertThrows(RuntimeException::class.java) {
            source.verifiedFrozenOriginal(trigger, reference, tampered, objects)
        }
    }
}
