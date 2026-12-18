package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Read-only verification of a fixed persisted prefix. Business readback is supplied by its owner. */
class DiagnosticVerifier(private val log: DiagnosticLog) {
    fun verify(traceId: String, businessEvidence: ((JSONObject) -> JSONObject)? = null): JSONObject =
        verifySnapshot(log.readTraceReport(traceId), businessEvidence)

    fun verifyLegacy(traceId: String): JSONObject = verifySnapshot(log.readTraceReport(traceId, 1))

    fun verifySnapshot(source: JSONObject, businessEvidence: ((JSONObject) -> JSONObject)? = null): JSONObject = inspectSnapshot(source, businessEvidence, emptySet())

    private fun inspectSnapshot(source: JSONObject, businessEvidence: ((JSONObject) -> JSONObject)?, ancestors: Set<String>): JSONObject {
        val traceId = source.optString("traceId")
        val gaps = JSONArray()
        val checks = JSONArray()
        val records = JSONArray()
        var inspectionStarted = false
        var inspectionIncomplete = false
        val rows = mutableListOf<Row>()
        val evidenceIdentities = linkedSetOf<String>()
        val events = source.optJSONArray("events") ?: JSONArray()
        fun gap(code: String, detail: String, event: JSONObject? = null, field: String = "") {
            gaps.put(JSONObject().put("code", code).put("detail", detail).put("field", field)
                .putOpt("eventId", event?.optString("eventId")).putOpt("spanId", event?.optString("spanId")))
            if (inspectionStarted && !inspectionIncomplete) {
                inspectionIncomplete = true
                records.put(JSONObject().put("event", "DL03").put("state", "Incomplete").put("gapCode", code))
            }
        }
        fun mergeIssues(issues: JSONArray?, event: JSONObject? = null) {
            if (issues == null) return
            for (i in 0 until issues.length()) {
                val issue = issues.optJSONObject(i) ?: continue
                gap(issue.optString("code", "invalid_record"), issue.optString("detail", issue.toString()), event, issue.optString("field"))
            }
        }
        mergeIssues(source.optJSONArray("issues"))
        if (!source.optBoolean("storageComplete", true)) gap("storage_incomplete", "The persisted trace contains unreadable or missing records")
        val legacy = source.optBoolean("legacy") || source.optInt("schemaVersion") == 1
        if (legacy) gap("legacy_unverified", "Historical v1 bytes are preserved; v2 coverage and lifecycle were not recorded")
        val eventIds = hashSetOf<String>()
        val sequenceByProcess = hashMapOf<String, Long>()
        val offsetByProcess = hashMapOf<String, Long>()

        fun evidence(value: Any?, event: JSONObject, path: String, depth: Int = 0) {
            if (depth > 128) { gap("evidence_depth", "Nested evidence exceeds the supported verification depth", event, path); return }
            when (value) {
                is JSONObject -> {
                    // Imported peer references belong to the bundle's own evidence namespace. The remote verifier checks them.
                    if (value.optString("kind") == DiagnosticRemoteEvidence.KIND) return
                    val isReference = value.has("sha256") && value.has("schemaVersion") && value.has("bytes")
                    if (isReference) {
                        val identity = "${value.optInt("schemaVersion")}:${value.optString("sha256")}:${value.optLong("bytes", -1)}"
                        if (!value.optBoolean("complete")) {
                            gap("evidence_incomplete", value.optString("completeness", "Evidence is not complete"), event, path)
                        } else if (evidenceIdentities.add(identity)) {
                            try {
                                val bytes = log.readEvidence(value)
                                if (value.optString("mimeType").contains("json") && value.optString("kind") != "text_capture") {
                                    val text = bytes.toString(Charsets.UTF_8).trimStart()
                                    if (text.startsWith("{")) evidence(JSONObject(text), event, "$path.content", depth + 1)
                                    else if (text.startsWith("[")) evidence(JSONArray(text), event, "$path.content", depth + 1)
                                }
                            } catch (error: Exception) { gap("evidence_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), event, path) }
                        }
                    }
                    for (key in value.keys()) evidence(value.opt(key), event, "$path.$key", depth + 1)
                }
                is JSONArray -> for (i in 0 until value.length()) evidence(value.opt(i), event, "$path[$i]", depth + 1)
            }
        }

        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i)
            if (event == null) { gap("invalid_event", "Event $i is not an object"); continue }
            if (!inspectionStarted) {
                inspectionStarted = true
                records.put(JSONObject().put("event", "DL01").put("state", "Recording").put("eventId", event.optString("eventId")))
                if (gaps.length() > 0) {
                    inspectionIncomplete = true
                    records.put(JSONObject().put("event", "DL03").put("state", "Incomplete").put("gapCode", gaps.getJSONObject(0).optString("code")))
                }
            } else records.put(JSONObject().put("event", if (inspectionIncomplete) "DL04" else "DL02")
                .put("state", if (inspectionIncomplete) "Incomplete" else "Recording").put("eventId", event.optString("eventId")))
            if (!legacy) mergeIssues(DiagnosticContract.validateEnvelope(event), event)
            mergeIssues(event.optJSONArray("contractIssues"), event)
            if (event.optString("traceId") != traceId) gap("trace_identity_mismatch", "Event belongs to another trace", event)
            val eventId = event.optString("eventId")
            if (!eventIds.add(eventId)) gap("duplicate_event", "Stable event identity occurs more than once", event)
            val process = event.optString("deviceId") + ":" + event.optString("processInstanceId")
            val sequence = event.optLong("sequence")
            val offset = event.optLong("monotonicOffsetNs")
            if (sequence <= (sequenceByProcess[process] ?: 0)) gap("event_order", "Sequence did not increase within one recorder instance", event)
            if (offset < (offsetByProcess[process] ?: 0)) gap("monotonic_order", "Monotonic time moved backwards within one recorder instance", event)
            sequenceByProcess[process] = sequence
            offsetByProcess[process] = offset
            val ref = event.optJSONObject("dataRef")
            if (ref == null) { gap("missing_event_data", "Event has no evidence reference", event); continue }
            val data = try { JSONObject(log.readEvidence(ref).toString(Charsets.UTF_8)) } catch (error: Exception) {
                gap("event_data_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), event); continue
            }
            evidence(ref, event, "dataRef")
            if (!legacy) mergeIssues(DiagnosticContract.validateEvent(event.optString("eventType"), data, event.optJSONObject("businessRefs") ?: JSONObject(), event.optString("outcome")), event)
            rows += Row(event, data)
        }
        if (events.length() == 0) gap("missing_trace", "No events were persisted for this trace")
        val starts = rows.filter { it.type == "trace.started" }
        val start = starts.firstOrNull()
        if (!legacy && starts.size != 1) gap("profile_declaration", "Exactly one trace.started is required; found ${starts.size}")
        if (start != null && rows.firstOrNull() !== start) gap("late_profile", "Coverage must be declared before the first observed operation", start.event)
        val profile = start?.data?.optString("profile") ?: "undeclared"
        val conditions = start?.data?.optJSONObject("conditions") ?: JSONObject()
        val conversationId = start?.refs?.optString("conversationId").orEmpty()
        val originId = start?.refs?.optString("originMessageId").orEmpty()
        val rowBySpan = rows.groupBy { it.event.optString("spanId") }
        val opened = linkedMapOf<String, Row>()
        val ended = hashSetOf<String>()
        val authorization = hashMapOf<String, Boolean>()
        val executedCalls = hashSetOf<String>()
        val materialGaps = mutableListOf<Row>()
        val wireExpected = hashMapOf<String, Int>()
        val cancellationTargets = hashMapOf<String, String>()
        val remoteIdentities = hashMapOf<String, String>()
        val phoneOffsets = hashMapOf<String, Long>()

        for ((rowIndex, row) in rows.withIndex()) {
            val event = row.event
            val parent = event.optString("parentSpanId").takeUnless { it.isBlank() || it == "null" }
            if (parent != null) {
                val parents = rowBySpan[parent]
                if (parents == null) gap("parent_unobserved", "Parent span $parent is not in the trace", event)
                else if (parents.none { it.event.optString("originProcessInstanceId", it.event.optString("processInstanceId")) == event.optString("originProcessInstanceId", event.optString("processInstanceId")) && it.event.optString("deviceId") == event.optString("deviceId") })
                    gap("cross_process_parent", "Cross-process causality must use links", event)
                if (parent == event.optString("spanId")) gap("parent_cycle", "A span cannot be its own parent", event)
            }
            if (row.refs.has("conversationId") && conversationId.isNotBlank() && row.refs.optString("conversationId") != conversationId) gap("conversation_identity_mismatch", "Conversation differs from entry declaration", event)
            if (row.refs.has("originMessageId") && originId.isNotBlank() && row.refs.optString("originMessageId") != originId) gap("origin_identity_mismatch", "Original message differs from entry declaration", event)
            val definition = DiagnosticContract.definition(row.type)
            if (definition != null && definition.lifecycle.isNotEmpty()) {
                val identity = when {
                    definition.identity.startsWith("refs.") -> row.refs.optString(definition.identity.substringAfter('.'))
                    definition.identity.startsWith("data.") -> row.data.optString(definition.identity.substringAfter('.'))
                    else -> event.optString(definition.identity)
                }
                val key = definition.lifecycle + ":" + identity
                if (definition.role == "start") {
                    if (key in opened || key in ended) gap("duplicate_start", "One identity must describe one execution attempt: $key", event)
                    else opened[key] = row
                } else if (definition.role == "end" && !(row.type == "cancellation.observed" && (!row.data.optBoolean("stopped") || !row.data.optBoolean("effectKnown")))) {
                    if (key in ended) gap("duplicate_terminal", "A call has more than one terminal result: $key", event)
                    else if (opened.remove(key) == null) gap("terminal_without_start", "Terminal event has no matching start: $key", event)
                    ended += key
                }
            }
            val call = row.refs.optString("executionCallId")
            if (row.type == "cancellation.requested") cancellationTargets[row.data.optString("requestId")] = row.data.optString("targetSpanId")
            if (row.type == "cancellation.observed" && cancellationTargets[row.data.optString("requestId")] != row.data.optString("targetSpanId"))
                gap("cancellation_target_mismatch", "Stop observation must refer to the same execution as the cancellation request", event)
            if (row.type == "cancellation.observed" && row.data.optString("targetSpanId") !in rowBySpan)
                gap("cancellation_target_unobserved", "The execution targeted by cancellation was not observed", event)
            if (row.type.startsWith("phone.")) {
                val request = row.refs.optString("transportRequestId")
                val identity = JSONArray(listOf(row.refs.optString("pairingGeneration"), row.refs.optString("authenticatedSource"), row.refs.optString("requestDigest"))).toString()
                val previous = remoteIdentities.putIfAbsent(event.optString("deviceId") + ":" + request, identity)
                if (previous != null && previous != identity) gap("remote_identity_conflict", "One transport request changed authenticated owner, generation or request digest", event)
                if (row.type == "phone.transport.delta") {
                    val offset = row.data.optLong("offset")
                    val end = row.data.optLong("endOffset")
                    if (offset != (phoneOffsets[request] ?: 0L) || end - offset != row.data.optString("text").length.toLong()) gap("phone_fragment_gap", "Phone output ranges are not contiguous", event)
                    phoneOffsets[request] = end
                }
                if (row.type == "phone.claim.receipt.failed" || (row.type == "phone.stream.finished" && row.data.has("receiptPersisted") && !row.data.optBoolean("receiptPersisted")))
                    gap("remote_receipt_missing", "The remote execution ended but its durable business receipt was not saved", event)
            }
            if (row.type == "tool.authorization") authorization[call + ":" + row.data.optString("scope")] = row.data.optBoolean("allowed")
            if (row.type == "tool.executing" && authorization[call + ":dispatch"] != true) gap("authorization_unobserved", "Execution has no preceding successful dispatch authorization for the same call", event)
            if (row.type == "tool.executing") executedCalls += call
            if (row.type == "tool.receipt.persisted" && (row.data.optString("status").lowercase() in setOf("succeeded", "ok", "success") || call in executedCalls) && authorization[call + ":target_effect"] != true) gap("target_authorization_unobserved", "An executed side-effect receipt requires the owning audit's target/effect authorization", event)
            if (row.type == "model.request") {
                if (row.refs.optString("adapterVersion") in setOf("", "unknown")) gap("adapter_version_unobserved", "The local adapter version was not identified", event)
                if (row.refs.optString("providerVersion") == "unknown") checks.put(JSONObject().put("stage", "provider_internal_version").put("status", "not_observed")
                    .put("required", false).put("reason", "Provider-internal deployment identity is outside the local observable profile"))
                val materials = row.data.optJSONArray("materials") ?: JSONArray()
                if (materials.length() == 0 && (row.data.optJSONArray("messages")?.length() ?: 0) > 0) materialGaps += row
                val coveredMessages = (0 until materials.length()).mapNotNull { materials.optJSONObject(it)?.optInt("messageIndex", -1) }.toSet()
                if ((0 until (row.data.optJSONArray("messages")?.length() ?: 0)).any { it !in coveredMessages }) materialGaps += row
                for (i in 0 until materials.length()) if (materials.optJSONObject(i)?.optString("status") !in setOf("observed", "not_applicable")) materialGaps += row
            }
            if (row.type == "model.response") {
                val stream = row.data.optJSONArray("events") ?: JSONArray()
                for (i in 0 until stream.length()) if (stream.optJSONObject(i)?.optInt("sequence") != i + 1) gap("model_fragment_gap", "Model event sequence is not contiguous at ${i + 1}", event)
                if (row.outcome in setOf("ok", "succeeded") && (!row.data.optBoolean("streamComplete") || !row.data.optBoolean("doneObserved"))) gap("model_terminal_mismatch", "Successful model completion lacks protocol completion", event)
                if (row.outcome == "incomplete") gap("model_end_unobserved", "Model stream has no validated terminal outcome", event)
            }
            if (row.type == "model.wire.response_batch" || row.type == "model.wire.capture_closed") {
                val key = event.optString("spanId") + ":" + row.data.optString("boundary")
                if (row.type.endsWith("response_batch")) {
                    val first = row.data.optInt("firstSequence")
                    val last = row.data.optInt("lastSequence")
                    val frames = row.data.optJSONArray("frames") ?: JSONArray()
                    if (first != (wireExpected[key] ?: 1) || last - first + 1 != frames.length()) gap("wire_fragment_gap", "Wire batch range does not follow the received sequence", event)
                    for (i in 0 until frames.length()) if (frames.optJSONObject(i)?.optInt("sequence") != first + i) gap("wire_fragment_gap", "Wire frame identity does not match its range", event)
                    wireExpected[key] = last + 1
                } else {
                    if (row.data.optInt("frameCount") != (wireExpected[key] ?: 1) - 1) gap("wire_frame_count", "Closed capture count does not match retained frames", event)
                    wireExpected.remove(key)
                }
            }
            val resolvedCancellation = row.type == "cancellation.observed" && rows.drop(rowIndex + 1).any { later -> later.type == "cancellation.observed" &&
                later.data.optString("requestId") == row.data.optString("requestId") && later.data.optString("targetSpanId") == row.data.optString("targetSpanId") && later.data.optBoolean("stopped") && later.data.optBoolean("effectKnown") }
            if (row.outcome == "effect_unknown" && !resolvedCancellation) gap("effect_unknown", "The execution effect still needs a business receipt or live process observation", event)
            if (row.type == "task.execution.returned" && (!row.data.optBoolean("localExecutionEnded") || row.data.optString("scope") != "local_task_owner")) gap("task_execution_unconfirmed", "A persisted business state does not prove that its local task owner returned", event)
            if (row.type == "trace.coverage" && row.data.optString("status") in setOf("missing", "not_observed", "not_instrumented")) gap(row.data.optString("status"), row.data.optString("reason"), event, row.data.optString("stage"))
            if (row.type == "trace.coverage" && row.data.optString("status") == "not_applicable") gap("coverage_override_refused", "Applicability is derived from the entry profile and actual events, not a later declaration", event)
            // A startup trace records recovery of other traces; the gap belongs to the trace it observes.
            if (row.type == "recovery.observed" && observedSubjects(event).none { it != traceId })
                gap("recorder_interrupted", "A recorder interruption was observed; recovery does not recreate missing source output", event)
        }
        // Later startups record restart facts about this trace in their own traces and link back here.
        val observed = mutableListOf<Row>()
        mergeIssues(source.optJSONArray("observationIssues"))
        val observations = source.optJSONArray("observations") ?: JSONArray()
        for (i in 0 until observations.length()) {
            val event = observations.optJSONObject(i) ?: continue
            if (event.optString("traceId") == traceId || traceId !in observedSubjects(event)) {
                gap("observation_link_mismatch", "Observation does not link to this trace from another trace", event); continue
            }
            val data = try { JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)) } catch (error: Exception) {
                gap("observation_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), event); continue
            }
            mergeIssues(event.optJSONArray("contractIssues"), event)
            val row = Row(event, data)
            if (row.type == "recovery.observed") gap("recorder_interrupted", "A recorder interruption was observed; recovery does not recreate missing source output", event)
            observed += row
        }
        for ((key, row) in opened) gap("unclosed_call", "No terminal result was observed for $key", row.event)
        for (key in wireExpected.keys) gap("wire_capture_unclosed", "Received wire frames have no closure: $key")
        for (row in materialGaps.distinct()) gap("material_provenance_unobserved", "Actual request content is present but material provenance is not fully recorded", row.event)

        fun has(vararg names: String) = rows.any { it.type in names }
        val modelPlans = rows.filter { it.type == "execution.model.planned" }.groupBy { it.refs.optString("requestId") }
        val modelRequests = rows.filter { it.type == "model.request" }.groupBy { it.refs.optString("requestId") }
        val modelResponses = rows.filter { it.type == "model.response" }.groupBy { it.refs.optString("requestId") }
        val modelAborts = rows.filter { it.type == "execution.model.aborted" }.groupBy { it.refs.optString("requestId") }
        for ((id, plans) in modelPlans) {
            if (id.isBlank() || plans.size != 1) {gap("model_plan_identity", "Every actual model invocation needs one stable planned identity", plans.firstOrNull()?.event);continue}
            val request = modelRequests[id].orEmpty(); val response = modelResponses[id].orEmpty(); val aborted = modelAborts[id].orEmpty()
            val invoked = request.size == 1 && response.size == 1 && aborted.isEmpty()
            val stoppedBeforeInvocation = aborted.size == 1 && request.isEmpty() && response.isEmpty() && aborted.single().data.opt("invocationStarted") == false
            if (!invoked && !stoppedBeforeInvocation) gap("planned_model_unaccounted", "Planned request $id needs its complete invocation pair or a mutually exclusive observed preparation abort", plans.single().event)
            for (observed in request + response) for (field in listOf("requestId", "provider", "model", "attempt"))
                if (observed.refs.opt(field) != plans.single().refs.opt(field)) gap("model_plan_mismatch", "Actual model invocation changed planned $field", observed.event)
        }
        for ((id, invocations) in modelRequests + modelResponses + modelAborts) if (modelPlans[id]?.size != 1)
            gap("model_plan_missing", "Observed model work has no independent entry-side plan: $id", invocations.firstOrNull()?.event)
        if (conditions.optBoolean("modelExpected") && has("conversation.reply.persisted", "conversation.reply.failed", "conversation.delivery.persisted", "conversation.delivery.failed", "chat.completed") && modelPlans.isEmpty())
            gap("model_plan_missing", "This entry expects model-produced output but no invocation was planned")
        fun stage(name: String, applicable: Boolean, passed: Boolean, reason: String) {
            val status = if (!applicable) "not_applicable" else if (passed) "observed" else "missing"
            checks.put(JSONObject().put("stage", name).put("status", status).put("reason", reason))
            if (applicable && !passed) gap("missing_stage", reason, field = name)
        }
        val chat = profile in setOf("text_chat", "attachment_chat", "voice_chat")
        val inputStarts = rows.filter { it.type == "conversation.input.submitted" }
        val inputStored = rows.filter { it.type == "conversation.input.persisted" }
        val submissionStarts = rows.filter { it.type == "conversation.submission.started" }
        val submissionEnds = rows.filter { it.type == "conversation.submission.finished" }
        val earlySubmissionClosed = inputStarts.isEmpty() && inputStored.isEmpty() && submissionStarts.isNotEmpty() &&
            !has("execution.model.planned", "model.request", "conversation.reply.persisted", "conversation.delivery.persisted", "task.accepted", "task.reused") &&
            submissionStarts.all { started -> submissionEnds.filter { it.refs.optString("submissionAttemptId") == started.refs.optString("submissionAttemptId") }.let { ended -> ended.size == 1 && ended.single().data.optString("result") in setOf("rejected", "duplicate") } }
        val inputRejected = inputStored.isEmpty() && inputStarts.isNotEmpty() && inputStarts.all { started -> rows.any {
            it.type == "conversation.input.rejected" && it.event.optString("spanId") == started.event.optString("spanId") } }
        val rejected = inputRejected || earlySubmissionClosed
        for ((attempt, started) in inputStarts.groupBy { it.refs.optString("inputAttemptId") }) if (started.map { it.event.optString("spanId") }.distinct().size != 1) gap("input_attempt_identity_conflict", "One input attempt must use one actual span: $attempt")
        for (ended in inputStored + rows.filter { it.type == "conversation.input.rejected" }) {
            val started = inputStarts.singleOrNull { it.event.optString("spanId") == ended.event.optString("spanId") }
            if (started != null && started.refs.optString("inputAttemptId") != ended.refs.optString("inputAttemptId")) gap("input_attempt_identity_conflict", "Input terminal changed its attempt identity", ended.event)
        }
        stage("submission", submissionStarts.isNotEmpty(), submissionStarts.all { started -> submissionEnds.count { it.refs.optString("submissionAttemptId") == started.refs.optString("submissionAttemptId") } == 1 }, "Every actual submission/parse attempt needs its own observed result")
        val awaitingOrchestrator = has("chat.awaiting_chief") || rows.any { it.type == "tool.returned" && it.data.opt("awaitingNotification") == true }
        val task = profile == "background_task" || has("task.accepted", "task.reused") || awaitingOrchestrator
        val taskStates = rows.filter { it.type == "task.state.persisted" }
        val acceptedTasks = rows.filter { it.type == "task.accepted" }.map { it.refs.optString("ticket") }.filter(String::isNotBlank).toSet()
        val reusedTasks = rows.filter { it.type == "task.reused" }.groupBy { it.refs.optString("ticket") }
        val taskIds = acceptedTasks + reusedTasks.keys.filter(String::isNotBlank)
        val taskStatuses = taskIds.associateWith { id -> if (id in acceptedTasks) taskStates.lastOrNull { it.refs.optString("ticket") == id }?.data?.let { it.optString("state").ifBlank { it.optString("status") } }.orEmpty()
            else reusedTasks[id]?.lastOrNull()?.data?.optString("reportStatus").orEmpty() }
        val taskTerminal = taskStatuses.values.distinct().singleOrNull() ?: taskStatuses.takeIf { it.isNotEmpty() }?.let { "mixed" }
        stage("input", chat && !earlySubmissionClosed, inputStarts.isNotEmpty() && has("conversation.input.persisted", "conversation.input.rejected"), "Conversation input must be accepted durably or explicitly rejected after its actual input span started")
        val acceptedSubmissions = submissionEnds.filter { it.data.optString("result") == "accepted" }.map { it.refs.optString("submissionAttemptId") }.toSet()
        val parsedAttachments = rows.filter { it.type == "conversation.submission.parsed" && it.refs.optString("submissionAttemptId") in acceptedSubmissions && it.data.optInt("attachmentCount") > 0 }
        val retainedInputs = if (inputStored.isNotEmpty()) inputStored else inputStarts
        val retainedAttachments = retainedInputs.flatMap { row -> row.data.optJSONArray("attachments")?.let { entries -> (0 until entries.length()).mapNotNull(entries::optJSONObject) }.orEmpty() }
        val requiredAttachments = parsedAttachments.flatMap { row -> row.data.getJSONArray("attachments").let { entries -> (0 until entries.length()).mapNotNull(entries::optJSONObject) } }
        fun attachmentIdentity(reference: JSONObject) = JSONArray(listOf(reference.optString("sha256"), reference.optLong("bytes", -1), reference.optString("mimeType"))).toString()
        val originalsMatch = retainedAttachments.isNotEmpty() && requiredAttachments.groupingBy(::attachmentIdentity).eachCount().all { (identity, count) -> retainedAttachments.count { attachmentIdentity(it) == identity } >= count }
        stage("attachments", !earlySubmissionClosed && (profile == "attachment_chat" || parsedAttachments.isNotEmpty()), originalsMatch, "Successfully parsed attachments must match the received/persisted original evidence; rejected raw requests retain their own evidence without claiming business acceptance")
        var linkedVoiceComplete = false
        if (profile == "voice_chat" && !earlySubmissionClosed) {
            val links = start?.event?.optJSONArray("links") ?: JSONArray()
            val device = start?.event?.optString("deviceId")
            for (index in 0 until links.length()) {
                val link = links.optJSONObject(index) ?: continue
                if (link.optString("relation") != "voice_input") continue
                val linkedTrace = link.optString("traceId")
                val submission = link.optString("submissionId")
                if (linkedTrace.isBlank() || submission.isBlank() || linkedTrace == traceId || linkedTrace in ancestors) {
                    gap("voice_link_cycle_or_identity", "Voice link requires an independent local capture trace and submission identity", start?.event); continue
                }
                try {
                    val captured = log.readTraceReport(linkedTrace)
                    val captureEvents = captured.getJSONArray("events")
                    val captureRows = (0 until captureEvents.length()).map { at ->
                        val envelope = captureEvents.getJSONObject(at)
                        Row(envelope, JSONObject(log.readEvidence(envelope.getJSONObject("dataRef")).toString(Charsets.UTF_8)))
                    }
                    val sameDevice = captureRows.isNotEmpty() && captureRows.all { it.event.optString("deviceId") == device }
                    val bound = captureRows.firstOrNull { it.type == "capture.bound" && it.data.optString("submissionId") == submission }
                    val captureId = bound?.data?.optString("captureId")
                    val original = captureRows.any { it.type == "capture.audio.persisted" && it.data.optString("captureId") == captureId }
                    val transcription = captureRows.any { it.type == "capture.transcription" && it.data.optString("submissionId") == submission && it.data.optString("captureId") == captureId }
                    val captureProfile = captureRows.firstOrNull { it.type == "trace.started" }?.data?.optString("profile")
                    if (!sameDevice || bound == null || !original || !transcription || captureProfile != "device") {
                        gap("voice_capture_relationship", "Linked trace must be this device's bound capture, original audio and transcription for the same submission", start?.event); continue
                    }
                    val report = inspectSnapshot(captured, businessEvidence, ancestors + traceId)
                    checks.put(JSONObject().put("stage", "voice_capture_readback").put("traceId", linkedTrace).put("submissionId", submission).put("report", report))
                    if (report.optBoolean("complete")) linkedVoiceComplete = true
                    else gap("voice_capture_incomplete", "The bound local capture trace did not pass its resource/evidence verification", start?.event)
                } catch (error: Exception) { gap("voice_capture_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), start?.event) }
            }
        }
        stage("voice", profile == "voice_chat" && !earlySubmissionClosed, linkedVoiceComplete || listOf("voice.capture.requested", "voice.capture.started", "voice.capture.stopped", "voice.capture.released", "voice.recording.persisted", "voice.transcription").all { name -> has(name) }, "Voice input requires acquisition, actual release, original recording and transcription, directly or through a verified local capture link")
        val taskDeliveryExpected = (taskStatuses.values.any { it == "done" } || awaitingOrchestrator) && conditions.optBoolean("notificationExpected", true)
        val displayedMessages = rows.filter { it.type in setOf("conversation.reply.persisted", "conversation.delivery.persisted") }
        val renderedMessages = (rows + observed).filter { it.type == "conversation.rendered" }
        val uiRequired = conditions.optBoolean("uiSubscribed") && !rejected
        val displayClaimsMatch = displayedMessages.isNotEmpty() && displayedMessages.all { persisted ->
            val hash = persisted.data.optString("displayedContentDigest")
            val identified = hash.matches(Regex("[a-f0-9]{64}")) && persisted.data.optString("digestScope") == "original_displayed_text"
            if (!identified && uiRequired) gap("display_digest_missing", "UI verification requires the business-committed original display digest; redacted content cannot supply it", persisted.event)
            identified && renderedMessages.any { rendered -> rendered.data.optString("messageId") == persisted.data.optString("messageId") &&
                rendered.data.optString("contentDigest") == hash && rendered.refs.optString("originMessageId") == persisted.refs.optString("originMessageId") &&
                rendered.refs.optString("conversationId") == persisted.refs.optString("conversationId") }
        }
        val speechLinks = rows.filter { it.type == "conversation.speech.linked" }.distinctBy { it.data.optString("speechTraceId") }
        var speechLinksComplete = speechLinks.isNotEmpty()
        for (owner in speechLinks) {
            val linkedTrace = owner.data.optString("speechTraceId")
            val utterance = owner.data.optString("utteranceId")
            if (linkedTrace.isBlank() || linkedTrace == traceId || linkedTrace in ancestors) {
                gap("speech_link_cycle_or_identity", "Speech must be a separate local trace linked to the owning conversation", owner.event); speechLinksComplete = false; continue
            }
            try {
                val spoken = log.readTraceReport(linkedTrace)
                val entries = spoken.getJSONArray("events")
                val speechRows = (0 until entries.length()).map { index -> val envelope = entries.getJSONObject(index)
                    Row(envelope, JSONObject(log.readEvidence(envelope.getJSONObject("dataRef")).toString(Charsets.UTF_8))) }
                val sameDevice = speechRows.isNotEmpty() && speechRows.all { it.event.optString("deviceId") == owner.event.optString("deviceId") }
                val declared = speechRows.firstOrNull { it.type == "trace.started" }
                val reverse = declared?.event?.optJSONArray("links") ?: JSONArray()
                val backReference = (0 until reverse.length()).any { index -> reverse.optJSONObject(index)?.let { link ->
                    link.optString("relation") == "reply_playback" && link.optString("traceId") == traceId && link.optString("spanId") == owner.event.optString("spanId") } == true }
                if (!sameDevice || declared?.data?.optString("profile") != "speech" || !backReference || !speechRows.any { it.type == "speech.requested" && it.data.optString("utteranceId") == utterance }) {
                    gap("speech_owner_mismatch", "Speech trace must match this device, conversation span and utterance identity", owner.event); speechLinksComplete = false; continue
                }
                val report = inspectSnapshot(spoken, businessEvidence, ancestors + traceId)
                checks.put(JSONObject().put("stage", "reply_playback_readback").put("traceId", linkedTrace).put("utteranceId", utterance).put("report", report))
                if (!report.optBoolean("complete")) {gap("reply_playback_incomplete", "Actual linked playback has not passed its completion and evidence requirements", owner.event);speechLinksComplete = false}
            } catch (error: Exception) {gap("reply_playback_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), owner.event);speechLinksComplete = false}
        }
        stage("reply_playback", speechLinks.isNotEmpty() || conditions.optBoolean("speechExpected") && !earlySubmissionClosed,
            if (speechLinks.isNotEmpty()) speechLinksComplete else rows.any { it.type == "speech.skipped" && it.data.optString("reason") in setOf("disabled", "missing_api_key") },
            "Configured reply speech needs verified actual playback or an explicit eligibility rejection")
        val pluginLinks = rows.filter { it.type in setOf("tool.plugin.linked", "model.plugin.linked", "plugin.invocation.linked") }.distinctBy { it.data.optString("pluginTraceId") }
        for (execution in rows.filter { it.type == "tool.executing" && it.refs.optString("pluginId").isNotBlank() }) {
            if (pluginLinks.none { it.type == "tool.plugin.linked" && it.data.optString("executionCallId") == execution.refs.optString("executionCallId") && it.data.optString("pluginId") == execution.refs.optString("pluginId") })
                gap("plugin_invocation_missing", "An executing plugin tool needs its actual plugin invocation trace", execution.event)
        }
        for (owner in pluginLinks) {
            val linkedTrace = owner.data.optString("pluginTraceId")
            if (linkedTrace.isBlank() || linkedTrace == traceId || linkedTrace in ancestors) {gap("plugin_link_cycle_or_identity", "Plugin invocation link must name an independent local trace", owner.event);continue}
            try {
                val invoked = log.readTraceReport(linkedTrace); val entries = invoked.getJSONArray("events")
                val invocationRows = (0 until entries.length()).map { index -> val event = entries.getJSONObject(index)
                    Row(event, JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))) }
                val declared = invocationRows.firstOrNull { it.type == "trace.started" }
                val reverse = declared?.event?.optJSONArray("links") ?: JSONArray()
                val related = (0 until reverse.length()).any { index -> reverse.optJSONObject(index)?.let { link ->
                    link.optString("relation") == "plugin_invocation" && link.optString("traceId") == traceId && link.optString("spanId") == owner.event.optString("spanId") } == true }
                if (declared?.data?.optString("profile") != "plugin" || !related || invocationRows.any { it.event.optString("deviceId") != owner.event.optString("deviceId") } ||
                    !invocationRows.any { it.type == "plugin.requested" && it.data.optString("identity") == owner.data.optString("pluginId") && it.data.optString("scope") == owner.data.optString("scope") }) {
                    gap("plugin_owner_mismatch", "Plugin identity, execution scope and owning span must match the actual local invocation", owner.event);continue
                }
                val report = inspectSnapshot(invoked, businessEvidence, ancestors + traceId)
                checks.put(JSONObject().put("stage", "plugin_invocation_readback").put("traceId", linkedTrace).put("report", report))
                if (!report.optBoolean("complete")) gap("plugin_invocation_incomplete", "The actual plugin invocation has unresolved lifecycle or evidence gaps", owner.event)
            } catch (error: Exception) {gap("plugin_invocation_unreadable", error.javaClass.simpleName + ": " + error.message.orEmpty(), owner.event)}
        }
        val remote = profile == "phone_forward" || conditions.optBoolean("remoteExpected") || has("model.forwarded", "phone.model.request", "phone.transport.request")
        if (remote) {
            val links = rows.flatMap { row -> row.event.optJSONArray("links")?.let { array -> (0 until array.length()).mapNotNull(array::optJSONObject) }.orEmpty() }
            val expected = rows.filter { it.type.startsWith("phone.") || it.type == "model.forwarded" }
                .filter { it.refs.optString("transportRequestId").isNotBlank() }.map { DiagnosticRemoteEvidence.correlationKey(it.refs) }.toSet()
            val verifiedPeers = hashSetOf<String>()
            for (link in links.distinctBy(JSONObject::toString)) if (link.optString("relation") == "remote_observation") {
                val reference = link.optJSONObject("evidence")
                if (reference == null) {gap("remote_bundle_missing", "Remote observation link has no imported evidence");continue}
                val report = DiagnosticRemoteEvidence.verify(rows.map { it.event to it.data }, reference, log::readEvidence, businessEvidence)
                checks.put(JSONObject().put("stage", "remote_bundle").put("report", report))
                if (report.optBoolean("verified")) verifiedPeers += DiagnosticRemoteEvidence.correlationKey(report.getJSONObject("correlation"))
                else mergeIssues(report.optJSONArray("gaps"))
            }
            stage("remote", true, expected.isNotEmpty() && expected.all { it in verifiedPeers }, "Every paired request requires a validated opposite-direction bundle and an independent authenticated binding receipt")
            for (row in rows.filter { it.type.startsWith("phone.") || it.type == "model.forwarded" }) {
                if (row.refs.optString("transportRequestId").isBlank() || row.refs.optString("pairingGeneration").isBlank() || row.refs.optString("authenticatedSource").isBlank()) gap("remote_identity_missing", "Request identity must include authenticated source and pairing generation", row.event)
            }
            for (link in links) link.optJSONObject("evidence")?.let { evidence(it, start?.event ?: JSONObject(), "links.evidence") }
        } else stage("remote", false, false, "Entry did not request or invoke a remote execution")
        stage("draft", profile == "draft", has("draft.saved", "draft.restored", "draft.failed"), "Draft action requires a persisted revision/source or observed storage failure")
        stage("system_result", profile == "system", has("trace.finished"), "A standalone system operation requires an explicit observed result")
        stage("plugin_configuration", profile == "plugin_configuration", has("plugin.configuration.requested") && has("plugin.configuration.saved", "plugin.configuration.failed", "plugin.configuration.unknown"), "Plugin configuration requires a committed readback, concrete failure or explicit unknown effect; runtime readiness is separate")
        stage("speech", profile == "speech", has("speech.requested") && has("speech.finished", "speech.cancelled", "speech.failed"), "Speech requires actual playback completion/stop and an ended synthesis worker")
        for (terminal in rows.filter { it.type in setOf("speech.finished", "speech.cancelled", "speech.failed") }) {
            val utterance = terminal.data.optString("utteranceId")
            val kind = terminal.data.optJSONObject("playbackObservation")?.optString("kind")
            if (terminal.type == "speech.failed" && kind != "failed" && terminal.data.optString("errorType").isBlank() && !has("tts.failed"))
                gap("speech_failure_unexplained", "Playback stopping/completing does not itself explain synthesis failure", terminal.event)
            if (!rows.any { it.type == "speech.worker.ended" && it.data.optString("utteranceId") == utterance } ||
                !rows.any { it.type == "speech.playback.observed" && it.data.optString("utteranceId") == utterance && it.data.optBoolean("observed") && it.data.optString("kind") == kind })
                gap("playback_observation_missing", "Terminal speech must match a real host playback observation and worker exit", terminal.event)
        }
        for (name in listOf("device", "plugin")) stage(name, profile == name, has("$name.requested") && has("$name.released", "$name.failed"), "Resource request must end with actual release or failure")
        if (has("chat.cancelled", "tool.cancelled", "speech.cancelled") && !rows.any { it.type == "cancellation.observed" && it.data.optBoolean("stopped") && it.data.optBoolean("effectKnown") }) gap("cancellation_unconfirmed", "Cancelled work lacks actual stop/effect evidence")

        val readbackTypes = setOf("conversation.input.persisted", "conversation.reply.persisted", "conversation.delivery.persisted", "tool.receipt.persisted", "task.state.persisted", "task.execution.returned", "task.reused", "notification.subscription.bound", "notification.published", "notification.acknowledged", "notification.mirror.acknowledged", "notification.closed", "notification.mirror.closed", "draft.saved", "draft.restored", "plugin.configuration.saved")
        val verifiedBusinessEvents = hashSetOf<String>()
        for (row in rows.filter { it.type in readbackTypes || it.type == "conversation.submission.finished" && it.data.optString("result") == "duplicate" }) {
            val result = try { businessEvidence?.invoke(JSONObject().put("eventType", row.type).put("eventId", row.event.optString("eventId")).put("businessRefs", JSONObject(row.refs.toString())).put("data", JSONObject(row.data.toString()))
                .put("dataRef", JSONObject(row.event.getJSONObject("dataRef").toString())).put("record", JSONObject(row.event.toString()))) } catch (error: Exception) {
                gap("business_readback_failed", error.javaClass.simpleName + ": " + error.message.orEmpty(), row.event); null
            }
            if (result == null || result.opt("verified") != true || !result.has("evidence")) gap("business_readback_unobserved", "Business persistence needs independent readback by its owning repository", row.event)
            else {
                checks.put(JSONObject().put("stage", "business_readback").put("eventId", row.event.optString("eventId")).put("status", "observed").put("evidence", result.get("evidence")))
                val previousGaps = gaps.length()
                evidence(result.get("evidence"), row.event, "businessReadback.evidence")
                if (gaps.length() == previousGaps) verifiedBusinessEvents += row.event.getString("eventId")
            }
        }
        fun ownerVerified(row: Row) = row.event.optString("eventId") in verifiedBusinessEvents
        val taskOutcomes = JSONArray()
        for (id in taskIds) {
            val reused = id !in acceptedTasks
            val record = if (reused) reusedTasks[id]?.lastOrNull() else taskStates.lastOrNull { it.refs.optString("ticket") == id }
            val known = taskStatuses[id] in setOf("done", "failed", "cancelled", "paused", "blocked") && record != null && ownerVerified(record)
            taskOutcomes.put(JSONObject().put("ticket", id).put("status", taskStatuses[id]).put("execution", if (reused) "referenced" else "observed").put("verified", known))
            if (reused && record != null) checks.put(JSONObject().put("stage", "referenced_execution_history").put("ticket", id).put("required", false)
                .put("status", record.data.optString("originalTraceStatus")).put("reason", "Current report reuse is verified independently; historical execution and its UI are not silently expanded into this entry"))
        }
        stage("task", task, taskIds.isNotEmpty() && (0 until taskOutcomes.length()).all { taskOutcomes.getJSONObject(it).optBoolean("verified") }, "Every accepted task needs its own persisted terminal state, or a reused report needs its independent authoritative readback")
        fun sameEntry(row: Row, allowUnknownConversation: Boolean = false): Boolean = originId.isNotBlank() && conversationId.isNotBlank() &&
            row.refs.optString("originMessageId") == originId && (row.refs.optString("conversationId") == conversationId || allowUnknownConversation && row.refs.optString("conversationId").isBlank())
        val boundTargets = rows.filter { it.type == "notification.subscription.bound" && sameEntry(it, true) && ownerVerified(it) }
            .map { it.refs.optString("targetSource") }.filter(String::isNotBlank).toSet()
        val explicitRecipient = start?.refs?.optString("notificationSource").orEmpty()
        val deliveryRecipient = explicitRecipient.ifBlank { boundTargets.singleOrNull().orEmpty() }
        val publications = rows.filter { it.type == "notification.published" && sameEntry(it) }
        val arrivals = rows.filter { it.type == "notification.received" && sameEntry(it) }
        val closures = rows.filter { it.type == "notification.closed" && sameEntry(it) && ownerVerified(it) }
        val mirrorClosures = rows.filter { it.type == "notification.mirror.closed" && sameEntry(it) && ownerVerified(it) }
        val hasDeliveryFacts = has("notification.published", "notification.received", "notification.closed") || taskDeliveryExpected
        if (hasDeliveryFacts && (originId.isBlank() || conversationId.isBlank())) gap("notification_entry_identity_unobserved", "Notification scope requires the originating conversation and message identity")
        if (hasDeliveryFacts && deliveryRecipient.isBlank()) gap("notification_scope_unobserved", "Delivery scope needs the entry's recipient identity or one independently verified subscription target; arrivals cannot define the scope")
        data class DeliveryKey(val id: String, val target: String, val recipient: String)
        val obligations = linkedMapOf<DeliveryKey, Row>()
        if (deliveryRecipient.isNotBlank()) {
            for (publication in publications.filter { it.refs.optString("targetSource") == deliveryRecipient })
                obligations[DeliveryKey(publication.refs.optString("deliveryId"), deliveryRecipient, deliveryRecipient)] = publication
            for (arrival in arrivals) {
                if (arrival.refs.optString("recipientSource") != deliveryRecipient) gap("notification_recipient_mismatch", "The conversation receipt belongs to a different recipient than this entry", arrival.event)
                else obligations.putIfAbsent(DeliveryKey(arrival.refs.optString("deliveryId"), arrival.refs.optString("targetSource"), deliveryRecipient), arrival)
            }
        }
        fun matches(row: Row, key: DeliveryKey, recipient: Boolean = true) = sameEntry(row) && row.refs.optString("deliveryId") == key.id &&
            row.refs.optString("targetSource") == key.target && (!recipient || row.refs.optString("recipientSource") == key.recipient)
        fun publication(key: DeliveryKey) = publications.singleOrNull { matches(it, key, false) }
        fun publicationOriginAt(key: DeliveryKey): Long? {
            val current = publication(key)?.takeIf(::ownerVerified) ?: return null
            if (current.data.opt("originAt") is Number) return current.data.getLong("originAt").takeIf { it >= 0 }
            val times = rows.filter { it.type == "notification.subscription.bound" && sameEntry(it, true) && ownerVerified(it) &&
                it.refs.optString("subscriptionId") == current.refs.optString("subscriptionId") && it.refs.optString("targetSource") == key.target && it.data.opt("originAt") is Number }
                .map { it.data.getLong("originAt") }.filter { it >= 0 }.distinct()
            return times.singleOrNull()
        }
        fun successor(closure: Row, key: DeliveryKey): Row? {
            val current = publication(key) ?: return null
            val successorId = closure.data.optString("successorDeliveryId")
            if (successorId.isBlank() || successorId == key.id || closure.data.optString("subscriptionId") != current.refs.optString("subscriptionId")) return null
            return publications.singleOrNull { it.refs.optString("deliveryId") == successorId && it.refs.optString("targetSource") == key.target &&
                it.refs.optString("subscriptionId") == current.refs.optString("subscriptionId") && ownerVerified(it) }
        }
        fun supersessionCycle(key: DeliveryKey, visited: Set<String>): Boolean {
            val id = key.target + "/" + key.id
            if (id in visited) return true
            return closures.filter { it.data.optString("reason") == "superseded" && matches(it, key, false) }.any { closure ->
                successor(closure, key)?.let { supersessionCycle(DeliveryKey(it.refs.optString("deliveryId"), key.target, key.recipient), visited + id) } ?: false
            }
        }
        val deliveryOutcomes = JSONArray()
        val successfulAcknowledgements = hashSetOf<DeliveryKey>()
        val verifiedClearings = mutableListOf<Row>()
        for ((key, first) in obligations) {
            val published = publication(key)
            val received = arrivals.any { matches(it, key) }
            val persisted = rows.any { it.type == "conversation.delivery.persisted" && matches(it, key) && ownerVerified(it) }
            val acknowledgementType = if (key.target == key.recipient) "notification.acknowledged" else "notification.mirror.acknowledged"
            val acknowledged = rows.any { it.type == acknowledgementType && matches(it, key) && it.data.opt("acknowledged") == true && ownerVerified(it) }
            val clearing = closures.lastOrNull { it.data.optString("reason") == "cleared" && matches(it, key) &&
                publicationOriginAt(key) != null && it.data.optLong("originAt", -1) == publicationOriginAt(key) && it.data.optLong("clearedAt", -1) >= it.data.optLong("originAt") }
            val superseded = closures.lastOrNull { it.data.optString("reason") == "superseded" && matches(it, key, false) && successor(it, key) != null }
            val mirrorReplaced = mirrorClosures.lastOrNull { closed -> key.target != key.recipient && closed.data.optString("reason") == "mirror_replaced" && matches(closed, key) &&
                closed.data.optString("subscriptionId") == published?.refs?.optString("subscriptionId") && publicationOriginAt(key) != null && closed.data.optLong("originAt", -1) == publicationOriginAt(key) &&
                publications.any { next -> next.refs.optString("deliveryId") == closed.data.optString("successorDeliveryId") && next.refs.optString("targetSource") == key.recipient &&
                    next.refs.optString("subscriptionId") == closed.data.optString("ownerSubscriptionId") && ownerVerified(next) &&
                    publicationOriginAt(DeliveryKey(next.refs.optString("deliveryId"), key.recipient, key.recipient)) == publicationOriginAt(key) } }
            val status = when {
                key.id.isBlank() || key.target.isBlank() || published == null || !ownerVerified(published) -> "missing"
                received && persisted && acknowledged -> {successfulAcknowledgements += key; "acknowledged"}
                clearing != null -> {verifiedClearings += clearing; "cleared"}
                superseded != null && !supersessionCycle(key, emptySet()) -> "superseded"
                mirrorReplaced != null -> "mirror_replaced"
                else -> "missing"
            }
            deliveryOutcomes.put(JSONObject().put("deliveryId", key.id).put("targetSource", key.target).put("recipientSource", key.recipient)
                .put("status", status).put("received", received).put("conversationPersisted", persisted).put("acknowledged", acknowledged))
            if (status == "missing") gap("delivery_unclosed", "Published/received delivery ${key.id} for ${key.target} to ${key.recipient} lacks its own persistence/acknowledgement or authoritative termination", first.event)
        }
        val deliveryRequired = taskDeliveryExpected || obligations.isNotEmpty() || hasDeliveryFacts && deliveryRecipient.isBlank()
        val deliveryComplete = obligations.isNotEmpty() && (0 until deliveryOutcomes.length()).all { deliveryOutcomes.getJSONObject(it).getString("status") != "missing" }
        stage("delivery", deliveryRequired, deliveryComplete, "Every publication for this entry's target and every actual mirrored arrival must close independently; missing arrivals do not remove obligations")
        for (publication in publications.filter { candidate -> candidate.refs.optString("targetSource") != deliveryRecipient && deliveryRecipient.isNotBlank() &&
            obligations.keys.none { it.id == candidate.refs.optString("deliveryId") && it.target == candidate.refs.optString("targetSource") } })
            checks.put(JSONObject().put("stage", "delivery_other_target").put("status", "not_applicable").put("deliveryId", publication.refs.optString("deliveryId"))
                .put("targetSource", publication.refs.optString("targetSource")).put("entryRecipientSource", deliveryRecipient).put("reason", "The independently observed subscription targets another recipient; it has not arrived in this entry"))
        val clearedWithoutReply = deliveryComplete && successfulAcknowledgements.isEmpty() && verifiedClearings.isNotEmpty()
        stage("processing", chat && !rejected, has("conversation.reply.persisted", "conversation.reply.failed", "conversation.delivery.persisted", "conversation.delivery.failed", "chat.failed", "chat.cancelled") || clearedWithoutReply, "Accepted input requires an observed processing result or an independently confirmed conversation clear")
        val displayComplete = displayClaimsMatch && displayedMessages.all { it.event.optString("eventId") in verifiedBusinessEvents }
        stage("ui", uiRequired && !(displayedMessages.isEmpty() && clearedWithoutReply), displayComplete, "Each persisted assistant message needs an independently verified original display digest and a matching real-page receipt; an authoritative clear can withhold an as-yet unpersisted reply")
        val complete = gaps.length() == 0 && !legacy
        if (inspectionStarted) {
            records.put(JSONObject().put("event", if (complete) "DL05" else "DL06").put("state", if (complete) "Complete" else "Partial"))
        }
        return JSONObject().put("schemaVersion", DiagnosticContract.VERSION).put("rulesVersion", DiagnosticContract.VERSION)
            .put("reportId", UUID.randomUUID().toString()).put("atUtc", Instant.now().toString()).put("traceId", traceId)
            .put("profile", profile).put("profileVersion", start?.data?.optInt("profileVersion") ?: JSONObject.NULL)
            .put("throughEventId", events.optJSONObject(events.length() - 1)?.optString("eventId") ?: JSONObject.NULL)
            .put("eventCount", events.length()).put("evidenceCount", evidenceIdentities.size).put("complete", complete)
            .put("status", if (legacy) "legacy_unverified" else if (complete) "complete" else "partial")
            .put("businessOutcome", taskTerminal ?: rows.lastOrNull { it.type in setOf("chat.completed", "chat.failed", "chat.cancelled", "conversation.input.rejected") }?.type ?:
                if (earlySubmissionClosed) submissionEnds.lastOrNull()?.data?.optString("result") ?: "not_observed" else "not_observed")
            .put("conversationPersisted", has("conversation.reply.persisted", "conversation.delivery.persisted"))
            .put("notificationAcknowledged", deliveryComplete && successfulAcknowledgements.isNotEmpty()).put("uiRendered", displayComplete)
            .put("deliveryOutcomes", deliveryOutcomes).put("notificationRecipientSource", deliveryRecipient)
            .put("taskOutcomes", taskOutcomes)
            .put("gaps", gaps).put("checks", checks).put("stateMachineRecords", records)
            .put("observationScope", "persisted_prefix_verification")
            .put("observedDiagnosticEdges", JSONArray((0 until records.length()).map { records.getJSONObject(it).getString("event") }.distinct()))
    }

    private fun observedSubjects(event: JSONObject): List<String> {
        val links = event.optJSONArray("links") ?: return emptyList()
        return (0 until links.length()).mapNotNull { links.optJSONObject(it) }
            .filter { it.optString("relation") == DiagnosticLog.OBSERVES }.map { it.optString("traceId") }
    }
    private data class Row(val event: JSONObject, val data: JSONObject) {
        val type: String get() = event.optString("eventType")
        val refs: JSONObject get() = event.optJSONObject("businessRefs") ?: JSONObject()
        val outcome: String get() = event.optString("outcome").lowercase()
    }
}
