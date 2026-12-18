package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

internal class DiagnosticIoStats {
    var findTracesCalls = 0
    var lockWaitNanos = 0L
    var findTracesNanos = 0L
    var directoriesListed = 0
    var directoryEntries = 0
    var filesInspected = 0
    var segmentsScanned = 0
    var traceRootListings = 0
    val listedTraceIds = linkedSetOf<String>()
    val scannedTraceIds = linkedSetOf<String>()
    fun reset() {
        findTracesCalls = 0; lockWaitNanos = 0L; findTracesNanos = 0L
        directoriesListed = 0; directoryEntries = 0; filesInspected = 0; segmentsScanned = 0
        traceRootListings = 0; listedTraceIds.clear(); scannedTraceIds.clear()
    }
    fun json() = JSONObject().put("findTracesCalls", findTracesCalls).put("lockWaitNanos", lockWaitNanos)
        .put("findTracesNanos", findTracesNanos).put("directoriesListed", directoriesListed)
        .put("directoryEntries", directoryEntries).put("filesInspected", filesInspected)
        .put("segmentsScanned", segmentsScanned).put("traceRootListings", traceRootListings)
        .put("listedTraceIds", JSONArray(listedTraceIds)).put("scannedTraceIds", JSONArray(scannedTraceIds))
}

/** The original directory remains read-only. New, append-only records live in its v2 generation. */
class DiagnosticLog private constructor(
    val directory: File,
    private val build: String,
    private val freeSpace: () -> Long,
    private val warning: (JSONObject) -> Unit,
    private val lowSpaceBytes: Long,
    private val clock: () -> Long,
    recoveryExecutor: Executor?
) : Closeable {
    constructor(directory: File, build: String = "", freeSpace: () -> Long = { directory.usableSpace },
                warning: (JSONObject) -> Unit = {}, lowSpaceBytes: Long = 256L * 1024 * 1024,
                clock: () -> Long = System::currentTimeMillis) :
        this(directory, build, freeSpace, warning, lowSpaceBytes, clock, null)

    private var historyRecovery = "pending"
    val storageDirectory = File(directory, "v2")
    private val lock = locks.computeIfAbsent(directory.absoluteFile.normalize().path) { Any() }
    private val redactor = DiagnosticRedactor()
    private val processId = UUID.randomUUID().toString()
    /** Restart, recovery and re-display observations of this process; earlier traces stay closed. */
    val startupTraceId = STARTUP_PREFIX + processId
    private var startupSpanId: String? = null
    private val startedNs = System.nanoTime()
    private val incomplete = linkedSetOf<String>()
    private val warnings = linkedMapOf<String, JSONObject>()
    private val segments = mutableMapOf<String, File>()
    private val segmentTouched = mutableMapOf<String, Long>()
    private val predecessors = mutableMapOf<String, String?>()
    private var sequence = 0L
    private var deviceId = "unavailable"
    private var availableBytes = -1L
    private var initialized = false
    private var closed = false
    private var notifying = false
    private var recorderChannel: FileChannel? = null
    private var recorderLock: FileLock? = null
    private var referenceIndex = JSONObject()
    private var indexPositions = JSONObject()
    private var indexLoaded = false
    private var indexStamp = ""
    private var referenceIndexDirty = false
    internal val ioStats = DiagnosticIoStats()

    init {
        require(lowSpaceBytes >= 0)
        synchronized(lock) {
            try {
                privateDirectory(storageDirectory)
                val manifest = File(storageDirectory, "manifest.json")
                if (manifest.exists()) {
                    val saved = JSONObject(manifest.readText())
                    require(saved.getInt("schemaVersion") == VERSION) { "Unsupported diagnostic schema" }
                    deviceId = saved.getString("deviceId")
                } else {
                    deviceId = UUID.randomUUID().toString()
                    atomic(manifest, JSONObject().put("schemaVersion", VERSION).put("deviceId", deviceId)
                        .put("retention", "retain_all").toString().toByteArray())
                }
                val health = File(storageDirectory, "health.json")
                if (health.isFile) {
                    val saved = JSONObject(health.readText())
                    require(saved.getInt("schemaVersion") == VERSION) { "Unsupported diagnostic health schema" }
                    saved.getJSONArray("incompleteTraces").let { rows -> for (i in 0 until rows.length()) incomplete += rows.getString(i) }
                    saved.getJSONArray("warnings").let { rows -> for (i in 0 until rows.length()) rows.getJSONObject(i).let { warnings[it.getString("code")] = it } }
                }
                val recorders = File(storageDirectory, "recorders")
                privateDirectory(recorders)
                recorderChannel = FileChannel.open(File(recorders, "$processId.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                recorderLock = recorderChannel!!.lock()
                atomic(File(recorders, "$processId.json"), JSONObject().put("schemaVersion", VERSION)
                    .put("processInstanceId", processId).put("startedAtUtc", now()).toString().toByteArray())
                initialized = true
                pruneStaleEventIdentityWarning()
                space()
                if (recoveryExecutor == null) {
                    recoverInterruptedRecorders()
                    recoverDamagedSegments()
                    refreshReferenceIndex()
                    historyRecovery = "complete"
                    clearRecoveryFailureWarning()
                }
            } catch (error: Exception) {
                recorderLock?.release(); recorderChannel?.close()
                recorderLock = null; recorderChannel = null; initialized = false
                historyRecovery = "failed"
                failed(null, "initialize_failed", error)
            }
        }
        if (initialized && recoveryExecutor != null) {
            try { recoveryExecutor.execute(::recoverHistory) }
            catch (error: Exception) { recoveryFailed(error) }
        }
    }

    private fun recoverHistory() {
        try {
            if (synchronized(lock) { closed }) return
            recoverInterruptedRecorders()
            recoverDamagedSegments()
            // findTraces catches the derived index up to the journal before serving a lookup.
            synchronized(lock) {
                if (!closed) {
                    historyRecovery = "complete"
                    clearRecoveryFailureWarning()
                }
            }
        } catch (error: Exception) { recoveryFailed(error) }
    }

    private fun recoveryFailed(error: Exception) = synchronized(lock) {
        if (!closed) {
            historyRecovery = "failed"
            failed(null, "history_recovery_failed", error)
        }
    }

    fun registerSecret(value: String) = redactor.register(value)
    fun context(traceId: String = UUID.randomUUID().toString(), component: String,
                businessRefs: JSONObject = JSONObject(), parentSpanId: String? = null,
                links: JSONArray = JSONArray(), spanId: String = UUID.randomUUID().toString()): DiagnosticContext {
        requireId(traceId); requireId(spanId); require(component.isNotBlank()); parentSpanId?.let(::requireId)
        return DiagnosticContext(this, traceId, spanId, parentSpanId, component, JSONObject(businessRefs.toString()), JSONArray(links.toString()))
    }

    /** True only when this process already appended to the trace, so the trace is still being lived. */
    fun appendedByThisProcess(traceId: String): Boolean = synchronized(lock) { segments.containsKey(traceId) }

    /**
     * A context in this startup's own trace that links to [subjectTraceId]. Facts observed after the
     * subject finished (recovery checks, re-display) are written here, never appended to the subject.
     */
    fun observationContext(subjectTraceId: String, component: String, businessRefs: JSONObject = JSONObject(),
                           spanId: String = UUID.randomUUID().toString()): DiagnosticContext = synchronized(lock) {
        requireId(subjectTraceId)
        val links = JSONArray().put(JSONObject().put("relation", OBSERVES).put("traceId", subjectTraceId))
        context(startupTraceId, component, businessRefs, startupRoot(), links, spanId)
    }

    private fun startupRoot(): String? {
        startupSpanId?.let { return it }
        if (!initialized || closed) return null
        val span = "startup-root"
        val started = context(startupTraceId, "diagnostics.startup", spanId = span).event("trace.started",
            JSONObject().put("profile", "system").put("profileVersion", DiagnosticContract.VERSION)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)))
        if (started != null) startupSpanId = span
        return startupSpanId
    }

    private data class PreparedFact(val prepared: JSONObject, val clean: JSONObject)
    private fun prepareFact(context: DiagnosticContext, type: String, data: JSONObject, outcome: String,
                            eventId: String, occurredAtUtc: String?): PreparedFact = synchronized(lock) {
        requireId(eventId); require(type.isNotBlank())
        val clean = redactor.safe(data) as JSONObject
        val refs = redactor.safe(context.businessRefs) as JSONObject
        val problems = DiagnosticContract.validateEvent(type, clean, refs, outcome)
        val payload = evidence(context.traceId, canonical(clean).toByteArray(Charsets.UTF_8), "application/json", "event-data", true)
        PreparedFact(JSONObject().put("schemaVersion", VERSION).put("contractVersion", DiagnosticContract.VERSION)
            .put("eventId", eventId).put("eventType", type).put("traceId", context.traceId).put("spanId", context.spanId)
            .put("parentSpanId", context.parentSpanId ?: JSONObject.NULL).put("links", redactor.safe(context.links))
            .put("component", context.component).put("businessRefs", refs).put("outcome", outcome).put("dataRef", payload)
            .put("atUtc", occurredAtUtc ?: now()).put("originProcessInstanceId", processId).put("contractIssues", problems)
            .apply { if (!payload.optBoolean("complete")) put("pendingData", clean) }, clean)
    }

    /** Redacted facts can be stored with the host business transaction before delivery. */
    internal fun prepare(context: DiagnosticContext, type: String, data: JSONObject, outcome: String,
                         eventId: String, occurredAtUtc: String?): JSONObject =
        prepareFact(context, type, data, outcome, eventId, occurredAtUtc).prepared

    /** Same event ID and facts return the first event. Conflicts never overwrite prior records. */
    fun publish(prepared: JSONObject): JSONObject? = publishPrepared(prepared, true)

    private fun publishPrepared(prepared: JSONObject, deduplicate: Boolean, immediate: JSONObject? = null): JSONObject? = synchronized(lock) {
        val traceId = prepared.optString("traceId")
        var identityChannel: FileChannel? = null
        var identityLock: FileLock? = null
        try {
            ensureInitialized()
            if (deduplicate) {
                identityChannel = FileChannel.open(File(storageDirectory, "event-identities.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                identityLock = identityChannel.lock()
            }
            require(prepared.getInt("schemaVersion") == VERSION) { "Unsupported prepared event schema" }
            requireId(traceId); requireId(prepared.getString("eventId")); requireId(prepared.getString("spanId"))
            val row = JSONObject(prepared.toString())
            if (!row.getJSONObject("dataRef").optBoolean("complete") && row.has("pendingData")) {
                val bytes=canonical(row.getJSONObject("pendingData")).toByteArray(Charsets.UTF_8)
                require(digest(bytes)==row.getJSONObject("dataRef").getString("sha256")) { "Pending diagnostic fact digest mismatch" }
                val materialized=evidence(traceId,bytes,"application/json","event-data",true)
                if(!materialized.optBoolean("complete")) return@synchronized null
                row.put("dataRef",materialized)
            }
            row.remove("pendingData")
            val data = immediate ?: JSONObject(readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            val problems = if (immediate != null) row.getJSONArray("contractIssues")
                else DiagnosticContract.validateEvent(row.getString("eventType"), data, row.getJSONObject("businessRefs"), row.getString("outcome"))
            row.put("contractIssues", problems)
            val fingerprint = eventFingerprint(row)
            val duplicate = if (deduplicate) findEvent(traceId, row.getString("eventId")) else null
            if (duplicate != null) {
                if (eventFingerprint(duplicate) != fingerprint) {
                    failed(traceId, "event_id_conflict", IllegalStateException("Event identity refers to different facts"))
                    return@synchronized null
                }
                return@synchronized duplicate
            }
            if (problems.length() > 0) markIncomplete(traceId)
            val target = segment(traceId)
            row.put("deviceId", deviceId).put("processInstanceId", processId).put("sequence", ++sequence)
                .put("observedAtUtc", now()).put("monotonicOffsetNs", System.nanoTime() - startedNs)
                .put("build", build.ifBlank { "unknown" }).put("segmentId", target.nameWithoutExtension)
                .put("previousSegmentId", predecessors[traceId] ?: JSONObject.NULL)
                .put("fingerprint", fingerprint).put("completeness", if (traceId in incomplete) "incomplete" else "complete")
            row.put("recordDigest", digest(canonical(row).toByteArray(Charsets.UTF_8)))
            FileChannel.open(target.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { channel ->
                privateFile(target)
                channel.lock().use {
                    val bytes = ByteBuffer.wrap((row.toString() + "\n").toByteArray(Charsets.UTF_8))
                    while (bytes.hasRemaining()) channel.write(bytes)
                    channel.force(true)
                }
            }
            segmentTouched[traceId] = System.currentTimeMillis()
            if (indexLoaded) {
                indexEvent(row, data)
                indexPositions.put(target.relativeTo(storageDirectory).invariantSeparatorsPath, target.length())
                referenceIndexDirty = true
            }
            row
        } catch (error: Exception) {
            failed(traceId.takeIf { it.matches(ID) }, "event_write_failed", error); segments.remove(traceId); segmentTouched.remove(traceId); null
        } finally { identityLock?.release(); identityChannel?.close() }
    }

    internal fun emit(context: DiagnosticContext, type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject? {
        val fact = prepareFact(context, type, data, outcome, eventId ?: UUID.randomUUID().toString(), occurredAtUtc)
        val complete = fact.prepared.getJSONObject("dataRef").optBoolean("complete")
        return publishPrepared(fact.prepared, eventId != null, if (complete) fact.clean else null)
    }
    internal fun text(traceId: String, value: String, mimeType: String, name: String): JSONObject {
        val clean = redactor.safe(value) as String
        return evidence(traceId, clean.toByteArray(Charsets.UTF_8), mimeType, name, clean != value)
    }
    internal fun json(traceId: String, value: Any, name: String): JSONObject =
        evidence(traceId, canonical(redactor.safe(value)).toByteArray(Charsets.UTF_8), "application/json", name, true)
    internal fun blob(traceId: String, bytes: ByteArray, mimeType: String, name: String): JSONObject {
        require(mimeType.isNotBlank())
        return if (mimeType.startsWith("text/") || mimeType.contains("json") || mimeType.contains("xml"))
            text(traceId, bytes.toString(Charsets.UTF_8), mimeType, name)
        else evidence(traceId, bytes.copyOf(), mimeType, name, false)
    }
    internal fun redactText(value: String) = redactor.safe(value) as String
    internal fun streamRedactor() = DiagnosticStreamRedactor(redactor)
    internal fun capturedText(traceId: String, value: String, mimeType: String, name: String) =
        evidence(traceId, value.toByteArray(Charsets.UTF_8), mimeType, name, true)

    private fun evidence(traceId: String, bytes: ByteArray, mimeType: String, name: String, redacted: Boolean): JSONObject = synchronized(lock) {
        val hash = digest(bytes)
        val ref = JSONObject().put("schemaVersion", VERSION).put("sha256", hash).put("bytes", bytes.size)
            .put("mimeType", mimeType).put("name", redactor.text(name)).put("redacted", redacted)
        try {
            ensureInitialized(); space()
            // Evidence lives in its trace's own folder, so it is kept and rolled away with that trace.
            ref.put("trace", traceId)
            val target = evidenceFile(hash, VERSION, traceId)
            if (target.isFile) require(target.length() == bytes.size.toLong()) { "Diagnostic evidence is corrupted" }
            else atomic(target, bytes)
            ref.put("complete", true).put("completeness", if (redacted) "redacted" else "complete")
        } catch (error: Exception) {
            failed(traceId, "evidence_write_failed", error); ref.put("complete", false).put("completeness", "write_failed")
        }
    }

    fun readTrace(traceId: String): JSONArray = readTraceReport(traceId, VERSION, false).getJSONArray("events")
    fun readLegacyTraceReport(traceId: String): JSONObject = readTraceReport(traceId, LEGACY_VERSION)
    /**
     * One trace's own events, plus observations that later startups recorded about it in their own
     * traces (linked with relation "observes"), so a reader gets the whole history of one operation.
     */
    fun readTraceReport(traceId: String, schemaVersion: Int = VERSION, includeObservations: Boolean = true): JSONObject {
        requireId(traceId); requireVersion(schemaVersion)
        val events = JSONArray(); val issues = JSONArray(); val seen = mutableMapOf<String, String>()
        if (schemaVersion==LEGACY_VERSION) {
            val manifest=File(directory,"manifest.json")
            if(manifest.exists() && runCatching { JSONObject(manifest.readText()).getInt("schemaVersion")==LEGACY_VERSION }.getOrDefault(false).not()) {
                return JSONObject().put("schemaVersion",schemaVersion).put("traceId",traceId).put("events",events)
                    .put("issues",issues.put(JSONObject().put("code","unsupported_legacy_manifest").put("detail","Historical manifest is unreadable or has another explicit version")))
                    .put("legacy",true).put("storageComplete",false).put("complete",false).put("status","legacy_unverified")
            }
        } else if (!initialized) issues.put(JSONObject().put("code","store_unavailable").put("detail","Recorder metadata is unavailable or unsupported"))
        val files = synchronized(lock) {
            if (schemaVersion == VERSION && historyRecovery != "complete")
                issues.put(JSONObject().put("code","history_recovery_$historyRecovery"))
            traceFiles(traceId, schemaVersion).map { it to it.length() }
        }
        if (schemaVersion == VERSION && synchronized(lock) { traceId in incomplete }) {
            issues.put(JSONObject().put("code", "recording_gap").put("traceId", traceId)
                .put("detail", "The recorder persisted a write, identity or contract failure for this trace"))
        }
        for ((file, length) in files) scan(file, length, traceId, schemaVersion, issues) { row ->
            val identity = row.getString("eventId"); val fingerprint = eventFingerprint(row)
            val previous = seen.putIfAbsent(identity, fingerprint)
            if (previous != null) {
                if (previous != fingerprint) issues.put(issue("event_id_conflict", file, 0, length, "Conflicting duplicate event"))
            } else {
                events.put(row)
                val failures = inspectEvidence(row.getJSONObject("dataRef")).getJSONArray("issues")
                for (index in 0 until failures.length()) issues.put(JSONObject(failures.getJSONObject(index).toString()).put("eventId", identity).put("segment", file.name))
            }
        }
        val report = JSONObject().put("schemaVersion", schemaVersion).put("traceId", traceId).put("events", events).put("issues", issues)
            .put("legacy", schemaVersion == LEGACY_VERSION).put("storageComplete", issues.length() == 0)
            .put("complete", false).put("status", if (schemaVersion == LEGACY_VERSION) "legacy_unverified" else "unverified")
        if (schemaVersion == VERSION && includeObservations) readObservations(traceId, report)
        return report
    }

    private fun readObservations(traceId: String, report: JSONObject) {
        val observers = JSONArray(); val rows = mutableListOf<JSONObject>(); val issues = JSONArray()
        val sources = synchronized(lock) {
            runCatching { observingTraces(traceId) }.getOrElse {
                issues.put(JSONObject().put("code", "observation_index_unavailable").put("detail", redactor.text(it.message.orEmpty())))
                emptyList()
            }.map { it to traceFiles(it, VERSION).map { file -> file to file.length() } }
        }
        for ((observer, files) in sources) {
            observers.put(observer)
            val seen = hashSetOf<String>()
            for ((file, length) in files) scan(file, length, observer, VERSION, issues) { row ->
                if (observes(row, traceId) && seen.add(row.getString("eventId"))) {
                    rows += row
                    val failures = inspectEvidence(row.getJSONObject("dataRef")).getJSONArray("issues")
                    for (index in 0 until failures.length()) issues.put(JSONObject(failures.getJSONObject(index).toString())
                        .put("eventId", row.getString("eventId")).put("traceId", observer))
                }
            }
        }
        report.put("observedBy", observers)
            .put("observations", JSONArray(rows.sortedBy { it.optString("observedAtUtc") }))
            .put("observationIssues", issues)
    }

    fun readEvidence(reference: JSONObject): ByteArray = ByteArrayOutputStream().also { copyEvidence(reference, it) }.toByteArray()
    /** Readers do not hold the writer mutex. The caller accepts bytes only after the final digest check. */
    fun copyEvidence(reference: JSONObject, output: OutputStream) {
        requireVersion(reference.getInt("schemaVersion"))
        require(reference.getBoolean("complete")) { "Incomplete capture; read its retained segments individually" }
        copyEvidenceBytes(reference, output)
    }
    private fun copyEvidenceBytes(ref: JSONObject, output: OutputStream) {
        val version = ref.getInt("schemaVersion"); requireVersion(version)
        val expected = ref.getString("sha256"); requireHash(expected)
        val hash = MessageDigest.getInstance("SHA-256"); var count = 0L
        val sink = object : OutputStream() {
            override fun write(value: Int) { hash.update(value.toByte()); count++; output.write(value) }
            override fun write(data: ByteArray, offset: Int, length: Int) { hash.update(data, offset, length); count += length; output.write(data, offset, length) }
        }
        if (ref.optString("kind") == "text_capture") {
            val parts = ref.getJSONArray("segments")
            for (index in 0 until parts.length()) {
                val part = parts.getJSONObject(index)
                require(part.optString("kind") != "text_capture") { "Nested captures are unsupported" }
                copyEvidence(part, sink)
            }
        } else evidenceFile(expected, version, ref.optString("trace").takeIf(String::isNotEmpty)).inputStream().use { it.copyTo(sink) }
        require(count == ref.getLong("bytes") && hex(hash.digest()) == expected) { "Diagnostic evidence digest mismatch" }
    }

    fun inspectEvidence(reference: JSONObject): JSONObject {
        val issues = JSONArray(); val visited = mutableSetOf<String>(); var count = 0
        fun visit(value: Any?, path: String) {
            when (value) {
                is JSONObject -> if (isEvidence(value)) {
                    val id = value.optInt("schemaVersion").toString() + ":" + value.optString("sha256") + ":" + value.optString("kind")
                    if (!visited.add(id)) return
                    count++
                    if (!value.optBoolean("complete")) issues.put(JSONObject().put("code", "evidence_incomplete").put("path", path)
                        .put("sha256", value.optString("sha256")).put("detail", value.optString("completeness", "unknown")))
                    try {
                        if (value.optString("kind") == "text_capture") {
                            val parts = value.getJSONArray("segments")
                            for (index in 0 until parts.length()) visit(parts.get(index), "$path.segments[$index]")
                            copyEvidenceBytes(value, DISCARD)
                        } else {
                            copyEvidenceBytes(value, DISCARD)
                            if (value.optString("mimeType").contains("json")) {
                                val raw = readEvidence(value).toString(Charsets.UTF_8)
                                val parsed=runCatching { JSONTokener(raw).nextValue() }.getOrElse {
                                    if (value.optString("name")=="event-data") throw it else null
                                }
                                visit(parsed, "$path.data")
                            }
                        }
                    } catch (error: Exception) { issues.put(JSONObject().put("code", "evidence_unavailable").put("path", path)
                        .put("sha256", value.optString("sha256")).put("detail", redactor.text(error.message.orEmpty()))) }
                } else value.keys().forEach { visit(value.opt(it), "$path.$it") }
                is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index), "$path[$index]")
            }
        }
        visit(reference, "evidence")
        return JSONObject().put("complete", issues.length() == 0).put("count", count).put("issues", issues)
    }

    fun traceIds(schemaVersion: Int = VERSION): List<String> {
        requireVersion(schemaVersion)
        val folder = if (schemaVersion == VERSION) File(storageDirectory, "traces") else File(directory, "traces")
        val listed = folder.listFiles().orEmpty()
        ioStats.directoriesListed++
        ioStats.directoryEntries += listed.size
        if (schemaVersion == VERSION) ioStats.traceRootListings++
        return listed.filter { if (schemaVersion == VERSION) it.isDirectory else it.isFile && it.extension == "jsonl" }
            .map { if (schemaVersion == VERSION) it.name else it.nameWithoutExtension }.sorted()
    }
    /** Only declared correlation identities are indexed; arbitrary text and credentials are never indexed. */
    fun findTraces(reference: String, value: String): List<String> {
        val entered = System.nanoTime()
        return synchronized(lock) {
            val acquired = System.nanoTime()
            ioStats.findTracesCalls++
            ioStats.lockWaitNanos += acquired - entered
            val started = acquired
            try {
                require(reference in INDEX_FIELDS) { "Unsupported diagnostic reference" }
                require(value.isNotBlank() && value.length <= 512) { "Invalid diagnostic reference value" }
                refreshReferenceIndex()
                val key=digest((reference+"\u0000"+value).toByteArray(Charsets.UTF_8))
                val candidates=referenceIndex.optJSONArray(key) ?: return@synchronized emptyList()
                (0 until candidates.length()).map(candidates::getString).filter { traceId ->
                    var matched=false
                    for(file in traceFiles(traceId,VERSION)) scan(file,file.length(),traceId,VERSION,JSONArray()) { row ->
                        if(row.optJSONObject("businessRefs")?.optString(reference)==value) matched=true
                        if(!matched && row.optString("eventType")=="capture.bound") {
                            val data=runCatching { JSONObject(readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }.getOrNull()
                            if(data?.optString(reference)==value) matched=true
                        }
                    }
                    matched
                }.distinct().sorted()
            } finally { ioStats.findTracesNanos += System.nanoTime() - started }
        }
    }
    /** Traces whose events link to [traceId] with relation "observes"; verified against the source records. */
    fun observingTraces(traceId: String): List<String> = synchronized(lock) {
        requireId(traceId)
        refreshReferenceIndex()
        val candidates = referenceIndex.optJSONArray(observerKey(traceId)) ?: return@synchronized emptyList()
        (0 until candidates.length()).map(candidates::getString).distinct().filter { observer ->
            var matched = false
            for (file in traceFiles(observer, VERSION)) scan(file, file.length(), observer, VERSION, JSONArray()) { if (observes(it, traceId)) matched = true }
            matched
        }.sorted()
    }
    private fun observerKey(traceId: String) = digest(("links.$OBSERVES\u0000$traceId").toByteArray(Charsets.UTF_8))
    private fun loadReferenceIndex() {
        val file=File(storageDirectory,"index/references.json")
        val stamp=if(file.isFile) Files.getLastModifiedTime(file.toPath()).toString()+":"+file.length() else ""
        if (indexLoaded && stamp==indexStamp) return
        indexLoaded=true;indexStamp=stamp
        if(!file.isFile) return
        try {
            val saved=JSONObject(file.readText())
            val body=JSONObject(saved.toString()).apply { remove("sha256") }
            require(saved.getInt("schemaVersion")==VERSION && saved.getString("sha256")==digest(canonical(body).toByteArray(Charsets.UTF_8)))
            val refs=saved.getJSONObject("references")
            for(key in refs.keys()) {
                val values=referenceIndex.optJSONArray(key) ?: JSONArray().also { referenceIndex.put(key,it) }
                val incoming=refs.getJSONArray(key)
                for(index in 0 until incoming.length()) {
                    val trace=incoming.getString(index)
                    if(trace.matches(ID) && (0 until values.length()).none { values.getString(it)==trace }) values.put(trace)
                }
            }
            val positions=saved.getJSONObject("positions")
            for(key in positions.keys()) indexPositions.put(key,maxOf(indexPositions.optLong(key),positions.optLong(key)))
        } catch (_: Exception) { indexPositions=JSONObject() }
    }
    private fun indexEvent(row:JSONObject,data:JSONObject?) {
        loadReferenceIndex()
        val refs=row.optJSONObject("businessRefs") ?: JSONObject()
        for(field in INDEX_FIELDS) {
            val values=mutableSetOf<String>()
            refs.opt(field)?.takeIf { it is String || it is Number }?.toString()?.let(values::add)
            if(row.optString("eventType")=="capture.bound") data?.opt(field)?.takeIf { it is String || it is Number }?.toString()?.let(values::add)
            for(value in values.filter { it.isNotBlank() && it.length<=512 }) {
                val key=digest((field+"\u0000"+value).toByteArray(Charsets.UTF_8))
                val traces=referenceIndex.optJSONArray(key) ?: JSONArray().also { referenceIndex.put(key,it) }
                if((0 until traces.length()).none { traces.getString(it)==row.getString("traceId") }) traces.put(row.getString("traceId"))
            }
        }
        val links=row.optJSONArray("links") ?: JSONArray()
        for(index in 0 until links.length()) {
            val link=links.optJSONObject(index) ?: continue
            val subject=link.optString("traceId")
            if(link.optString("relation")!=OBSERVES || !subject.matches(ID) || subject==row.getString("traceId")) continue
            val traces=referenceIndex.optJSONArray(observerKey(subject)) ?: JSONArray().also { referenceIndex.put(observerKey(subject),it) }
            if((0 until traces.length()).none { traces.getString(it)==row.getString("traceId") }) traces.put(row.getString("traceId"))
        }
    }
    private fun refreshReferenceIndex(): Boolean {
        loadReferenceIndex()
        var changed = referenceIndexDirty
        for(traceId in traceIds()) for(file in traceFiles(traceId,VERSION)) {
            ioStats.filesInspected++
            val key=file.relativeTo(storageDirectory).invariantSeparatorsPath
            val offset=indexPositions.optLong(key,0)
            val length=file.length()
            if(offset==length) continue
            val issues=JSONArray()
            scan(file,length,traceId,VERSION,issues,offset.coerceAtMost(length)) { row ->
                val data=if(row.optString("eventType")=="capture.bound")
                    runCatching { JSONObject(readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }.getOrNull() else null
                indexEvent(row,data)
            }
            // A partial tail is revisited on the next refresh; its bytes are never discarded.
            if(issues.length()==0) { indexPositions.put(key,length); changed=true }
        }
        if(changed) saveReferenceIndex()
        return changed
    }
    private fun saveReferenceIndex() {
        if(!initialized) return
        try {
            FileChannel.open(File(storageDirectory,"index-write.lock").toPath(),StandardOpenOption.CREATE,StandardOpenOption.WRITE).use { channel ->
                channel.lock().use {
                    loadReferenceIndex()
                    val data=JSONObject().put("schemaVersion",VERSION).put("references",referenceIndex).put("positions",indexPositions)
                    data.put("sha256",digest(canonical(data).toByteArray(Charsets.UTF_8)))
                    val target=File(storageDirectory,"index/references.json")
                    atomic(target,data.toString().toByteArray(Charsets.UTF_8))
                    indexStamp=Files.getLastModifiedTime(target.toPath()).toString()+":"+target.length()
                    referenceIndexDirty=false
                }
            }
        } catch (_: Exception) { /* Derived cache is rebuilt from append-only source records after restart or a miss. */ }
    }
    fun verifyTrace(traceId: String, businessEvidence: ((JSONObject) -> JSONObject)? = null): JSONObject =
        redactor.safe(DiagnosticVerifier(this).verify(traceId, businessEvidence)) as JSONObject
    fun persistVerification(report: JSONObject): JSONObject {
        val traceId = report.getString("traceId"); requireId(traceId)
        val bytes = canonical(redactor.safe(report)).toByteArray(Charsets.UTF_8); val hash = digest(bytes)
        synchronized(lock) {
            ensureInitialized()
            val target = File(storageDirectory, "reports/$traceId/$hash.json")
            if (target.exists()) require(digest(target) == hash) { "Verification report is corrupted" } else atomic(target, bytes)
        }
        return JSONObject().put("sha256", hash).put("bytes", bytes.size).put("traceId", traceId)
    }
    /**
     * Traces this process appended to recently; maintenance never moves their directories. The
     * segment map itself keeps completed traces for the life of the process, so plain keys would
     * protect every trace forever and cleanup would never run.
     */
    fun activeTraceIds(): Set<String> = synchronized(lock) {
        val cutoff = System.currentTimeMillis() - ACTIVE_TRACE_MILLIS
        segmentTouched.entries.removeAll { it.value < cutoff }
        segmentTouched.keys.toSet()
    }

    fun status(): JSONObject = synchronized(lock) {
        space()
        JSONObject().put("schemaVersion", VERSION).put("directory", directory.absolutePath).put("storageDirectory", storageDirectory.absolutePath)
            .put("retention", "retain_all").put("automaticDeletion", false).put("initialized", initialized && !closed)
            .put("availableBytes", availableBytes).put("migrationRequired", warnings.containsKey("low_space"))
            .put("historyRecovery", historyRecovery)
            .put("complete", initialized && !closed && historyRecovery == "complete" && incomplete.isEmpty() && warnings.keys.none { it != "low_space" })
            .put("meaning", "recorder_health_only").put("incompleteTraces", JSONArray(incomplete.toList()))
            .put("warnings", JSONArray(warnings.values.map { JSONObject(it.toString()) }))
    }
    override fun close() = synchronized(lock) {
        if (!closed) {
            startupSpanId?.let { span -> context(startupTraceId, "diagnostics.startup", spanId = span)
                .event("trace.finished", JSONObject().put("result", "closed"), "ok") }
            if (referenceIndexDirty) { saveReferenceIndex(); referenceIndexDirty = false }
            if (initialized) try { atomic(File(storageDirectory, "recorders/$processId.closed.json"),
                JSONObject().put("closedAtUtc", now()).put("processInstanceId", processId).toString().toByteArray()) }
            catch (error: Exception) { failed(null, "close_failed", error) }
            recorderLock?.release(); recorderChannel?.close(); recorderLock = null; recorderChannel = null; closed = true
        }
    }

    private fun recoverInterruptedRecorders() {
        val folder = File(storageDirectory, "recorders")
        for (file in folder.listFiles().orEmpty().filter { it.extension == "json" && !it.name.endsWith(".closed.json") }) {
            val previous = file.nameWithoutExtension
            if (previous == processId || !previous.matches(ID) || File(folder, "$previous.closed.json").exists()) continue
            // A recorder whose interruption was fully observed once is not rescanned on every start.
            if (File(folder, "$previous.recovered").exists()) continue
            val ownerFile = File(folder, "$previous.lock")
            if (!ownerFile.isFile) continue
            val inactive = try { FileChannel.open(ownerFile.toPath(), StandardOpenOption.WRITE).use { channel ->
                val acquired = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (acquired == null) false else { acquired.release(); true }
            } } catch (_: IOException) { false }
            if (!inactive) continue
            var transient = false
            for (traceId in traceIds()) {
                // The startup trace only holds observations about other traces; its interruption is not news.
                if (traceId.startsWith(STARTUP_PREFIX)) continue
                val parts = synchronized(lock) {
                    if (closed) return
                    traceFiles(traceId, VERSION).map { it to it.length() }
                }
                if (parts.none { it.first.name.contains(previous) }) continue
                val issues = JSONArray()
                var finished = false
                var sourceEvents = 0
                var sourceOnlyRecovery = true
                var sourceDamaged = false
                for ((part,length) in parts) {
                    val partIssues = JSONArray()
                    scan(part, length, traceId, VERSION, partIssues) {
                        if (it.optString("eventType") == "trace.finished") finished = true
                        if (it.optString("processInstanceId") == previous) {
                            sourceEvents++
                            if (it.optString("eventType") != "recovery.observed") sourceOnlyRecovery = false
                        }
                    }
                    for (index in 0 until partIssues.length()) issues.put(partIssues.get(index))
                    if (part.name.contains(previous) && partIssues.length() > 0) sourceDamaged = true
                }
                // A segment locked by a live writer is unreadable for a moment; check it on a later start.
                if (unavailable(issues)) { transient = true; continue }
                if (finished && issues.length() == 0) continue
                // A recovery observation is never evidence of another interruption. Skip a source
                // recorder that only wrote recovery.observed in this trace and left readable segments.
                if (sourceEvents > 0 && sourceOnlyRecovery && !sourceDamaged) continue
                val data = JSONObject().put("previousProcessInstanceId", previous).put("recoveredFrom", previous)
                    .put("reason", "recorder_interrupted").put("externalEffects", "not_observed").put("issues", issues)
                // The facts can change after a locked segment becomes readable. A recovery event is
                // an observation, so its identity includes the observation rather than only the
                // interrupted recorder and trace.
                val id = recoveryEventId(traceId, "recorder:$previous", data)
                synchronized(lock) {
                    if (closed) return
                    observeRecovery(traceId, id, data)
                }
            }
            synchronized(lock) {
                if (closed) return
                if (!transient) atomic(File(folder, "$previous.recovered"), JSONObject().put("schemaVersion", VERSION)
                    .put("processInstanceId", previous).put("observedBy", processId).put("atUtc", now()).toString().toByteArray())
            }
        }
    }

    /** Each distinct recovery conclusion is recorded once, in the startup trace that first observed it. */
    private fun observeRecovery(subject: String, id: String, data: JSONObject) {
        if (findEvent(subject, id) != null || observingTraces(subject).any { findEvent(it, id) != null }) return
        observationContext(subject, "diagnostics.recovery", spanId = id).event("recovery.observed", data, "incomplete", eventId = id)
    }
    private fun unavailable(issues: JSONArray) =
        (0 until issues.length()).any { issues.optJSONObject(it)?.optString("code") == "segment_unavailable" }
    private fun recoverDamagedSegments() {
        for (traceId in traceIds()) for (file in traceFiles(traceId, VERSION)) {
            // A live writer's byte-range lock can make a segment briefly unreadable on Windows.
            try { inspectSegment(traceId, file) } catch (_: IOException) {}
        }
    }

    private fun clearRecoveryFailureWarning() {
        if (warnings.remove("history_recovery_failed") != null) saveHealth()
    }

    /** Older recovery attempts reused an event ID while their issue list could still grow. Once the
     * durable trace no longer contains conflicting identities, that warning describes no current fact. */
    private fun pruneStaleEventIdentityWarning() {
        val warning = warnings["event_id_conflict"] ?: return
        val traceId = warning.optString("traceId")
        if (!traceId.matches(ID)) return
        val files = traceFiles(traceId, VERSION)
        if (files.isEmpty()) {
            warnings.remove("event_id_conflict")
            saveHealth()
            return
        }
        val seen = mutableMapOf<String, String>()
        val issues = JSONArray()
        var conflict = false
        for (file in files) scan(file, file.length(), traceId, VERSION, issues) { row ->
            val id = row.getString("eventId")
            val fingerprint = eventFingerprint(row)
            val previous = seen.putIfAbsent(id, fingerprint)
            if (previous != null && previous != fingerprint) conflict = true
        }
        if (!conflict && issues.length() == 0) {
            warnings.remove("event_id_conflict")
            saveHealth()
        }
    }

    private fun recoveryEventId(traceId: String, source: String, data: JSONObject): String =
        "recovery-" + digest(canonical(JSONObject().put("traceId", traceId).put("source", source)
            .put("data", data)).toByteArray(Charsets.UTF_8))

    private fun inspectSegment(traceId: String, file: File) {
        while (true) {
            val issues = JSONArray()
            var previousProcess = "not_recorded"
            val length = synchronized(lock) { if (closed) return; file.length() }
            scan(file, length, traceId, VERSION, issues) { previousProcess = it.optString("processInstanceId", "not_recorded") }
            if (issues.length() == 0 || unavailable(issues)) return
            val hash = digest(file)
            val data = JSONObject().put("previousProcessInstanceId", previousProcess)
                .put("recoveredFrom", JSONObject().put("segmentId", file.nameWithoutExtension).put("sha256", hash))
                .put("reason", "segment_damaged").put("externalEffects", "not_observed").put("issues", issues)
            // A readable segment can expose more facts after a retry. Keep each observation under
            // its own identity so a later, fuller recovery does not look like an identity conflict.
            val id = recoveryEventId(traceId, "segment:${file.name}:$hash", data)
            synchronized(lock) {
                if (closed) return
                if (file.length() == length) {
                    markIncomplete(traceId)
                    observeRecovery(traceId, id, data)
                    return
                }
            }
        }
    }
    private fun segment(traceId: String): File {
        val existing = segments[traceId]
        if (existing != null && (!existing.exists() || existing.length() == 0L || lastByte(existing) == 10)) return existing
        if (existing != null) markIncomplete(traceId)
        val folder = File(storageDirectory, "traces/$traceId"); privateDirectory(folder)
        while (true) {
            val previous = folder.listFiles().orEmpty().filter { it.extension == "jsonl" }.sortedBy { it.name }.lastOrNull()
            if (previous != null && previous.length() > 0 && lastByte(previous) != 10) markIncomplete(traceId)
            val nextSegment = Math.addExact(previous?.name?.substringBefore('-')?.toLongOrNull() ?: 0L, 1L)
            // Trace, sequence and the full recorder UUID already identify the segment. Keeping the
            // recorder UUID also preserves ownership recovery for both historical and shorter names.
            val target = File(folder, "${nextSegment.toString().padStart(16, '0')}-$processId.jsonl")
            try { Files.createFile(target.toPath()) }
            catch (_: java.nio.file.FileAlreadyExistsException) { continue }
            predecessors[traceId] = previous?.nameWithoutExtension
            segments[traceId] = target
            segmentTouched[traceId] = System.currentTimeMillis()
            return target
        }
    }
    private fun traceFiles(traceId: String, version: Int): List<File> {
        if (version == LEGACY_VERSION) return listOf(File(directory, "traces/$traceId.jsonl")).filter(File::isFile)
        val listed = File(storageDirectory, "traces/$traceId").listFiles().orEmpty()
        ioStats.directoriesListed++
        ioStats.directoryEntries += listed.size
        ioStats.listedTraceIds += traceId
        return listed.filter { it.isFile && it.extension == "jsonl" }.sortedBy { it.name }
    }
    private fun findEvent(traceId: String, eventId: String): JSONObject? {
        var result: JSONObject? = null; val issues = JSONArray()
        for (file in traceFiles(traceId, VERSION)) scan(file, file.length(), traceId, VERSION, issues) { if (it.optString("eventId") == eventId) result = it }
        if (issues.length() > 0) markIncomplete(traceId)
        return result
    }
    private fun scan(file: File, length: Long, traceId: String, version: Int, issues: JSONArray, startOffset: Long = 0, accept: (JSONObject) -> Unit) {
        ioStats.segmentsScanned++
        ioStats.scannedTraceIds += traceId
        try { file.inputStream().buffered().use { input ->
            var skipped=0L
            while(skipped<startOffset) { val count=input.skip(startOffset-skipped);if(count<=0) break;skipped+=count }
            var position = skipped; var start = skipped; val line = ByteArrayOutputStream()
            while (position < length) {
                val next = input.read(); if (next < 0) break; position++
                if (next == 10) {
                    val bytes = line.toByteArray()
                    try {
                        val row = JSONObject(bytes.toString(Charsets.UTF_8))
                        require(row.getInt("schemaVersion") == version) { "Unsupported diagnostic event schema" }
                        require(row.getString("traceId") == traceId) { "Diagnostic trace identity mismatch" }
                        if (version == VERSION) {
                            val body = JSONObject(row.toString()).apply { remove("recordDigest") }
                            require(row.getString("recordDigest") == digest(canonical(body).toByteArray(Charsets.UTF_8))) { "Diagnostic event digest mismatch" }
                        }
                        requireId(row.getString("eventId")); accept(row)
                    } catch (error: Exception) { issues.put(issue("event_invalid", file, start, position - start, error.message.orEmpty()).put("sha256", digest(bytes))) }
                    line.reset(); start = position
                } else line.write(next)
            }
            if (line.size() > 0) issues.put(issue("segment_tail_incomplete", file, start, position - start, "Event has no terminating newline").put("sha256", digest(line.toByteArray())))
        } } catch (error: Exception) { issues.put(issue("segment_unavailable", file, 0, length, error.message.orEmpty())) }
    }
    private fun issue(code: String, file: File, offset: Long, bytes: Long, detail: String) = JSONObject()
        .put("code", code).put("segment", file.name).put("offset", offset).put("bytes", bytes).put("detail", redactor.text(detail))
    private fun markIncomplete(traceId: String) { if (incomplete.add(traceId)) saveHealth() }
    private fun space() {
        availableBytes = try { freeSpace() } catch (_: Exception) { -1L }
        if (availableBytes in 0 until lowSpaceBytes) warn("low_space", null, "诊断日志所在磁盘空间不足，请迁移日志；现有记录不会自动删除。")
        else if (availableBytes >= lowSpaceBytes && warnings.remove("low_space") != null) {
            recordHealthChange(JSONObject().put("code", "low_space_resolved").put("availableBytes", availableBytes).put("atUtc", now()))
            saveHealth()
        }
    }
    private fun failed(traceId: String?, code: String, error: Throwable) {
        traceId?.let { incomplete += it }
        warn(code, traceId, "诊断日志未能完整保存，请检查存储。" + error.javaClass.simpleName + ": " + redactor.text(error.message.orEmpty()))
    }
    private fun warn(code: String, traceId: String?, message: String) {
        val previous = warnings[code]
        if (previous != null && previous.optString("traceId") == traceId.orEmpty() && previous.optString("message") == message) return
        val row = JSONObject().put("code", code).put("message", message).put("directory", storageDirectory.absolutePath)
            .put("availableBytes", availableBytes).put("atUtc", now()).put("traceId", traceId ?: JSONObject.NULL)
        warnings[code] = row; recordHealthChange(row); saveHealth(); System.err.println("Diagnostic log warning: " + row)
        if (!notifying) { notifying = true; try { warning(JSONObject(row.toString())) } catch (_: Exception) {} finally { notifying = false } }
    }
    private fun saveHealth() {
        if (!initialized) return
        try { atomic(File(storageDirectory, "health.json"), JSONObject().put("schemaVersion", VERSION).put("incompleteTraces", JSONArray(incomplete.toList()))
            .put("warnings", JSONArray(warnings.values.toList())).toString().toByteArray()) } catch (_: Exception) {}
    }
    private fun recordHealthChange(row: JSONObject) {
        if (!initialized) return
        try {
            val path = File(storageDirectory, "health-events.jsonl")
            FileChannel.open(path.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { channel ->
                privateFile(path)
                channel.lock().use {
                    val bytes = ByteBuffer.wrap((row.toString() + "\n").toByteArray(Charsets.UTF_8))
                    while (bytes.hasRemaining()) channel.write(bytes)
                    channel.force(true)
                }
            }
        } catch (_: Exception) { }
    }
    /** Where a reference's bytes are stored. */
    internal fun evidenceLocation(reference: JSONObject): File = evidenceFile(reference.getString("sha256"),
        reference.getInt("schemaVersion"), reference.optString("trace").takeIf(String::isNotEmpty))
    /** A reference that names its trace is in that trace's folder; older references use the shared folder. */
    private fun evidenceFile(hash: String, version: Int, traceId: String? = null): File {
        requireHash(hash); requireVersion(version)
        if (version == VERSION && traceId != null) {
            requireId(traceId)
            return File(storageDirectory, "traces/$traceId/evidence/${hash.take(2)}/$hash")
        }
        return File(if (version == VERSION) storageDirectory else directory, "evidence/${hash.take(2)}/$hash")
    }
    private fun now() = Instant.ofEpochMilli(clock()).toString()
    private fun ensureInitialized() { if (!initialized || closed) throw IOException("Diagnostic store is unavailable") }
    private fun atomic(target: File, bytes: ByteArray) {
        privateDirectory(target.parentFile)
        val temp = Files.createTempFile(target.parentFile.toPath(), ".diagnostic-", ".tmp").toFile()
        try {
            privateFile(temp); RandomAccessFile(temp, "rw").use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); privateFile(target)
        } finally { temp.delete() }
    }
    companion object {
        const val VERSION = 2
        /** A trace untouched for this long is no longer being appended to by this process. */
        private const val ACTIVE_TRACE_MILLIS = 15L * 60L * 1000L
        const val LEGACY_VERSION = 1
        private val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}")
        const val STARTUP_PREFIX = "startup-"
        /** Link relation from a startup observation to the earlier trace it describes. */
        const val OBSERVES = "observes"
        private fun observes(row: JSONObject, traceId: String): Boolean {
            val links = row.optJSONArray("links") ?: return false
            return row.optString("traceId") != traceId && (0 until links.length()).any {
                links.optJSONObject(it)?.let { link -> link.optString("relation") == OBSERVES && link.optString("traceId") == traceId } == true
            }
        }
        private val INDEX_FIELDS=setOf("conversationId","originMessageId","submissionId","captureId","ticket","executionCallId","requestId","transportRequestId","deliveryId")
        private val locks = ConcurrentHashMap<String, Any>()
        private var shutdownRegistered = false
        private val DISCARD = object : OutputStream() { override fun write(value: Int) {}; override fun write(bytes: ByteArray, offset: Int, length: Int) {} }
        @Volatile var current: DiagnosticLog? = null
            private set
        fun configure(directory: File, build: String = "", warning: (JSONObject) -> Unit = {}): DiagnosticLog =
            configure(directory, build, null, warning)

        @Synchronized fun configure(directory: File, build: String, recoveryExecutor: Executor?, warning: (JSONObject) -> Unit): DiagnosticLog {
            if (!shutdownRegistered) {
                Runtime.getRuntime().addShutdownHook(Thread({ current?.close() }, "diagnostic-recorder-close"))
                shutdownRegistered = true
            }
            return DiagnosticLog(directory, build, { directory.usableSpace }, warning, 256L * 1024 * 1024,
                System::currentTimeMillis, recoveryExecutor).also { current = it }
        }
        private fun requireId(value: String) { require(value.matches(ID)) { "Invalid diagnostic identity" } }
        private fun requireHash(value: String) { require(value.matches(Regex("[a-f0-9]{64}"))) { "Invalid diagnostic evidence identity" } }
        private fun requireVersion(value: Int) { require(value == VERSION || value == LEGACY_VERSION) { "Unsupported diagnostic schema" } }
        private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun digest(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val bytes = ByteArray(65536); while (true) { val size = input.read(bytes); if (size < 0) break; hash.update(bytes, 0, size) } }
            return hex(hash.digest())
        }
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        private fun lastByte(file: File) = RandomAccessFile(file, "r").use { it.seek(it.length() - 1); it.read() }
        private fun isEvidence(value: JSONObject) = value.has("schemaVersion") && value.has("sha256") && value.has("bytes") && value.has("mimeType") && value.has("complete")
        private fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            is Number -> JSONObject.numberToString(value)
            else -> value.toString()
        }
        fun samePreparedFacts(first: JSONObject, second: JSONObject): Boolean = eventFingerprint(first) == eventFingerprint(second)
        /** A transaction receipt binds subject and occurrence, independently of later storage availability. */
        fun sameCommittedFacts(first: JSONObject, second: JSONObject): Boolean {
            fun binding(row: JSONObject): String = canonical(JSONObject().apply {
                for (key in listOf("schemaVersion", "contractVersion", "eventId", "eventType", "traceId", "spanId",
                    "parentSpanId", "links", "component", "businessRefs", "outcome", "atUtc"))
                    put(key, row.opt(key) ?: JSONObject.NULL)
                val reference = row.optJSONObject("dataRef") ?: JSONObject()
                put("dataIdentity", JSONObject().apply {
                    for (key in listOf("schemaVersion", "sha256", "bytes", "mimeType", "name")) put(key, reference.opt(key) ?: JSONObject.NULL)
                })
            })
            return binding(first) == binding(second)
        }
        private fun eventFingerprint(row: JSONObject): String = digest(canonical(JSONObject().apply {
            for (key in listOf("schemaVersion", "contractVersion", "eventType", "traceId", "spanId", "parentSpanId", "links", "component", "businessRefs", "outcome", "dataRef"))
                put(key, row.opt(key) ?: JSONObject.NULL)
        }).toByteArray(Charsets.UTF_8))
        private fun privateDirectory(file: File) {
            Files.createDirectories(file.toPath())
            try { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwx------")) } catch (_: UnsupportedOperationException) {}
        }
        private fun privateFile(file: File) {
            try { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) } catch (_: UnsupportedOperationException) {}
        }
    }
}

class DiagnosticContext internal constructor(
    private val log: DiagnosticLog, val traceId: String, val spanId: String, val parentSpanId: String?,
    val component: String, val businessRefs: JSONObject, val links: JSONArray
) {
    fun child(component: String, refs: JSONObject = JSONObject()): DiagnosticContext {
        val combined = JSONObject(businessRefs.toString()); refs.keys().forEach { combined.put(it, refs.get(it)) }
        return log.context(traceId, component, combined, spanId, links)
    }
    fun withLinks(links: JSONArray): DiagnosticContext = log.context(traceId, component, businessRefs, parentSpanId, links, spanId)
    fun relatedTrace(traceId: String = UUID.randomUUID().toString(), component: String,
                     refs: JSONObject = JSONObject(), relation: String = "related"): DiagnosticContext {
        require(relation.isNotBlank())
        val combined=JSONObject(businessRefs.toString())
        refs.keys().forEach { combined.put(it,refs.get(it)) }
        val related=JSONArray(links.toString()).put(JSONObject().put("relation",relation)
            .put("traceId",this.traceId).put("spanId",spanId))
        return log.context(traceId,component,combined,parentSpanId=null,links=related)
    }
    fun registerSecrets(vararg values: String) { values.forEach(log::registerSecret) }
    fun event(type: String, data: JSONObject = JSONObject(), outcome: String = "", eventId: String? = null, occurredAtUtc: String? = null): JSONObject? =
        log.emit(this, type, data, outcome, eventId, occurredAtUtc)
    fun prepare(type: String, data: JSONObject = JSONObject(), outcome: String = "", eventId: String = UUID.randomUUID().toString(), occurredAtUtc: String? = null): JSONObject =
        log.prepare(this, type, data, outcome, eventId, occurredAtUtc)
    fun text(value: String, mimeType: String = "text/plain", name: String = ""): JSONObject = log.text(traceId, value, mimeType, name)
    fun json(value: Any, name: String = ""): JSONObject = log.json(traceId, value, name)
    fun blob(bytes: ByteArray, mimeType: String, name: String = ""): JSONObject = log.blob(traceId, bytes, mimeType, name)
    fun openTextCapture(name: String, mimeType: String = "text/plain"): DiagnosticTextCapture = DiagnosticTextCapture(log, this, name, mimeType)
    fun failure(type: String, error: Throwable, data: JSONObject = JSONObject(), outcome: String = if (error is CancellationException) "cancelled" else "failed"): JSONObject? {
        val causes = JSONArray(); val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var next: Throwable? = error
        while (next != null && seen.add(next)) {
            causes.put(JSONObject().put("type", next.javaClass.name).put("message", next.message ?: JSONObject.NULL).put("stack", JSONArray(next.stackTrace.map(StackTraceElement::toString))))
            next = next.cause
        }
        return event(type, JSONObject(data.toString()).put("exception", causes), outcome)
    }
}
