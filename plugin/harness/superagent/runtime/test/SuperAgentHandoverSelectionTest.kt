package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * docs/plugin/harness/assistant-live-conversation.md 「交付带哪些文件」 BF04: the trigger keeps
 * only the attachments a hand-over names, and none when it names nothing.
 */
class SuperAgentHandoverSelectionTest {
    private val workspace = AssistantWorkspaceRef("personal", "binding-1")
    private val reference = AssistantMessageRef("library", "assistant-main", "message-1")
    private val originals = listOf(
        AssistantOriginal("attachment-1", "one.txt", "text/plain", "a".repeat(64)),
        AssistantOriginal("attachment-2", "two.txt", "text/plain", "b".repeat(64)))
    private val host = object : AssistantIngressHost {
        override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                               accept: (PersistedAssistantMessage) -> T): T = accept(
            PersistedAssistantMessage(reference, AssistantMessageRole.USER, "library-owner", 123L, "用户原话", originals))
    }

    private fun submitted(selection: Set<String>?): Trigger {
        var captured: Trigger? = null
        val ingress = AssistantIngress(workspace, host) { trigger -> captured = trigger; "stored" }
        ingress.submit(reference, "把用户点名的文件整理成完整说明。", selection = selection)
        return requireNotNull(captured)
    }

    @Suppress("UNCHECKED_CAST")
    private fun Trigger.files() = (meta.getValue("attachments") as List<Map<String, String>>).map { it.getValue("id") }

    @Test fun bf01OnlyTheNamedFileOfTheUserMessageIsCarried() {
        assertEquals(listOf("attachment-2"), submitted(setOf("attachment-2")).files())
    }

    @Test fun bf04NamingNothingSendsNoneOfTheUsersFiles() {
        assertEquals(emptyList<String>(), submitted(emptySet()).files())
    }

    @Test fun aLegacySubmitterThatNamesNothingStillKeepsTheWholeMessage() {
        assertEquals(listOf("attachment-1", "attachment-2"), submitted(null).files())
    }

    @Test fun namingAnAttachmentThatIsNotOnTheMessageIsRefused() {
        val ingress = AssistantIngress(workspace, host) { "stored" }
        assertThrows(IllegalArgumentException::class.java) {
            ingress.submit(reference, "把用户点名的文件整理成完整说明。", selection = setOf("other"))
        }
    }
}
