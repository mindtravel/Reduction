package com.mindtravel.reduction.plugin.standard.chat.diagnostics

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.history.ChatUpload
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Conversation ownership and transaction preparation; storage and validation belong to diagnostics. */
internal class ConversationDiagnostics(private val history: HistoryRepository, private val notificationSource: () -> String? = { null }) {
    private val contexts = mutableMapOf<String, DiagnosticSpan>()
    private val inputs = mutableMapOf<String, DiagnosticSpan>()

    data class VoiceLink(val submissionId: String, val traceId: String)

    @Synchronized fun context(originId: String, turnId: String? = null, voice: VoiceLink? = null): DiagnosticSpan? {
        contexts[originId]?.let { return it }
        val log = history.diagnosticLog() ?: return null
        val refs = JSONObject().put("originMessageId", originId).putOpt("turnId", turnId)
        val previous = runCatching { log.readTrace(originId) }.getOrNull()
        val rows = previous?.let { (0 until it.length()).map(it::getJSONObject) }.orEmpty()
        fun validAnchor(row: JSONObject) = row.optString("spanId").isNotBlank() && row.optString("eventId").isNotBlank() &&
            row.optString("originProcessInstanceId", row.optString("processInstanceId")).isNotBlank()
        val anchor = rows.firstOrNull { it.optString("eventType") == "trace.started" && validAnchor(it) }
            ?: rows.firstOrNull(::validAnchor)
        val originalRefs = anchor?.optJSONObject("businessRefs")
        val conversation = originalRefs?.optString("conversationId")?.takeIf(String::isNotBlank)
            ?: runCatching { history.diagnosticMessageRefs(originId)?.optString("conversationId")?.takeIf(String::isNotBlank) }.getOrNull()
            ?: if (rows.isEmpty()) runCatching { history.diagnosticConversationId() }.getOrNull() else null
        refs.putOpt("conversationId", conversation)
        refs.putOpt("notificationSource", originalRefs?.optString("notificationSource")?.takeIf(String::isNotBlank)
            ?: runCatching(notificationSource).getOrNull())
        if (conversation == null) refs.put("conversationIdentityUnavailable", true)
        val links = JSONArray()
        if (anchor != null) links.put(JSONObject().put("relation", "resumed_from").put("traceId", originId)
            .put("spanId", anchor.getString("spanId")).put("eventId", anchor.getString("eventId"))
            .put("processInstanceId", anchor.optString("originProcessInstanceId", anchor.optString("processInstanceId"))))
        if (voice != null && voice.submissionId.isNotBlank() && voice.traceId.isNotBlank() && voice.traceId != originId)
            links.put(JSONObject().put("relation", "voice_input").put("traceId", voice.traceId).put("submissionId", voice.submissionId))
        val span = log.span(originId, "conversation", refs, links = links)
        // Opening a context to look at or re-display an earlier turn is not a continuation of it. The
        // resume marker is written only when this process actually records more work in that trace.
        val resume: ((DiagnosticSpan) -> Unit)? = when {
            anchor != null -> { root -> root.event("conversation.resumed", JSONObject().put("reason", "context_reopened")
                .put("previousEventId", anchor.getString("eventId")).put("previousSpanId", anchor.getString("spanId"))
                .put("previousProcessInstanceId", anchor.optString("originProcessInstanceId", anchor.optString("processInstanceId")))) }
            rows.isNotEmpty() -> { root -> root.event("trace.coverage", JSONObject().put("stage", "resume")
                .put("status", "missing").put("reason", "historical_context_identity_unreadable")) }
            else -> null
        }
        return (if (resume == null) span else ContinuedSpan(span, Resume(span, resume))).also { contexts[originId] = it }
    }

    /**
     * A page confirmed it displayed a message. While this process is recording the turn the fact joins
     * its trace; a re-display of an earlier turn goes to this startup's trace and links back to it.
     */
    fun rendered(originId: String, refs: JSONObject, data: JSONObject, eventId: String): Boolean {
        val log = history.diagnosticLog() ?: return false
        if (log.appendedByThisProcess(originId))
            return context(originId)?.event("conversation.rendered", data, "ok", eventId = eventId) != null
        return log.observationContext(originId, "conversation.render", refs)
            .event("conversation.rendered", data, "ok", eventId = eventId) != null
    }

    private class Resume(private val root: DiagnosticSpan, private val write: (DiagnosticSpan) -> Unit) {
        private var done = false
        @Synchronized fun ensure() { if (!done) { done = true; write(root) } }
    }

    /** Writes the pending resume marker before the first fact this span or its children record. */
    private class ContinuedSpan(private val inner: DiagnosticSpan, val resume: Resume) : DiagnosticSpan by inner {
        override fun child(component: String, refs: JSONObject): DiagnosticSpan = ContinuedSpan(inner.child(component, refs), resume)
        override fun withLinks(links: JSONArray): DiagnosticSpan = ContinuedSpan(inner.withLinks(links), resume)
        override fun relatedTrace(traceId: String, component: String, refs: JSONObject, relation: String): DiagnosticSpan {
            resume.ensure(); return inner.relatedTrace(traceId, component, refs, relation)
        }
        override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject? {
            resume.ensure(); return inner.event(type, data, outcome, eventId, occurredAtUtc)
        }
        override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?): JSONObject {
            resume.ensure(); return inner.prepare(type, data, outcome, eventId, occurredAtUtc)
        }
        override fun openTextCapture(name: String, mimeType: String): DiagnosticCapture {
            resume.ensure(); return inner.openTextCapture(name, mimeType)
        }
        override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String): JSONObject? {
            resume.ensure(); return inner.failure(type, error, data, outcome)
        }
    }

    private fun declare(context: DiagnosticSpan, profile: String, uiSubscribed: Boolean, speechExpected: Boolean): JSONArray {
        val log = history.diagnosticLog() ?: return JSONArray()
        return synchronized(log) {
            (context as? ContinuedSpan)?.resume?.ensure()
            val prior = runCatching { log.readTrace(context.traceId) }.getOrDefault(JSONArray())
            val rows = (0 until prior.length()).map(prior::getJSONObject)
            val start = rows.firstOrNull { it.optString("eventType") == "trace.started" }
            if (start == null) context.event("trace.started", JSONObject().put("profile", profile).put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", uiSubscribed).put("remoteExpected", false)
                    .put("speechExpected", speechExpected).put("modelExpected", true)))
            else if (rows.none { it.optString("spanId") == context.spanId } && start.optString("spanId").isNotBlank() && start.optString("eventId").isNotBlank())
                context.event("conversation.resumed", JSONObject().put("reason", "concurrent_submission_context")
                    .put("previousEventId", start.getString("eventId")).put("previousSpanId", start.getString("spanId"))
                    .put("previousProcessInstanceId", start.optString("originProcessInstanceId", start.optString("processInstanceId"))))
            prior
        }
    }

    fun submission(originId: String, turnId: String, source: String, raw: String, attachmentPayload: String,
                   uiSubscribed: Boolean, speechExpected: Boolean, voiceSubmissionId: String? = null,
                   voice: VoiceLink? = null): Submission {
        val attempt = runCatching {
            val root = context(originId, turnId, voice)
            if (root != null) declare(root, if (source == "voice") "voice_chat" else "text_chat", uiSubscribed, speechExpected)
            root?.child("conversation.submission", JSONObject().put("submissionAttemptId", UUID.randomUUID().toString())
                .put("submissionSource", source))?.also { observed ->
                observed.event("conversation.submission.started", JSONObject().put("source", source).put("length", raw.length)
                    .put("attachmentRequestLength", attachmentPayload.length).putOpt("voiceSubmissionId", voiceSubmissionId))
            }
        }.getOrNull()
        return Submission(originId, turnId, attempt)
    }

    class Submission internal constructor(val originId: String, val turnId: String, private val context: DiagnosticSpan?) {
        private var ended = false
        fun parsed(files: List<ChatUpload>) {
            runCatching { context?.event("conversation.submission.parsed", JSONObject().put("attachmentCount", files.size)
                .put("attachments", JSONArray(files.map { file -> attachment(file.bytes, file.mime) }))) }
        }
        @Synchronized fun finish(result: String, reason: String, details: JSONObject = JSONObject(), error: Throwable? = null) {
            if (ended) return
            ended = true
            val data = JSONObject(details.toString()).put("result", result).put("reason", reason)
            val outcome = if (result in setOf("accepted", "duplicate")) "ok" else "denied"
            runCatching {
                if (error == null) context?.event("conversation.submission.finished", data, outcome)
                else context?.failure("conversation.submission.finished", error, data, outcome = outcome)
            }
        }
    }

    fun begin(originId: String, turnId: String, profile: String, raw: String, shown: String,
              attachments: () -> JSONArray, uiSubscribed: Boolean, speechExpected: Boolean): DiagnosticSpan? {
        val context = context(originId, turnId) ?: return null
        val prior = declare(context, profile, uiSubscribed, speechExpected)
        val submitted = (0 until prior.length()).any { prior.getJSONObject(it).optString("eventType") == "conversation.input.submitted" }
        if (submitted) context.event("conversation.input.retried")
        val input = context.child("conversation.input", JSONObject().put("inputAttemptId", UUID.randomUUID().toString()).put("messageId", originId))
        inputs[originId] = input
        input.event("conversation.input.submitted", JSONObject().put("length", raw.length).put("shownLength", shown.length)
            .put("attachments", attachments()))
        return input
    }

    fun prepared(originId: String, type: String, data: JSONObject, refs: JSONObject = JSONObject(),
                 occurredAt: Long = System.currentTimeMillis()): List<JSONObject> {
        val root = context(originId) ?: return emptyList()
        val identities = JSONObject(refs.toString()).putOpt("messageId", data.optString("messageId").takeIf(String::isNotBlank))
        val context = if (type == "conversation.input.persisted") inputs[originId] ?: root.child("conversation.commit", identities)
            else root.child("conversation.commit", identities)
        val payload = JSONObject(data.toString())
        if (type in setOf("conversation.reply.persisted", "conversation.delivery.persisted"))
            payload.put("displayedContentDigest", payload.remove("contentDigest")).put("digestScope", "original_displayed_text")
        return listOf(context.prepare(type, payload, "ok",
            occurredAtUtc = java.time.Instant.ofEpochMilli(occurredAt).toString()))
    }

    fun rejected(originId: String, reason: String) = (inputs[originId] ?: context(originId))?.event("conversation.input.rejected",
        JSONObject().put("reason", reason), "denied")

    @Synchronized fun cleared() { contexts.clear(); inputs.clear() }

    companion object {
        /**
         * What the diagnostics keep of a message's text: its length and digest. The text itself is
         * the conversation's own record; a second copy here would only outlive it.
         */
        fun text(value: String): JSONObject = JSONObject().put("length", value.length)
            .put("contentDigest", com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(value))

        /** An attachment by identity only: digest, size and type, never its bytes or name. */
        fun attachment(bytes: ByteArray, mimeType: String): JSONObject = JSONObject()
            .put("sha256", java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
            .put("bytes", bytes.size).put("mimeType", mimeType)
    }
}
