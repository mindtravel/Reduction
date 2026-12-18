package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Executable event catalog. Validation produces evidence gaps; it never changes business execution. */
object DiagnosticContract {
    const val VERSION = 2
    enum class Type { TEXT, ID, NUMBER, NULLABLE_NUMBER, BOOLEAN, OBJECT, ARRAY, VALUE, EVIDENCE }
    data class Definition(val name: String, val fields: Map<String, Type>, val refs: Set<String>,
                          val lifecycle: String = "", val role: String = "observe", val identity: String = "spanId")
    private val definitions = linkedMapOf<String, Definition>()
    val profiles = setOf("text_chat", "attachment_chat", "voice_chat", "background_task", "phone_forward", "draft", "device", "plugin", "plugin_configuration", "speech", "system")
    private val outcomes = setOf("", "ok", "succeeded", "failed", "cancelled", "denied", "rejected", "incomplete", "effect_unknown", "returned", "pending", "referenced")
    private val conversation = setOf("conversationId", "originMessageId")
    private val model = setOf("requestId", "model", "provider", "providerVersion", "adapterVersion")
    private val tool = setOf("executionCallId", "tool")
    private val notification = conversation + "deliveryId"
    private val transport = setOf("transportRequestId", "pairingGeneration", "authenticatedSource", "requestDigest")

    init {
        fun add(name: String, fields: Map<String, Type> = emptyMap(), refs: Set<String> = emptySet(),
                domain: String = "", role: String = "observe", identity: String = "spanId") {
            check(definitions.put(name, Definition(name, fields, refs, domain, role, identity)) == null)
        }
        fun fields(vararg pairs: Pair<String, Type>) = linkedMapOf(*pairs)
        add("trace.started", fields("profile" to Type.ID, "profileVersion" to Type.NUMBER, "conditions" to Type.OBJECT))
        add("trace.finished", fields("result" to Type.ID))
        add("trace.coverage", fields("stage" to Type.ID, "status" to Type.ID, "reason" to Type.ID))
        add("conversation.input.submitted", fields("raw" to Type.TEXT, "shown" to Type.TEXT, "attachments" to Type.ARRAY), conversation + "inputAttemptId", "input", "start")
        add("conversation.input.persisted", fields("text" to Type.TEXT, "messageId" to Type.ID, "attachments" to Type.ARRAY), conversation + "inputAttemptId", "input", "end")
        add("conversation.input.rejected", fields("reason" to Type.ID), conversation + "inputAttemptId", "input", "end")
        add("conversation.input.retried", refs = conversation)
        add("conversation.resumed", fields("reason" to Type.ID, "previousEventId" to Type.ID, "previousSpanId" to Type.ID, "previousProcessInstanceId" to Type.ID), conversation)
        add("conversation.submission.started", fields("source" to Type.ID, "raw" to Type.TEXT, "attachmentRequestRef" to Type.EVIDENCE), conversation + "submissionAttemptId", "submission", "start", "refs.submissionAttemptId")
        add("conversation.submission.parsed", fields("attachmentCount" to Type.NUMBER, "attachments" to Type.ARRAY), conversation + "submissionAttemptId")
        add("conversation.submission.finished", fields("result" to Type.ID, "reason" to Type.ID), conversation + "submissionAttemptId", "submission", "end", "refs.submissionAttemptId")
        for (name in listOf("conversation.reply.persisted", "conversation.delivery.persisted"))
            add(name, fields("messageId" to Type.ID, "content" to Type.TEXT, "at" to Type.NUMBER), if (name.contains("delivery")) notification + setOf("targetSource", "recipientSource") else conversation)
        for (name in listOf("conversation.reply.failed", "conversation.delivery.failed"))
            add(name, fields("content" to Type.TEXT, "reason" to Type.ID), if (name.contains("delivery")) notification else conversation)
        add("conversation.rendered", fields("messageId" to Type.ID, "contentDigest" to Type.ID, "pageInstanceId" to Type.ID), conversation)
        add("conversation.speech.linked", fields("speechTraceId" to Type.ID, "utteranceId" to Type.ID), conversation)
        add("conversation.image.fallback", fields("sessionId" to Type.ID, "reason" to Type.TEXT))
        add("conversation.image.rejected", fields("sessionId" to Type.ID, "reason" to Type.TEXT))
        add("speech.skipped", fields("speechOwnerId" to Type.ID, "reason" to Type.ID))
        add("chat.queued", fields("text" to Type.TEXT, "shown" to Type.TEXT, "role" to Type.ID), conversation)
        add("chat.exception", fields("exception" to Type.ARRAY, "phase" to Type.ID), conversation)
        for (name in listOf("chat.completed", "chat.merged", "chat.failed", "chat.cancelled", "chat.yielded", "chat.awaiting_chief"))
            add(name, fields("detail" to Type.TEXT), conversation)
        for (name in listOf("chat.tool.started", "chat.tool.succeeded", "chat.tool.failed")) add(name, fields("detail" to Type.TEXT), conversation)
        add("chat.speech.contract_failed", fields("detail" to Type.ID), conversation)
        add("execution.model.planned", fields("requestId" to Type.ID, "provider" to Type.ID, "model" to Type.ID, "attempt" to Type.NUMBER, "boundary" to Type.ID), setOf("requestId", "provider", "model", "attempt"))
        add("execution.model.aborted", fields("requestId" to Type.ID, "boundary" to Type.ID, "invocationStarted" to Type.BOOLEAN, "exception" to Type.ARRAY), setOf("requestId"))
        add("model.request", fields("boundary" to Type.ID, "model" to Type.ID, "provider" to Type.ID, "messages" to Type.ARRAY, "tools" to Type.ARRAY, "materials" to Type.ARRAY), model, "model", "start", "refs.requestId")
        add("model.first_output", fields("elapsedNs" to Type.NUMBER), model)
        add("model.response", fields("boundary" to Type.ID, "events" to Type.ARRAY, "content" to Type.TEXT, "streamComplete" to Type.BOOLEAN, "doneObserved" to Type.BOOLEAN, "elapsedNs" to Type.NUMBER), model, "model", "end", "refs.requestId")
        for (name in listOf("model.exception", "model.wire.failure", "model.http.failure", "model.transport.failure", "model.invalid_image")) add(name, fields("exception" to Type.ARRAY))
        add("model.wire.request", fields("boundary" to Type.ID, "body" to Type.VALUE))
        add("model.wire.response", fields("boundary" to Type.ID))
        add("model.wire.response_batch", fields("boundary" to Type.ID, "frames" to Type.ARRAY, "firstSequence" to Type.NUMBER, "lastSequence" to Type.NUMBER))
        add("model.wire.capture_closed", fields("boundary" to Type.ID, "frameCount" to Type.NUMBER, "bodyReadComplete" to Type.BOOLEAN))
        add("model.http.response", fields("httpStatus" to Type.NUMBER, "elapsedNs" to Type.NUMBER))
        add("model.http.error", fields("httpStatus" to Type.NUMBER, "body" to Type.VALUE))
        add("model.http.closed", fields("elapsedNs" to Type.NUMBER))
        add("model.native.sample", fields("boundary" to Type.ID, "sample" to Type.OBJECT, "settings" to Type.OBJECT))
        add("model.forwarded", fields("transport" to Type.ID, "remoteInternalState" to Type.ID), transport)
        add("model.lease.release_requested", fields("leaseId" to Type.ID), domain = "lease", role = "start", identity = "data.leaseId")
        add("model.lease.released", fields("leaseId" to Type.ID), domain = "lease", role = "end", identity = "data.leaseId")
        add("model.lease.release_failed", fields("leaseId" to Type.ID, "exception" to Type.ARRAY), domain = "lease", role = "end", identity = "data.leaseId")
        add("model.tool.dispatched", fields("round" to Type.NUMBER, "callId" to Type.ID, "name" to Type.ID, "arguments" to Type.TEXT), setOf("executionCallId"))
        add("model.tool.result", fields("round" to Type.NUMBER, "callId" to Type.ID, "name" to Type.ID, "text" to Type.TEXT), setOf("executionCallId"))
        add("tool.requested", fields("name" to Type.ID, "arguments" to Type.TEXT), tool, "tool", "start", "refs.executionCallId")
        add("tool.authorization", fields("requestedArguments" to Type.VALUE, "allowed" to Type.BOOLEAN, "scope" to Type.ID), tool)
        add("tool.reservation", fields("decision" to Type.ID, "executionArguments" to Type.VALUE), tool)
        add("tool.executing", fields("name" to Type.ID, "arguments" to Type.TEXT, "declaration" to Type.OBJECT), tool)
        add("tool.raw_result", fields("text" to Type.TEXT, "status" to Type.ID), tool)
        add("tool.returned", fields("text" to Type.TEXT, "status" to Type.ID, "elapsedNs" to Type.NUMBER, "receipts" to Type.ARRAY), tool, "tool", "end", "refs.executionCallId")
        for (name in listOf("tool.denied", "tool.cancelled")) add(name, fields("reason" to Type.ID), tool, "tool", "end", "refs.executionCallId")
        for (name in listOf("tool.exception", "tool.audit.failed")) add(name, fields("exception" to Type.ARRAY), tool)
        add("tool.failed", fields("exception" to Type.ARRAY), tool, "tool", "end", "refs.executionCallId")
        add("tool.aborted", fields("exception" to Type.ARRAY), tool, "tool", "end", "refs.executionCallId")
        add("tool.audit.cancelled", fields("reason" to Type.ID, "executionStopped" to Type.BOOLEAN, "effectStatus" to Type.ID), tool)
        add("tool.plugin.linked", fields("pluginTraceId" to Type.ID, "pluginId" to Type.ID, "executionCallId" to Type.ID, "scope" to Type.ID))
        add("model.plugin.linked", fields("pluginTraceId" to Type.ID, "pluginId" to Type.ID, "scope" to Type.ID))
        add("plugin.invocation.linked", fields("pluginTraceId" to Type.ID, "pluginId" to Type.ID, "scope" to Type.ID))
        add("tool.receipt.persisted", fields("status" to Type.ID, "text" to Type.TEXT, "receipts" to Type.ARRAY, "authorizedAtReturn" to Type.BOOLEAN), tool + setOf("operationId"))
        add("shell.launch.requested", fields("command" to Type.ID, "cwd" to Type.ID, "timeoutSeconds" to Type.NULLABLE_NUMBER), setOf("executionCallId"), "shell", "start")
        add("shell.started", fields("pid" to Type.NUMBER, "scope" to Type.ID), setOf("executionCallId"))
        add("shell.first_output", fields("elapsedNs" to Type.NUMBER), setOf("executionCallId"))
        add("shell.launch.rejected", fields("exception" to Type.ARRAY), setOf("executionCallId"), "shell", "end")
        add("shell.sandbox.ready", fields("pid" to Type.NUMBER), setOf("executionCallId"))
        add("shell.stop.requested", fields("reason" to Type.ID, "pid" to Type.NUMBER), setOf("executionCallId"))
        add("shell.exited", fields("exitCode" to Type.NUMBER, "timedOut" to Type.BOOLEAN), setOf("executionCallId"), "shell", "end")
        add("shell.launch.failed", fields("exception" to Type.ARRAY), setOf("executionCallId"), "shell", "end")
        add("shell.output", fields("evidence" to Type.EVIDENCE, "combinedStreams" to Type.BOOLEAN), setOf("executionCallId"))
        add("shell.job.dispatched", fields("command" to Type.TEXT), setOf("executionCallId"))
        add("shell.job.result", fields("command" to Type.TEXT, "exit" to Type.NULLABLE_NUMBER, "succeeded" to Type.BOOLEAN, "outputPrefix" to Type.TEXT), setOf("executionCallId"))
        add("shell.output.interrupted", fields("exception" to Type.ARRAY))
        add("shell.output.incomplete", fields("reason" to Type.ID))
        add("shell.stop.unconfirmed", fields("reason" to Type.ID, "pid" to Type.NUMBER, "scope" to Type.ID))
        for (name in listOf("task.accepted", "task.inputs", "task.state.persisted")) add(name, refs = setOf("ticket", "epoch"))
        add("task.context.bound", fields("kind" to Type.ID), setOf("ticket", "epoch"))
        add("task.started", refs = setOf("ticket", "epoch"), domain = "task_attempt", role = "start")
        add("task.execution.returned", fields("epoch" to Type.NUMBER, "scope" to Type.ID, "localExecutionEnded" to Type.BOOLEAN, "stopped" to Type.BOOLEAN, "effectKnown" to Type.BOOLEAN, "evidence" to Type.OBJECT), setOf("ticket", "epoch"), "task_attempt", "end")
        add("task.reused", fields("reportRevision" to Type.ID, "reportStatus" to Type.ID, "reportPublishedAt" to Type.NUMBER, "reportSourceSha256" to Type.ID, "reportEvidence" to Type.EVIDENCE, "sourceExecution" to Type.ID, "originalTraceStatus" to Type.ID, "artifacts" to Type.ARRAY), notification + setOf("ticket", "epoch", "subscriptionId", "targetSource"))
        add("task.exception", fields("exception" to Type.ARRAY), setOf("ticket"))
        add("notification.received", refs = notification + setOf("targetSource", "recipientSource"))
        add("notification.acknowledged", fields("acknowledged" to Type.BOOLEAN), notification + setOf("targetSource", "recipientSource"))
        add("notification.mirror.acknowledged", fields("acknowledged" to Type.BOOLEAN), notification + setOf("targetSource", "recipientSource"))
        add("notification.ack.failed", fields("acknowledged" to Type.BOOLEAN, "reason" to Type.ID), notification)
        add("notification.published", fields("messageId" to Type.ID), notification + setOf("targetSource", "subscriptionId"))
        add("notification.closed", fields("reason" to Type.ID), notification + setOf("targetSource"))
        add("notification.mirror.closed", fields("reason" to Type.ID, "successorDeliveryId" to Type.ID, "subscriptionId" to Type.ID, "ownerSubscriptionId" to Type.ID, "originAt" to Type.NUMBER), notification + setOf("targetSource", "recipientSource"))
        add("notification.subscription.bound", fields("subscriptionId" to Type.ID, "targetSource" to Type.ID, "originMessageId" to Type.ID, "originAt" to Type.NUMBER, "turnId" to Type.ID), setOf("ticket", "subscriptionId", "originMessageId", "targetSource"))
        add("cancellation.requested", fields("requestId" to Type.ID, "targetSpanId" to Type.ID), domain = "cancellation", role = "start", identity = "data.requestId")
        add("cancellation.observed", fields("requestId" to Type.ID, "targetSpanId" to Type.ID, "stopped" to Type.BOOLEAN, "effectKnown" to Type.BOOLEAN, "evidence" to Type.VALUE), domain = "cancellation", role = "end", identity = "data.requestId")
        add("phone.model.request", fields("boundary" to Type.ID, "body" to Type.VALUE), transport, "phone", "start", "refs.transportRequestId")
        add("phone.model.response", fields("boundary" to Type.ID, "packets" to Type.ARRAY, "elapsedNs" to Type.NUMBER), transport, "phone", "end", "refs.transportRequestId")
        add("phone.model.failure", fields("exception" to Type.ARRAY, "partialText" to Type.TEXT, "elapsedNs" to Type.NUMBER), transport, "phone", "end", "refs.transportRequestId")
        for (name in listOf("phone.transport.sent", "phone.transport.received", "phone.transport.retried", "phone.transport.cancelled")) add(name, fields("boundary" to Type.ID), transport)
        add("phone.transport.request", fields("provider" to Type.ID, "transportRequestId" to Type.ID, "requestDigest" to Type.ID, "body" to Type.VALUE, "remoteInternalState" to Type.ID), transport, "phone_transport", "start", "refs.transportRequestId")
        add("phone.transport.closed", fields("resultObserved" to Type.BOOLEAN, "closeAcknowledged" to Type.BOOLEAN, "remoteStoppedObserved" to Type.BOOLEAN, "receivedCharacters" to Type.NUMBER, "localExecutionEnded" to Type.BOOLEAN), transport, "phone_transport", "end", "refs.transportRequestId")
        add("phone.transport.delta", fields("offset" to Type.NUMBER, "text" to Type.TEXT, "endOffset" to Type.NUMBER), transport)
        add("phone.transport.retry", fields("transportRequestId" to Type.ID, "operation" to Type.ID, "attempt" to Type.NUMBER, "offset" to Type.NUMBER, "sameExecution" to Type.BOOLEAN), transport)
        add("phone.transport.response", fields("result" to Type.VALUE, "receivedCharacters" to Type.NUMBER, "modelCompletionValidated" to Type.BOOLEAN), transport)
        add("phone.transport.failure", fields("exception" to Type.ARRAY), transport)
        add("phone.stream.started", fields("transportRequestId" to Type.ID, "authorizationGeneration" to Type.ID, "requestDigest" to Type.ID), transport, "phone_stream", "start", "refs.transportRequestId")
        add("phone.stream.finished", fields("transportRequestId" to Type.ID, "localExecutionEnded" to Type.BOOLEAN, "receivedCharacters" to Type.NUMBER, "resultAvailable" to Type.BOOLEAN, "remoteExecution" to Type.ID), transport, "phone_stream", "end", "refs.transportRequestId")
        add("phone.claim.receipt.failed", fields("exception" to Type.ARRAY, "transportRequestId" to Type.ID), transport)
        add("recovery.observed", fields("previousProcessInstanceId" to Type.ID, "recoveredFrom" to Type.VALUE, "reason" to Type.ID, "externalEffects" to Type.ID, "issues" to Type.ARRAY))
        for (name in listOf("trigger.received", "trigger.followup", "eval.started", "trigger.requeued", "policy.changed",
            "decision.recorded", "assignment.started", "ticket.created", "ticket.autoRetried", "thread.unsubscribed",
            "ticket.resumed", "ticket.ended", "assignment.ended", "thread.subscribed"))
            add("workspace.$name", fields("at" to Type.ID, "data" to Type.OBJECT))
        add("workspace.policy.sync_failed", fields("message" to Type.TEXT))
        add("workspace.tool.started", fields("executionId" to Type.ID, "requestId" to Type.ID, "call" to Type.OBJECT))
        add("workspace.tool.completed", fields("executionId" to Type.ID, "callId" to Type.ID, "succeeded" to Type.BOOLEAN, "result" to Type.TEXT))
        add("workspace.model.retry", fields("kind" to Type.ID, "provider" to Type.ID, "attempt" to Type.NUMBER, "maximumAttempts" to Type.NUMBER, "since" to Type.ID))
        add("workspace.tool.recovered", fields("executionId" to Type.ID, "call" to Type.OBJECT))
        add("workspace.tool.unconfirmed", fields("call" to Type.OBJECT))
        add("workspace.model.request", fields("requestId" to Type.ID, "sources" to Type.ARRAY, "messages" to Type.NUMBER, "tools" to Type.ARRAY))
        add("workspace.correction", fields("used" to Type.NUMBER, "limit" to Type.NUMBER, "message" to Type.TEXT, "round" to Type.NUMBER))
        add("workspace.model.completed_without_output", fields("round" to Type.NUMBER))
        add("workspace.invalid_model_output", fields("kind" to Type.ID, "message" to Type.TEXT, "round" to Type.NUMBER))
        for (name in listOf("network_error", "gateway_error"))
            add("workspace.$name", fields("attempt" to Type.NUMBER, "partial" to Type.TEXT, "round" to Type.NUMBER))
        add("workspace.response", fields("content" to Type.TEXT, "calls" to Type.ARRAY, "round" to Type.NUMBER))
        add("workspace.tool_result", fields("callId" to Type.ID, "name" to Type.ID, "result" to Type.TEXT, "round" to Type.NUMBER))
        add("workspace.awaiting_notification", fields("round" to Type.NUMBER))
        add("workspace.host.failure", fields("ticketId" to Type.ID, "code" to Type.ID, "message" to Type.TEXT, "detail" to Type.TEXT, "at" to Type.ID))
        add("workspace.workspace.command", fields("kind" to Type.ID, "directory" to Type.TEXT, "exitCode" to Type.NUMBER,
            "cancelled" to Type.BOOLEAN, "processTreeExited" to Type.BOOLEAN, "supervisorPid" to Type.NUMBER, "observedPids" to Type.ARRAY))
        add("workspace.workspace.command.transport", fields("kind" to Type.ID, "argv" to Type.ARRAY, "cwd" to Type.TEXT,
            "launcherExit" to Type.NUMBER, "stdoutPrefix" to Type.TEXT, "stderrPrefix" to Type.TEXT))
        add("workspace.lifecycle", fields("action" to Type.ID, "state" to Type.ID, "masterSessionId" to Type.ID))
        add("evidence.capture.started", fields("captureId" to Type.ID, "name" to Type.TEXT, "mimeType" to Type.ID), domain = "capture", role = "start", identity = "data.captureId")
        add("evidence.capture.segment", fields("captureId" to Type.ID, "sequence" to Type.NUMBER, "evidence" to Type.EVIDENCE))
        add("evidence.capture.interrupted", fields("captureId" to Type.ID, "reason" to Type.ID))
        add("evidence.capture.finished", fields("captureId" to Type.ID, "evidence" to Type.EVIDENCE), domain = "capture", role = "end", identity = "data.captureId")
        for (name in listOf("voice.capture.requested", "voice.capture.started", "voice.capture.stopped", "voice.capture.released")) add(name, fields("captureId" to Type.ID), conversation)
        add("voice.recording.persisted", fields("captureId" to Type.ID, "evidence" to Type.EVIDENCE), conversation)
        add("voice.transcription", fields("captureId" to Type.ID, "text" to Type.TEXT), conversation)
        add("capture.audio.persisted", fields("captureId" to Type.ID, "evidence" to Type.EVIDENCE))
        add("capture.submitted", fields("captureId" to Type.ID, "submissionId" to Type.ID), setOf("captureId", "submissionId"))
        add("capture.bound", fields("captureId" to Type.ID, "submissionId" to Type.ID))
        add("capture.transcription", fields("captureId" to Type.ID, "submissionId" to Type.ID, "text" to Type.TEXT, "raw" to Type.TEXT, "status" to Type.ID))
        add("capture.transcription.failed", fields("exception" to Type.ARRAY, "submissionId" to Type.ID))
        add("capture.failed", fields("captureId" to Type.ID, "reason" to Type.ID, "resourceStopped" to Type.BOOLEAN))
        add("device.failure", fields("identity" to Type.ID, "generation" to Type.ID, "reason" to Type.ID, "resourceStopped" to Type.BOOLEAN))
        add("device.release.pending", fields("identity" to Type.ID, "generation" to Type.ID, "observation" to Type.ID, "resourceConfirmed" to Type.BOOLEAN))
        add("draft.failed", fields("draftId" to Type.ID, "revision" to Type.ID, "source" to Type.ID, "sha256" to Type.ID, "length" to Type.NUMBER, "operation" to Type.ID, "reason" to Type.ID))
        for (name in listOf("card.save", "card.save.shrunk"))
            add(name, fields("composing" to Type.BOOLEAN, "rerendered" to Type.BOOLEAN, "baseRevision" to Type.TEXT,
                "resultRevision" to Type.TEXT, "lengthBefore" to Type.NUMBER, "lengthAfter" to Type.NUMBER,
                "explicitDelete" to Type.BOOLEAN))
        for (name in listOf("card.save.diverged", "card.open.diverged"))
            add(name, fields("screenLength" to Type.NUMBER, "savedLength" to Type.NUMBER,
                "blockCount" to Type.NUMBER, "firstDifferentBlock" to Type.NUMBER))
        add("plugin.configuration.requested", fields("identity" to Type.ID, "generation" to Type.ID, "action" to Type.ID, "input" to Type.OBJECT), domain = "plugin_configuration", role = "start")
        add("plugin.configuration.saved", fields("identity" to Type.ID, "generation" to Type.ID, "action" to Type.ID, "state" to Type.OBJECT, "receipt" to Type.EVIDENCE), domain = "plugin_configuration", role = "end")
        add("plugin.configuration.failed", fields("identity" to Type.ID, "generation" to Type.ID, "action" to Type.ID, "exception" to Type.ARRAY), domain = "plugin_configuration", role = "end")
        add("plugin.configuration.unknown", fields("identity" to Type.ID, "generation" to Type.ID, "action" to Type.ID, "observation" to Type.OBJECT, "businessReceipt" to Type.OBJECT), domain = "plugin_configuration", role = "end")
        add("plugin.configuration.interrupted", fields("exception" to Type.ARRAY, "operationId" to Type.ID, "configurationWriteReturned" to Type.BOOLEAN))
        add("plugin.settings.requested", fields("input" to Type.OBJECT), domain = "settings_route", role = "start")
        add("plugin.settings.returned", fields("result" to Type.OBJECT), domain = "settings_route", role = "end")
        add("plugin.settings.failed", fields("exception" to Type.ARRAY), domain = "settings_route", role = "end")
        add("speech.requested", fields("utteranceId" to Type.ID, "voice" to Type.ID, "inputMode" to Type.ID), domain = "speech", role = "start", identity = "data.utteranceId")
        for (name in listOf("speech.finished", "speech.cancelled", "speech.failed")) add(name, fields("utteranceId" to Type.ID, "playbackObservation" to Type.OBJECT), domain = "speech", role = "end", identity = "data.utteranceId")
        add("speech.text", fields("utteranceId" to Type.ID, "text" to Type.TEXT))
        add("speech.exception", fields("utteranceId" to Type.ID, "exception" to Type.ARRAY))
        add("plugin.runtime.error", fields("identity" to Type.ID, "generation" to Type.ID, "scope" to Type.ID, "reason" to Type.ID, "resourceReleased" to Type.BOOLEAN))
        add("speech.playback.queued", fields("utteranceId" to Type.ID, "sequence" to Type.NUMBER, "accepted" to Type.BOOLEAN))
        add("speech.playback.observed", fields("utteranceId" to Type.ID, "kind" to Type.ID, "observed" to Type.BOOLEAN, "evidence" to Type.OBJECT))
        add("speech.worker.ended", fields("utteranceId" to Type.ID, "cancelled" to Type.BOOLEAN))
        add("tts.requested", fields("requestId" to Type.ID, "voice" to Type.ID, "text" to Type.TEXT), domain = "tts", role = "start", identity = "data.requestId")
        add("tts.returned", fields("requestId" to Type.ID, "audioRef" to Type.EVIDENCE, "format" to Type.ID, "source" to Type.ID), domain = "tts", role = "end", identity = "data.requestId")
        add("tts.failed", fields("requestId" to Type.ID, "exception" to Type.ARRAY), domain = "tts", role = "end", identity = "data.requestId")
        for (name in listOf("draft.saved", "draft.restored")) add(name, fields("draftId" to Type.ID, "revision" to Type.ID, "source" to Type.ID, "sha256" to Type.ID, "length" to Type.NUMBER))
        for (prefix in listOf("device", "plugin")) {
            add("$prefix.requested", fields("identity" to Type.ID, "generation" to Type.ID), domain = prefix, role = "start")
            for (suffix in listOf("ready", "released", "failed")) add("$prefix.$suffix", fields("identity" to Type.ID, "generation" to Type.ID), domain = prefix, role = if (suffix == "ready") "observe" else "end")
        }
    }

    fun definition(type: String): Definition? = definitions[type]
    fun catalog(): JSONArray = JSONArray(definitions.values.map { definition -> JSONObject().put("eventType", definition.name)
        .put("requiredData", JSONObject(definition.fields.mapValues { it.value.name.lowercase() }))
        .put("requiredRefs", JSONArray(definition.refs.toList())).put("lifecycle", definition.lifecycle)
        .put("role", definition.role).put("identity", definition.identity).apply {
            if (definition.name in setOf("conversation.reply.persisted", "conversation.delivery.persisted"))
                put("conditionalData", JSONObject().put("uiSubscribed", JSONObject()
                    .put("displayedContentDigest", "sha256").put("digestScope", "original_displayed_text")))
        } })

    fun validateEvent(eventType: String, data: JSONObject, businessRefs: JSONObject, outcome: String): JSONArray {
        val issues = JSONArray()
        fun issue(code: String, field: String, detail: String) { issues.put(problem(code, field, detail)) }
        val definition = definitions[eventType]
        if (definition == null) { issue("unknown_event", "eventType", eventType); return issues }
        for ((field, type) in definition.fields) if (!data.has(field) || !matches(data.opt(field), type))
            issue("invalid_field", "data.$field", "Required ${type.name.lowercase()}")
        for (field in definition.refs) if (!matches(businessRefs.opt(field), if (field in setOf("epoch", "attempt")) Type.NUMBER else Type.ID))
            issue("missing_identity", "businessRefs.$field", "The declared business identity and type are required")
        if (outcome.lowercase() !in outcomes) issue("invalid_outcome", "outcome", outcome)
        if (definition.role == "end" && outcome.isBlank() && eventType in setOf("model.response", "tool.returned", "tool.denied", "tool.cancelled"))
            issue("missing_outcome", "outcome", "Terminal events require an explicit result")
        if (eventType == "trace.started") {
            if (data.optString("profile") !in profiles) issue("unknown_profile", "data.profile", data.optString("profile"))
            if (data.optInt("profileVersion") != VERSION) issue("unsupported_profile", "data.profileVersion", "Expected $VERSION")
            val conditions = data.optJSONObject("conditions")
            if (conditions != null) {
                for (key in conditions.keys()) if (key !in setOf("uiSubscribed", "remoteExpected", "speechExpected", "notificationExpected", "modelExpected") || conditions.opt(key) !is Boolean)
                    issue("invalid_condition", "data.conditions.$key", "Only declared boolean entry conditions are accepted")
                for (key in listOf("uiSubscribed", "remoteExpected")) if (!conditions.has(key)) issue("missing_condition", "data.conditions.$key", "Entry conditions must be fixed before work")
                if (data.optString("profile") in setOf("text_chat", "attachment_chat", "voice_chat") && conditions.opt("modelExpected") !is Boolean)
                    issue("missing_condition", "data.conditions.modelExpected", "Conversation entry must declare whether it expects model-produced output")
                if (data.optString("profile") == "background_task" && conditions.opt("notificationExpected") !is Boolean) issue("missing_condition", "data.conditions.notificationExpected", "A background task must declare whether an originating conversation expects delivery")
                if (conditions.opt("notificationExpected") == false && (data.optString("profile") != "background_task" || businessRefs.opt("originKnown") != false || businessRefs.optString("conversationId").isNotBlank() || businessRefs.optString("originMessageId").isNotBlank()))
                    issue("invalid_notification_scope", "data.conditions.notificationExpected", "Only a standalone background entry with explicitly unknown conversation origin can omit conversation notification")
            }
            if (data.optString("profile") in setOf("text_chat", "attachment_chat", "voice_chat")) for (field in conversation)
                if (!matches(businessRefs.opt(field), Type.ID)) issue("missing_identity", "businessRefs.$field", "Conversation profile requires identity")
        }
        if (eventType in setOf("notification.acknowledged", "notification.mirror.acknowledged") && data.opt("acknowledged") != true) issue("false_acknowledgement", "data.acknowledged", "A successful acknowledgement must be true")
        if (eventType == "notification.acknowledged" && businessRefs.optString("targetSource") != businessRefs.optString("recipientSource"))
            issue("wrong_acknowledgement_target", "businessRefs.recipientSource", "A mirrored acknowledgement cannot close the target's own delivery")
        if (eventType == "notification.mirror.acknowledged" && businessRefs.optString("targetSource") == businessRefs.optString("recipientSource"))
            issue("invalid_mirror_acknowledgement", "businessRefs.recipientSource", "Mirrored acknowledgements describe a distinct recipient")
        if (eventType == "notification.closed") when (data.optString("reason")) {
            "superseded" -> for (field in listOf("successorDeliveryId", "subscriptionId")) if (!matches(data.opt(field), Type.ID)) issue("invalid_notification_closure", "data.$field", "Superseded delivery needs its real successor and subscription")
            "cleared" -> {
                for (field in listOf("originAt", "clearedAt")) if (!matches(data.opt(field), Type.NUMBER)) issue("invalid_notification_closure", "data.$field", "Cleared delivery needs its original time and durable clear cutoff")
                if (!matches(businessRefs.opt("recipientSource"), Type.ID)) issue("missing_identity", "businessRefs.recipientSource", "Clearing only closes the actual recipient's delivery")
            }
            else -> issue("invalid_notification_closure", "data.reason", "Only independently verified superseded or cleared states close a delivery")
        }
        if (eventType in setOf("execution.model.planned", "execution.model.aborted") && data.optString("requestId") != businessRefs.optString("requestId"))
            issue("model_request_identity_mismatch", "data.requestId", "Execution plan and invocation must use the same request identity")
        if (eventType == "execution.model.aborted" && data.opt("invocationStarted") != false) issue("invalid_model_abort", "data.invocationStarted", "A preparation abort cannot claim that invocation started")
        if (eventType == "conversation.submission.finished") {
            if (data.optString("result") !in setOf("accepted", "rejected", "duplicate")) issue("invalid_submission_result", "data.result", "Submission must end as accepted, rejected or a verified duplicate")
            if (data.optString("result") == "duplicate") {
                for (field in listOf("receiptResult", "messageId", "submissionSignature")) if (!matches(data.opt(field), Type.ID)) issue("missing_duplicate_receipt", "data.$field", "A duplicate requires the existing business receipt identity")
                if (data.optString("receiptResult") != "ALREADY_SAVED") issue("invalid_duplicate_receipt", "data.receiptResult", "Duplicate input must refer to a saved prior submission")
            }
        }
        if (eventType == "conversation.submission.parsed" && (data.optDouble("attachmentCount", -1.0) != data.optInt("attachmentCount", -1).toDouble() || data.optInt("attachmentCount", -1) != (data.optJSONArray("attachments")?.length() ?: -2)))
            issue("invalid_attachment_count", "data.attachmentCount", "Parsed attachment count must match the retained attachment references")
        if (eventType == "notification.mirror.closed" && data.optString("reason") != "mirror_replaced") issue("invalid_mirror_closure", "data.reason", "Only a verified new owner subscription replaces a mirror obligation")
        if (eventType == "task.reused") {
            if (data.optString("sourceExecution") != "referenced" || data.optString("originalTraceStatus") !in setOf("referenced", "legacy_unverified"))
                issue("invalid_task_reuse", "data.sourceExecution", "Reusing a verified report does not claim a new execution or verify historical coverage")
            if (data.optString("originalTraceStatus") == "referenced" && !matches(data.opt("originalTraceId"), Type.ID)) issue("missing_identity", "data.originalTraceId", "Referenced execution needs its original trace identity")
        }
        if (eventType == "task.context.bound" && data.optString("kind") !in setOf("node", "model", "orchestrator_response"))
            issue("invalid_context_kind", "data.kind", "Context binding must identify the observed node, model or Orchestrator-response scope")
        if (eventType in setOf("conversation.reply.persisted", "conversation.delivery.persisted") && (data.has("displayedContentDigest") || data.has("digestScope"))) {
            if (data.opt("displayedContentDigest") !is String || !data.optString("displayedContentDigest").matches(Regex("[a-f0-9]{64}")))
                issue("invalid_display_digest", "data.displayedContentDigest", "Original displayed source requires a SHA-256 digest")
            if (data.optString("digestScope") != "original_displayed_text")
                issue("invalid_display_digest_scope", "data.digestScope", "Display identity must identify original source text, separately from redacted evidence bytes")
        }
        if (eventType == "tool.authorization" && data.optString("scope") !in setOf("dispatch", "target_effect")) issue("invalid_authorization_scope", "data.scope", "Dispatch eligibility and target/effect permission are distinct scopes")
        if (eventType == "tool.authorization" && data.optBoolean("allowed") && !matches(data.opt("effectiveArguments"), Type.VALUE)) issue("invalid_field", "data.effectiveArguments", "Allowed execution must retain the effective arguments")
        if (eventType == "speech.playback.queued" && data.optBoolean("accepted") && !matches(data.opt("audioRef"), Type.EVIDENCE))
            issue("playback_audio_unobserved", "data.audioRef", "Accepted PCM output must retain its actual audio evidence")
        if (eventType in setOf("speech.finished", "speech.cancelled", "speech.failed")) {
            val observation = data.optJSONObject("playbackObservation")
            val kinds = when (eventType) { "speech.finished" -> setOf("completed"); "speech.cancelled" -> setOf("stopped"); else -> setOf("failed", "stopped", "completed") }
            if (observation == null || observation.optString("status") != "observed" || observation.optString("kind") !in kinds || !observation.optBoolean("workerEnded") || observation.optJSONObject("evidence") == null)
                issue("playback_terminal_unconfirmed", "data.playbackObservation", "Actual playback observation and ended synthesis worker are required")
        }
        if (eventType == "model.request") {
            val materials = data.optJSONArray("materials")
            if (materials != null) for (i in 0 until materials.length()) {
                val item = materials.optJSONObject(i)
                if (item == null || item.optString("source").isBlank() || item.optString("status") !in setOf("observed", "not_applicable", "not_observed", "not_instrumented"))
                    issue("invalid_material", "data.materials[$i]", "Source and observation status are required")
                else if (item.opt("messageIndex") !is Number || item.optInt("messageIndex", -1) !in 0 until (data.optJSONArray("messages")?.length() ?: 0))
                    issue("invalid_material_index", "data.materials[$i].messageIndex", "Material must reference an actual assembled message")
                else if (item.optString("status") == "observed" && (item.optString("sourceId").isBlank() || item.optString("revision").isBlank()))
                    issue("missing_material_identity", "data.materials[$i]", "Observed material needs sourceId and revision")
            }
        }
        return issues
    }

    fun validateEnvelope(event: JSONObject): JSONArray {
        val issues = JSONArray()
        val fields = mapOf("schemaVersion" to Type.NUMBER, "contractVersion" to Type.NUMBER, "eventId" to Type.ID,
            "eventType" to Type.ID, "traceId" to Type.ID, "spanId" to Type.ID, "links" to Type.ARRAY,
            "deviceId" to Type.ID, "processInstanceId" to Type.ID, "sequence" to Type.NUMBER, "atUtc" to Type.ID,
            "originProcessInstanceId" to Type.ID, "observedAtUtc" to Type.ID, "segmentId" to Type.ID, "recordDigest" to Type.ID, "contractIssues" to Type.ARRAY,
            "monotonicOffsetNs" to Type.NUMBER, "build" to Type.TEXT, "component" to Type.ID,
            "businessRefs" to Type.OBJECT, "outcome" to Type.TEXT, "dataRef" to Type.EVIDENCE)
        for ((field, type) in fields) if (!matches(event.opt(field), type)) issues.put(problem("invalid_envelope", field, "Required ${type.name.lowercase()}"))
        if (event.optInt("schemaVersion") != VERSION || event.optInt("contractVersion") != VERSION) issues.put(problem("unsupported_version", "schemaVersion", "Expected schema and contract $VERSION"))
        if (!event.has("parentSpanId") || (event.opt("parentSpanId") != JSONObject.NULL && !matches(event.opt("parentSpanId"), Type.ID))) issues.put(problem("invalid_parent", "parentSpanId", "Expected identity or explicit null"))
        if (!event.has("previousSegmentId") || (event.opt("previousSegmentId") != JSONObject.NULL && !matches(event.opt("previousSegmentId"), Type.ID))) issues.put(problem("invalid_segment", "previousSegmentId", "Expected segment identity or explicit null"))
        if (event.optLong("sequence", 0) <= 0 || event.optLong("monotonicOffsetNs", -1) < 0) issues.put(problem("invalid_order", "sequence", "Sequence must be positive and monotonic offset nonnegative"))
        if (runCatching { Instant.parse(event.optString("atUtc")) }.isFailure) issues.put(problem("invalid_time", "atUtc", "Expected UTC instant"))
        if (runCatching { Instant.parse(event.optString("observedAtUtc")) }.isFailure) issues.put(problem("invalid_time", "observedAtUtc", "Expected UTC observation instant"))
        return issues
    }

    private fun matches(value: Any?, type: Type): Boolean = when (type) {
        Type.TEXT -> value is String
        Type.ID -> value is String && value.isNotBlank()
        Type.NUMBER -> value is Number && value.toDouble().isFinite()
        Type.NULLABLE_NUMBER -> value == null || value == JSONObject.NULL || (value is Number && value.toDouble().isFinite())
        Type.BOOLEAN -> value is Boolean
        Type.OBJECT -> value is JSONObject
        Type.ARRAY -> value is JSONArray
        Type.VALUE -> value != null && value != JSONObject.NULL
        Type.EVIDENCE -> value is JSONObject && value.opt("schemaVersion") is Number && value.optString("sha256").matches(Regex("[a-f0-9]{64}")) && value.opt("bytes") is Number
    }
    internal fun problem(code: String, field: String, detail: String): JSONObject = JSONObject().put("code", code).put("field", field).put("detail", detail)
}
