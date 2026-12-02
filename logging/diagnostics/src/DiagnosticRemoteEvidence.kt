package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Verifies an explicitly imported paired-model transport bundle. A bundle cannot authenticate itself. */
object DiagnosticRemoteEvidence {
    const val KIND = "diagnostic.remote.bundle"
    const val VERSION = 1
    private val correlationFields = listOf("transportRequestId", "requestDigest", "peerHash", "pairingGeneration")
    fun correlationKey(refs: JSONObject): String = JSONArray(correlationFields.map { refs.optString(it) }).toString()

    fun verify(local: List<Pair<JSONObject, JSONObject>>, reference: JSONObject, readEvidence: (JSONObject) -> ByteArray,
               authority: ((JSONObject) -> JSONObject)?): JSONObject {
        val gaps = JSONArray()
        fun gap(code: String, detail: String) { gaps.put(JSONObject().put("code", code).put("detail", detail)) }
        var correlation = JSONObject()
        var remoteDevice = ""
        var eventCount = 0
        var evidenceCount = 0
        var bindingEvidence: JSONObject? = null
        try {
            val bytes = readEvidence(reference)
            val bundle = JSONObject(bytes.toString(Charsets.UTF_8))
            require(bundle.optString("kind") == KIND && bundle.optInt("version") == VERSION) { "Unsupported remote evidence format" }
            require(bundle.keys().asSequence().all { it in setOf("kind", "version", "correlation", "remoteTrace", "evidence", "businessReceipts", "bindingReceipt") }) { "Remote bundles cannot supply their own completeness decision or undeclared fields" }
            correlation = bundle.getJSONObject("correlation")
            for (field in correlationFields) require(correlation.optString(field).isNotBlank()) { "Remote correlation lacks $field" }
            val direction = correlation.getString("direction")
            require(direction in setOf("request_sender", "request_receiver")) { "Unsupported transport direction" }
            val matching = local.filter { correlationKey(it.first.getJSONObject("businessRefs")) == correlationKey(correlation) }
            require(matching.isNotEmpty()) { "Remote correlation does not match this request, digest, peer and pairing generation" }
            val localSender = matching.any { it.first.optString("eventType") == "phone.transport.request" }
            val localReceiver = matching.any { it.first.optString("eventType") == "phone.model.request" }
            require(localSender != localReceiver) { "The local transport direction is missing or ambiguous" }
            require(direction == if (localSender) "request_receiver" else "request_sender") { "Remote evidence has the wrong request direction" }
            val localDevice = matching.first().first.getString("deviceId")
            require(matching.all { it.first.optString("deviceId") == localDevice }) { "Local correlation spans unexpected devices" }
            val remote = bundle.getJSONObject("remoteTrace")
            require(remote.optInt("schemaVersion") == 2 && remote.optString("scope") == "paired_model_transport") { "Unsupported remote trace scope" }
            val remoteTraceId = remote.getString("traceId")
            remoteDevice = remote.getString("deviceId")
            require(remoteDevice.isNotBlank() && remoteDevice != localDevice) { "Remote evidence must come from the other device" }
            val expectedBinding = JSONObject(correlation.toString()).put("localDeviceId", localDevice).put("remoteDeviceId", remoteDevice)
                .put("remoteTraceId", remoteTraceId).put("bundleDigest", digest(bytes))
            val remoteEvents = remote.getJSONArray("events")
            val sourceCutoff = JSONObject().put("traceId", remoteTraceId).put("eventCount", remoteEvents.length())
                .put("eventId", remoteEvents.optJSONObject(remoteEvents.length() - 1)?.optString("eventId") ?: JSONObject.NULL)
                .put("eventsDigest", digest(canonical(remoteEvents).toByteArray(Charsets.UTF_8)))
            val binding = authority?.invoke(JSONObject().put("eventType", "diagnostic.remote.binding").put("data", expectedBinding)
                .put("businessRefs", JSONObject(correlation.toString())).put("dataRef", reference).put("bindingReceipt", bundle.getJSONObject("bindingReceipt")))
            if (binding == null || binding.opt("verified") != true || binding.optJSONObject("evidence") == null || binding.optJSONObject("binding") == null ||
                canonical(binding.optJSONObject("binding")) != canonical(expectedBinding)) gap("remote_binding_unverified", "The owner must read back an authenticated import/pairing receipt binding these exact bytes, devices and request")
            else bindingEvidence = binding
            val proof = binding?.optJSONObject("recordingProof")
            val health = proof?.optJSONObject("healthSnapshot")
            val incomplete = health?.optJSONArray("incompleteTraces")
            if (proof == null || proof.opt("recordingComplete") != true || proof.optString("bundleDigest") != digest(bytes) ||
                canonical(proof.optJSONObject("sourceCutoff")) != canonical(sourceCutoff) || health == null || health.optInt("schemaVersion") != 2 ||
                health.opt("initialized") != true || incomplete == null || (0 until incomplete.length()).any { incomplete.optString(it) == remoteTraceId } ||
                proof.optString("healthDigest") != digest(canonical(health).toByteArray(Charsets.UTF_8)))
                gap("remote_recording_health_unverified", "The authenticated owner must verify source storage health and the exact source cutoff; imported event presence cannot erase a known recording gap")

            val content = hashMapOf<String, ByteArray>()
            val artifacts = bundle.getJSONArray("evidence")
            for (i in 0 until artifacts.length()) {
                val artifact = artifacts.getJSONObject(i)
                val decoded = Base64.getDecoder().decode(artifact.getString("base64"))
                val sha = artifact.getString("sha256")
                require(decoded.size.toLong() == artifact.getLong("bytes") && digest(decoded) == sha) { "Remote artifact bytes or digest differ" }
                val previous = content.putIfAbsent(sha, decoded)
                require(previous == null || previous.contentEquals(decoded)) { "Remote evidence identity conflicts" }
            }
            val verified = hashSetOf<String>()
            fun checkRef(ref: JSONObject, depth: Int = 0) {
                require(depth <= 128) { "Remote evidence nesting exceeds the supported depth" }
                require(ref.opt("schemaVersion") is Number && ref.getInt("schemaVersion") == 2 && ref.opt("complete") == true && ref.opt("bytes") is Number && ref.getLong("bytes") >= 0 && ref.optString("mimeType").isNotBlank()) { "Remote evidence is unavailable or incomplete" }
                val expected = ref.getString("sha256")
                require(expected.matches(Regex("[a-f0-9]{64}"))) { "Invalid remote evidence identity" }
                if (ref.optString("kind") == "text_capture") {
                    val hash = MessageDigest.getInstance("SHA-256"); var size = 0L
                    val segments = ref.getJSONArray("segments")
                    for (i in 0 until segments.length()) {
                        val part = segments.getJSONObject(i); require(part.optString("kind") != "text_capture") { "Nested remote text captures are unsupported" }
                        checkRef(part, depth + 1)
                        val bytes = requireNotNull(content[part.getString("sha256")]) { "Remote capture segment is missing" }
                        hash.update(bytes); size += bytes.size
                    }
                    require(size == ref.getLong("bytes") && hex(hash.digest()) == expected) { "Remote capture segment ordering or digest differs" }
                } else {
                    val bytes = requireNotNull(content[expected]) { "Remote evidence object is missing" }
                    require(bytes.size.toLong() == ref.getLong("bytes")) { "Remote evidence length differs" }
                }
                verified += expected
            }
            fun nested(value: Any?, depth: Int = 0) {
                require(depth <= 128) { "Remote evidence nesting exceeds the supported depth" }
                when (value) {
                    is JSONObject -> {
                        if (value.has("schemaVersion") && value.has("sha256") && value.has("bytes") && value.has("mimeType") && value.has("complete")) {
                            checkRef(value, depth)
                            if (value.optString("mimeType").contains("json") && value.optString("kind") != "text_capture") {
                                val text = requireNotNull(content[value.getString("sha256")]).toString(Charsets.UTF_8).trimStart()
                                if (text.startsWith("{")) nested(JSONObject(text), depth + 1)
                                else if (text.startsWith("[")) nested(JSONArray(text), depth + 1)
                            }
                        }
                        for (key in value.keys()) nested(value.opt(key), depth + 1)
                    }
                    is JSONArray -> for (i in 0 until value.length()) nested(value.opt(i), depth + 1)
                }
            }
            val events = remote.getJSONArray("events")
            require(events.length() > 0) { "Remote events are missing" }
            val rows = mutableListOf<Pair<JSONObject, JSONObject>>()
            val identities = hashSetOf<String>()
            val sequence = hashMapOf<String, Long>()
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                require(event.optString("traceId") == remoteTraceId && event.optString("deviceId") == remoteDevice) { "Remote trace or device identity differs" }
                require(identities.add(event.getString("eventId"))) { "Remote event identities are duplicated" }
                require(DiagnosticContract.validateEnvelope(event).length() == 0) { "Remote event envelope violates the contract" }
                require(event.getJSONArray("contractIssues").length() == 0) { "Remote recorder reported a contract gap" }
                val unsigned = JSONObject(event.toString()).apply { remove("recordDigest") }
                require(event.getString("recordDigest") == digest(canonical(unsigned).toByteArray(Charsets.UTF_8))) { "Remote event record digest differs" }
                val process = event.getString("processInstanceId")
                val next = event.getLong("sequence")
                require(next > (sequence[process] ?: 0L)) { "Remote event ordering differs" }; sequence[process] = next
                val ref = event.getJSONObject("dataRef"); checkRef(ref)
                val data = JSONObject(requireNotNull(content[ref.getString("sha256")]).toString(Charsets.UTF_8))
                require(DiagnosticContract.validateEvent(event.getString("eventType"), data, event.getJSONObject("businessRefs"), event.getString("outcome")).length() == 0) { "Remote event payload violates the contract" }
                nested(data); rows += event to data
            }
            eventCount = rows.size; evidenceCount = verified.size
            val relevant = rows.filter { it.first.optString("eventType").startsWith("phone.") && correlationKey(it.first.getJSONObject("businessRefs")) == correlationKey(correlation) }
            require(relevant.isNotEmpty()) { "Remote transport does not contain the matching request, peer and pairing generation" }
            val authenticatedSources = relevant.map { it.first.getJSONObject("businessRefs").optString("authenticatedSource") }.toSet()
            require(authenticatedSources.size == 1 && authenticatedSources.single().isNotBlank()) { "Remote authenticated source changed within one request" }
            val selected = rows.filter { correlationKey(it.first.getJSONObject("businessRefs")) == correlationKey(correlation) }
            fun count(type: String) = selected.count { it.first.optString("eventType") == type }
            if (direction == "request_receiver") {
                require(count("phone.model.request") == 1 && count("phone.model.response") + count("phone.model.failure") == 1) { "Remote receiving invocation is missing its request or terminal result" }
                require(selected.any { it.first.optString("eventType") == "model.wire.request" }) { "Remote forwarding boundary was not retained" }
                if (count("phone.model.response") == 1) require(selected.any { it.first.optString("eventType") in setOf("model.wire.capture_closed", "model.wire.response", "model.native.sample") }) { "Remote response lacks its actual upstream protocol observation" }
            } else {
                require(count("phone.transport.request") == 1 && count("phone.transport.closed") == 1) { "Remote sending transport lacks its request or closure" }
                require(count("phone.transport.response") + count("phone.transport.failure") >= 1) { "Remote sending result is missing" }
                require(selected.single { it.first.optString("eventType") == "phone.transport.closed" }.second.optBoolean("localExecutionEnded")) { "Remote sender has not exited" }
            }
            val active = hashSetOf<String>(); val terminal = hashSetOf<String>(); val frameEnds = hashMapOf<String, Int>(); var phoneOffset = 0L
            for ((event, data) in selected) {
                val type = event.getString("eventType"); val definition = DiagnosticContract.definition(type) ?: continue
                require(!type.startsWith("tool.") && !type.startsWith("task.") && type !in setOf("model.plugin.linked", "plugin.invocation.linked", "conversation.speech.linked")) { "This paired-model transport bundle does not prove nested business, plugin or playback execution" }
                if (definition.lifecycle.isNotBlank()) {
                    val id = when { definition.identity.startsWith("refs.") -> event.getJSONObject("businessRefs").optString(definition.identity.substringAfter('.'))
                        definition.identity.startsWith("data.") -> data.optString(definition.identity.substringAfter('.')); else -> event.optString(definition.identity) }
                    val key = definition.lifecycle + ":" + id
                    if (definition.role == "start") require(key !in terminal && active.add(key)) { "Remote execution starts more than once" }
                    if (definition.role == "end" && !(type == "cancellation.observed" && (!data.optBoolean("stopped") || !data.optBoolean("effectKnown")))) require(active.remove(key) && terminal.add(key)) { "Remote terminal result is unpaired or duplicated" }
                }
                if (type == "phone.transport.delta") {
                    require(data.getLong("offset") == phoneOffset && data.getLong("endOffset") - phoneOffset == data.getString("text").length.toLong()) { "Remote output ranges are not contiguous" }
                    phoneOffset = data.getLong("endOffset")
                }
                if (type == "model.wire.response_batch") {
                    val key = event.getString("spanId") + ":" + data.getString("boundary"); val first = data.getInt("firstSequence"); val last = data.getInt("lastSequence"); val frames = data.getJSONArray("frames")
                    require(first == (frameEnds[key] ?: 0) + 1 && last - first + 1 == frames.length()) { "Remote wire batch range differs" }
                    for (i in 0 until frames.length()) require(frames.getJSONObject(i).getInt("sequence") == first + i) { "Remote wire frame sequence differs" }
                    frameEnds[key] = last
                }
                if (type == "model.wire.capture_closed") {
                    val key = event.getString("spanId") + ":" + data.getString("boundary")
                    require(data.getInt("frameCount") == (frameEnds.remove(key) ?: 0)) { "Remote wire closure count differs" }
                }
                require(event.optString("outcome") != "effect_unknown" && type != "phone.claim.receipt.failed") { "Remote effects or business receipts are unconfirmed" }
                if (type == "phone.stream.finished") {
                    require(data.optBoolean("localExecutionEnded") && data.optBoolean("receiptPersisted")) { "Remote worker return lacks a durable execution receipt" }
                    val expected = data.getJSONObject("executionReceipt")
                    val receipts = bundle.optJSONArray("businessReceipts") ?: JSONArray()
                    require((0 until receipts.length()).any { index -> val artifact = receipts.getJSONObject(index)
                        artifact.optString("transportRequestId") == correlation.getString("transportRequestId") && runCatching {
                            checkRef(artifact.getJSONObject("evidence"))
                            canonical(JSONObject(requireNotNull(content[artifact.getJSONObject("evidence").getString("sha256")]).toString(Charsets.UTF_8))) == canonical(expected)
                        }.getOrDefault(false) }) { "Independent remote business receipt bytes are missing or differ" }
                }
            }
            require(active.isEmpty() && frameEnds.isEmpty()) { "Remote calls or received wire streams have no terminal result" }
        } catch (error: Exception) { gap("remote_bundle_invalid", error.javaClass.simpleName + ": " + error.message.orEmpty()) }
        return JSONObject().put("verified", gaps.length() == 0).put("correlation", correlation).put("remoteDeviceId", remoteDevice)
            .put("checkedEvents", eventCount).put("evidenceCount", evidenceCount).put("gaps", gaps).putOpt("bindingEvidence", bindingEvidence)
    }

    internal fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number -> JSONObject.numberToString(value)
        else -> value.toString()
    }
    internal fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
