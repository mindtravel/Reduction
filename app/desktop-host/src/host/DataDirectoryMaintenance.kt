package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private data class MaintenanceCounter(var count: Int = 0, var bytes: Long = 0)

private data class MaintenanceWorkItem(val name: String, val eligible: Boolean, val reason: String)

private data class MaintenanceWorkPlan(val items: List<MaintenanceWorkItem>, val outside: Int)

private data class MaintenanceTicket(
    val id: String,
    val directory: Path?,
    val endedAt: Long?,
    val delivered: Boolean,
    val reason: String,
)

private data class MaintenanceTrace(
    val traceId: String,
    val directory: Path,
    val reportDirectory: Path?,
    val bytes: Long,
    val newest: Long,
    val hashes: Set<String>,
    val active: Boolean,
)

/**
 * Automatic data-directory cleanup. The manifest in [DataDirectoryManifest] is the only list of
 * paths this class may touch. The first completed run only moves eligible entries to `retired/`;
 * later runs delete retired date folders older than the configured retention. Every run appends
 * one receipt with class, count and bytes only.
 */
class DataDirectoryMaintenance(
    private val data: File,
    private val policy: DataDirectoryMaintenancePolicy = DataDirectoryManifest.defaults,
    private val clock: () -> Long = System::currentTimeMillis,
    private val activePaths: () -> Set<Path> = { emptySet() },
    private val activeTraceIds: () -> Set<String> = { emptySet() },
    private val onMoved: (String) -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val dayMillis = 24L * 60L * 60L * 1000L
    private val stateRelative = ".data-maintenance"
    private val stateFile = "state.json"
    private val receiptFile = "receipts.jsonl"

    override fun close() {
        closed.set(true)
    }

    /** Sizes and last cleanup time for Settings. Never throws for a missing or unreadable directory. */
    fun usage(): JSONObject {
        val usage = JSONObject()
        for (group in DataUsageGroup.entries) usage.put(group.name.lowercase(), 0L)
        val root = runCatching { data.toPath().toRealPath() }.getOrNull()
        if (root != null && Files.isDirectory(root, NOFOLLOW_LINKS)) {
            runCatching {
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                        if (attributes.isRegularFile && !attributes.isSymbolicLink) {
                            val relative = root.relativize(file).joinToString("/") { it.toString() }
                            val group = DataDirectoryManifest.usageGroup(relative)
                            if (group != null) usage.put(group.name.lowercase(), usage.optLong(group.name.lowercase(), 0L) + attributes.size())
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
                })
            }
        }
        val state = readState(root) ?: JSONObject()
        return JSONObject()
            .put("usage", usage)
            .put("lastCleanupAt", if (state.has("lastCleanupAt")) state.optLong("lastCleanupAt") else 0L)
            .put("retainedWork", JSONArray(retainedWork(root).map { JSONObject().put("name", it.first).put("reason", it.second) }))
    }

    @Synchronized
    fun cleanup(): JSONObject {
        val now = clock()
        val root = data.toPath().toRealPath()
        val stateDirectory = ensureDirectory(root, stateRelative)
        val currentState = readState(root)
        val firstRun = currentState == null
        val actions = linkedMapOf<String, LinkedHashMap<String, MaintenanceCounter>>()
        val skipped = linkedMapOf<String, MaintenanceCounter>()
        val retainedWork = ArrayList<Pair<String, String>>()

        fun action(category: String, name: String, bytes: Long) {
            val bucket = actions.getOrPut(category) { linkedMapOf() }
            val counter = bucket.getOrPut(name) { MaintenanceCounter() }
            counter.count++
            counter.bytes += bytes
        }

        fun skip(category: String, reason: String, count: Int = 1) {
            val key = category + ":" + reason
            val counter = skipped.getOrPut(key) { MaintenanceCounter() }
            counter.count += count
        }

        fun retire(candidate: Path, category: String, checkLocks: Boolean = true): Boolean {
            if (closed.get()) return false
            val verified = safeExisting(root, candidate)
            if (verified == null) {
                skip(category, "outside_or_symlink")
                return false
            }
            if (!Files.exists(verified, NOFOLLOW_LINKS)) return false
            if (inUse(root, verified, checkLocks)) {
                skip(category, "in_use")
                return false
            }
            val bytes = sizeOf(verified)
            val destination = retiredDestination(root, category, verified.fileName.toString(), now)
            if (destination == null) {
                skip(category, "retired_unavailable")
                return false
            }
            if (!move(verified, destination)) {
                skip(category, "move_failed")
                return false
            }
            action(category, "moved", bytes)
            onMoved(category)
            return true
        }

        fun retireRelative(relative: String, category: String, checkLocks: Boolean = true): Boolean {
            val candidate = safeCandidate(root, relative) ?: run {
                skip(category, "outside_or_symlink")
                return false
            }
            if (!Files.exists(candidate, NOFOLLOW_LINKS)) return false
            return retire(candidate, category, checkLocks)
        }

        if (!closed.get() && stateDirectory == null) return cleanupResult(now, firstRun, actions, skipped, retainedWork)

        // Old versions' files: verified not read by current production paths; move, never delete here.
        for (entry in DataDirectoryManifest.entries.filter { it.policy == DataDirectoryPolicy.LEGACY }) {
            for (relative in entry.paths) {
                if (closed.get()) break
                retireRelative(relative, "legacy")
            }
        }

        // Migration backups: keep the newest N per class and everything younger than the minimum age.
        if (!closed.get()) {
            val backups = root.toFile().listFiles().orEmpty()
                .filter { it.name.contains(".before-") }
                .mapNotNull { file ->
                    val path = file.toPath()
                    val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
                        ?: return@mapNotNull null
                    if (attributes.isSymbolicLink) {
                        skip("migration-backup", "outside_or_symlink")
                        return@mapNotNull null
                    }
                    Triple(path, attributes.lastModifiedTime().toMillis(), path.fileName.toString())
                }
            for ((_, group) in backups.groupBy { it.third.substringBefore(".before-") }) {
                val ordered = group.sortedByDescending { it.second }
                for ((index, item) in ordered.withIndex()) {
                    if (closed.get()) break
                    val fresh = now - item.second < policy.migrationMinDays.toLong() * dayMillis
                    if (index < policy.migrationKeepCount || fresh) continue
                    retire(item.first, "migration-backup")
                }
            }
        }

        if (!closed.get()) {
            cleanupDiagnostics(root, now, ::action, ::skip, ::retire)
            if (closed.get()) return cleanupResult(now, firstRun, actions, skipped, retainedWork)
        }

        if (!closed.get()) {
            val plan = workPlan(root, now)
            retainedWork += plan.items.filter { !it.eligible }.map { it.name to it.reason }
            if (plan.outside > 0) skip("task-work", "outside", plan.outside)
            val workRoot = safeCandidate(root, "native-runtime/superagent-beta/work")
            if (workRoot != null) {
                for (item in plan.items) {
                    if (closed.get()) break
                    if (!item.eligible) continue
                    val candidate = workRoot.resolve(item.name)
                    if (!retire(candidate, "task-work")) {
                        // If retirement was refused, keep the reason visible in the retained list.
                        if (!retainedWork.any { it.first == item.name }) retainedWork += item.name to "retained"
                    }
                }
            }
        }

        // Purge old retired date folders only after the first completed run.
        if (!closed.get() && !firstRun) {
            val retiredRoot = safeCandidate(root, "retired")
            if (retiredRoot != null && Files.isDirectory(retiredRoot, NOFOLLOW_LINKS) && !Files.isSymbolicLink(retiredRoot)) {
                val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
                val cutoff = today.minusDays(policy.retiredPurgeDays.toLong())
                val batchDirectories = runCatching { Files.newDirectoryStream(retiredRoot).use { it.toList() } }.getOrDefault(emptyList())
                    .sortedBy { it.fileName.toString() }
                for (batch in batchDirectories) {
                    if (closed.get()) break
                    if (!Files.isDirectory(batch, NOFOLLOW_LINKS) || Files.isSymbolicLink(batch)) continue
                    val date = try { LocalDate.parse(batch.fileName.toString()) } catch (_: DateTimeParseException) { continue }
                    if (!date.isBefore(cutoff)) continue
                    if (inUse(root, batch, true)) {
                        skip("retired", "in_use")
                        continue
                    }
                    val bytes = sizeOf(batch)
                    val deleted = runCatching { deleteTree(batch) }.isSuccess
                    if (deleted) action("retired", "deleted", bytes) else skip("retired", "delete_failed")
                }
            }
        }

        if (closed.get()) return cleanupResult(now, firstRun, actions, skipped, retainedWork)
        val receiptId = UUID.randomUUID().toString()
        val receipt = JSONObject()
            .put("schema", 1)
            .put("id", receiptId)
            .put("at", now)
            .put("firstRun", firstRun)
            .put("actions", actionsArray(actions))
            .put("skipped", skippedArray(skipped))
        appendReceipt(root, receipt)
        writeState(root, JSONObject().put("schema", 1).put("initialized", true).put("lastCleanupAt", now).put("lastReceipt", receiptId))
        return cleanupResult(now, firstRun, actions, skipped, retainedWork).put("receipt", receipt)
    }

    private fun cleanupDiagnostics(
        root: Path,
        now: Long,
        action: (String, String, Long) -> Unit,
        skip: (String, String, Int) -> Unit,
        retire: (Path, String, Boolean) -> Boolean,
    ) {
        val v2 = safeCandidate(root, "diagnostics/v2") ?: return
        if (!Files.isDirectory(v2, NOFOLLOW_LINKS) || Files.isSymbolicLink(v2)) return
        val tracesRoot = safeCandidate(root, "diagnostics/v2/traces") ?: return
        if (!Files.isDirectory(tracesRoot, NOFOLLOW_LINKS) || Files.isSymbolicLink(tracesRoot)) return
        val reportsRoot = safeCandidate(root, "diagnostics/v2/reports")
        val evidenceRoot = safeCandidate(root, "diagnostics/v2/evidence")
        val activeIds = activeTraceIds()
        val active = activePaths().map { it.toAbsolutePath().normalize() }.toSet()
        val traceDirectories = runCatching { Files.newDirectoryStream(tracesRoot).use { it.toList() } }.getOrDefault(emptyList())
            .filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
        if (traceDirectories.isEmpty()) return
        val traces = ArrayList<MaintenanceTrace>()
        for (directory in traceDirectories) {
            val traceId = directory.fileName.toString()
            val reportDirectory = reportsRoot?.resolve(traceId)?.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
            val hashes = LinkedHashSet<String>()
            collectEvidenceHashes(directory, hashes)
            if (reportDirectory != null) collectEvidenceHashes(reportDirectory, hashes)
            val bytes = sizeOf(directory) + (reportDirectory?.let(::sizeOf) ?: 0L)
            val newest = newestModified(directory, reportDirectory)
            val isActive = traceId in activeIds || active.any { directory == it || directory.startsWith(it) || it.startsWith(directory) }
            traces += MaintenanceTrace(traceId, directory, reportDirectory, bytes, newest, hashes, isActive)
        }
        val activeCount = traces.count { it.active }
        if (activeCount > 0) skip("diagnostics-trace", "active", activeCount)
        val maxAgeCutoff = now - policy.diagnosticsMaxDays.toLong() * dayMillis
        val selected = LinkedHashSet<String>()
        val countByHash = HashMap<String, Int>()
        for (trace in traces) for (hash in trace.hashes) countByHash[hash] = (countByHash[hash] ?: 0) + 1
        var total = traces.sumOf { it.bytes } + (evidenceRoot?.let(::sizeOf) ?: 0L)
        val eligible = traces.filter { !it.active }.sortedBy { it.newest }
        fun select(trace: MaintenanceTrace) {
            if (!selected.add(trace.traceId)) return
            total -= trace.bytes
            for (hash in trace.hashes) {
                val remaining = (countByHash[hash] ?: 0) - 1
                countByHash[hash] = remaining
                if (remaining == 0 && evidenceRoot != null) {
                    val evidence = evidenceRoot.resolve(hash.take(2)).resolve(hash)
                    if (Files.isRegularFile(evidence, NOFOLLOW_LINKS) && !Files.isSymbolicLink(evidence) &&
                        runCatching { Files.getLastModifiedTime(evidence, NOFOLLOW_LINKS).toMillis() }.getOrDefault(now) < now - 60_000L) {
                        total -= sizeOf(evidence)
                    }
                }
            }
        }
        for (trace in eligible) if (trace.newest < maxAgeCutoff) select(trace)
        for (trace in eligible) {
            if (total <= policy.diagnosticsMaxBytes) break
            if (trace.traceId !in selected) select(trace)
        }
        val allSelected = eligible.filter { it.traceId in selected }
        for (trace in allSelected) {
            if (closed.get()) return
            val traceDirectory = trace.directory
            if (Files.exists(traceDirectory, NOFOLLOW_LINKS)) retire(traceDirectory, "diagnostics-trace", false)
            trace.reportDirectory?.let { report ->
                if (!closed.get() && Files.exists(report, NOFOLLOW_LINKS)) retire(report, "diagnostics-report", false)
            }
        }
        // Retire evidence only when it belonged to a selected trace, is no longer referenced by any
        // surviving trace, and is not freshly written.
        val referencedBySurviving = HashSet<String>()
        for (trace in traces) {
            if (trace.traceId in selected) continue
            referencedBySurviving += trace.hashes
        }
        val selectedHashes = allSelected.flatMap { it.hashes }.toSet()
        if (evidenceRoot != null && Files.isDirectory(evidenceRoot, NOFOLLOW_LINKS) && !Files.isSymbolicLink(evidenceRoot)) {
            for (hash in selectedHashes) {
                if (closed.get()) break
                if (hash in referencedBySurviving) continue
                val evidence = evidenceRoot.resolve(hash.take(2)).resolve(hash)
                if (!Files.isRegularFile(evidence, NOFOLLOW_LINKS) || Files.isSymbolicLink(evidence)) continue
                val modified = runCatching { Files.getLastModifiedTime(evidence, NOFOLLOW_LINKS).toMillis() }.getOrNull() ?: now
                if (modified >= now - 60_000L) continue
                retire(evidence, "diagnostics-evidence", false)
            }
        }
    }

    private fun workPlan(root: Path, now: Long): MaintenanceWorkPlan {
        val workRoot = safeCandidate(root, "native-runtime/superagent-beta/work")
        val tickets = readTickets(root)
        val outside = tickets.count { record ->
            val directory = record.directory ?: return@count false
            workRoot == null || !directory.startsWith(workRoot)
        }
        if (workRoot == null || !Files.isDirectory(workRoot, NOFOLLOW_LINKS) || Files.isSymbolicLink(workRoot)) {
            return MaintenanceWorkPlan(emptyList(), outside)
        }
        val directories = runCatching { Files.newDirectoryStream(workRoot).use { it.toList() } }.getOrDefault(emptyList())
            .filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
            .sortedBy { it.fileName.toString() }
        if (directories.isEmpty()) return MaintenanceWorkPlan(emptyList(), outside)
        val liveCards = readLiveCardIds(root)
        val byDirectory = tickets.filter { it.directory != null }.groupBy { it.directory!!.toAbsolutePath().normalize() }
        val cutoff = now - policy.taskWorkDays.toLong() * dayMillis
        val items = directories.map { directory ->
            val name = directory.fileName.toString()
            val records = byDirectory[directory.toAbsolutePath().normalize()]
            if (records.isNullOrEmpty()) return@map MaintenanceWorkItem(name, false, "unknown")
            if (records.any { it.endedAt == null && it.reason == "active" }) return@map MaintenanceWorkItem(name, false, "active")
            if (records.any { !it.delivered }) {
                val reason = records.first { !it.delivered }.reason
                return@map MaintenanceWorkItem(name, false, reason)
            }
            if (records.any { it.endedAt == null || (it.endedAt ?: 0L) > cutoff }) return@map MaintenanceWorkItem(name, false, "recent")
            val cards = records.flatMap { it.cards }.toSet()
            if (cards.isEmpty() || cards.any { it !in liveCards }) return@map MaintenanceWorkItem(name, false, "card_missing")
            MaintenanceWorkItem(name, true, "")
        }
        return MaintenanceWorkPlan(items, outside)
    }

    private fun retainedWork(root: Path?): List<Pair<String, String>> {
        if (root == null || !Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
        return runCatching { workPlan(root, clock()).items.filter { !it.eligible }.map { it.name to it.reason } }.getOrDefault(emptyList())
    }

    private data class TicketRecord(
        val id: String,
        val directory: Path?,
        val endedAt: Long?,
        val delivered: Boolean,
        val reason: String,
        val cards: List<String>,
    )

    private fun readTickets(root: Path): List<TicketRecord> {
        val database = root.resolve("native-runtime/superagent-beta/orchestrator.sqlite3")
        if (!Files.isRegularFile(database, NOFOLLOW_LINKS)) return emptyList()
        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro").use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=2000") }
                val tables = HashSet<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
                        while (rows.next()) tables += rows.getString(1)
                    }
                }
                val deliverables = mutableMapOf<String, JSONArray>()
                if ("kv" in tables) {
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT key,value FROM kv WHERE key LIKE 'report-deliverables:%'").use { rows ->
                            while (rows.next()) {
                                val array = runCatching { JSONArray(rows.getString(2)) }.getOrNull()
                                if (array != null) deliverables[rows.getString(1)] = array
                            }
                        }
                    }
                }
                val records = ArrayList<TicketRecord>()
                if ("ticket" !in tables) return@use records
                val ticketRows = ArrayList<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT value FROM ticket").use { rows ->
                        while (rows.next()) ticketRows += rows.getString(1)
                    }
                }
                for (raw in ticketRows) {
                    val ticket = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    val id = ticket.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val execution = ticket.optJSONObject("execution")
                    val rawDirectory = execution?.optString("directory")?.takeIf { it.isNotBlank() }
                    val directory = rawDirectory?.let { value ->
                        val file = File(value)
                        (if (file.isAbsolute) file.toPath() else root.resolve(value)).toAbsolutePath().normalize()
                    }
                    val ended = ticket.optJSONObject("ended")
                    val endedAt = ended?.optString("at")?.takeIf { it.isNotBlank() }?.let { at ->
                        runCatching { Instant.parse(at).toEpochMilli() }.getOrNull()
                    }
                    if (ended == null) {
                        records += TicketRecord(id, directory, null, false, "active", emptyList())
                        continue
                    }
                    val report = latestReadyReport(ticket)
                    if (report == null) {
                        records += TicketRecord(id, directory, endedAt, false, "undelivered", emptyList())
                        continue
                    }
                    val reportAt = report.optString("at")
                    val items = deliverables["report-deliverables:$id:$reportAt"]
                    if (items == null) {
                        records += TicketRecord(id, directory, endedAt, false, "undelivered", emptyList())
                        continue
                    }
                    val cards = ArrayList<String>()
                    var attachment = false
                    var malformed = false
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index)
                        if (item == null) {
                            malformed = true
                            continue
                        }
                        when (item.optString("kind")) {
                            "card" -> {
                                val cardId = item.optString("cardId")
                                if (cardId.isBlank()) malformed = true else cards += cardId
                            }
                            "attachment" -> attachment = true
                        }
                    }
                    if (endedAt == null) {
                        records += TicketRecord(id, directory, null, false, "invalid_end", emptyList())
                        continue
                    }
                    val reason = when {
                        malformed || cards.isEmpty() -> "undelivered"
                        attachment -> "has_attachment"
                        else -> ""
                    }
                    records += TicketRecord(id, directory, endedAt, reason.isEmpty(), reason, cards)
                }
                records
            }
        }.getOrDefault(emptyList())
    }

    private fun latestReadyReport(ticket: JSONObject): JSONObject? {
        val assignments = ticket.optJSONArray("assignments") ?: return null
        for (index in assignments.length() - 1 downTo 0) {
            val report = assignments.optJSONObject(index)?.optJSONObject("report") ?: continue
            if (report.optString("state") == "ready") return report
        }
        return null
    }

    private fun readLiveCardIds(root: Path): Set<String> {
        val database = root.resolve("personal.sqlite3")
        if (!Files.isRegularFile(database, NOFOLLOW_LINKS) || Files.size(database) == 0L) return emptySet()
        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro").use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=2000") }
                val ids = HashSet<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT id FROM records WHERE kind='card' AND deleted=0").use { rows ->
                        while (rows.next()) ids += rows.getString(1)
                    }
                }
                ids
            }
        }.getOrDefault(emptySet())
    }

    private fun collectEvidenceHashes(directory: Path, hashes: MutableSet<String>) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) return
        runCatching {
            Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (!attributes.isRegularFile || attributes.isSymbolicLink) return FileVisitResult.CONTINUE
                    val name = file.fileName.toString()
                    if (name.endsWith(".jsonl")) {
                        runCatching {
                            file.toFile().useLines { lines ->
                                lines.forEach { line ->
                                    val parsed = runCatching { JSONObject(line) }.getOrNull()
                                    if (parsed != null) collectHashes(parsed, hashes)
                                }
                            }
                        }
                    } else if (name.endsWith(".json")) {
                        val parsed = runCatching { JSONTokener(Files.readString(file, Charsets.UTF_8)).nextValue() }.getOrNull()
                        collectHashes(parsed, hashes)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
    }

    private fun collectHashes(value: Any?, hashes: MutableSet<String>) {
        when (value) {
            is JSONObject -> for (key in value.keys()) {
                val child = value.opt(key)
                if (key == "sha256" && child is String && child.length == 64) hashes += child else collectHashes(child, hashes)
            }
            is JSONArray -> for (index in 0 until value.length()) collectHashes(value.opt(index), hashes)
        }
    }

    private fun newestModified(directory: Path, report: Path?): Long {
        var newest = 0L
        var sawFile = false
        for (root in listOfNotNull(directory, report)) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) continue
            runCatching {
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                        if (!attributes.isSymbolicLink) {
                            sawFile = true
                            newest = maxOf(newest, attributes.lastModifiedTime().toMillis())
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
                })
            }
        }
        if (sawFile) return newest
        return runCatching { Files.getLastModifiedTime(directory, NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L)
    }

    private fun cleanupResult(
        now: Long,
        firstRun: Boolean,
        actions: Map<String, Map<String, MaintenanceCounter>>,
        skipped: Map<String, MaintenanceCounter>,
        retainedWork: List<Pair<String, String>>,
    ) = JSONObject()
        .put("status", "done")
        .put("at", now)
        .put("firstRun", firstRun)
        .put("actions", actionsArray(actions))
        .put("skipped", skippedArray(skipped))
        .put("retainedWork", JSONArray(retainedWork.map { JSONObject().put("name", it.first).put("reason", it.second) }))

    private fun actionsArray(actions: Map<String, Map<String, MaintenanceCounter>>): JSONArray {
        val result = JSONArray()
        for ((category, bucket) in actions) for ((name, counter) in bucket) {
            result.put(JSONObject().put("class", category).put("action", name).put("count", counter.count).put("bytes", counter.bytes))
        }
        return result
    }

    private fun skippedArray(skipped: Map<String, MaintenanceCounter>): JSONArray {
        val result = JSONArray()
        for ((key, counter) in skipped) {
            val category = key.substringBefore(':')
            val reason = key.substringAfter(':')
            result.put(JSONObject().put("class", category).put("reason", reason).put("count", counter.count))
        }
        return result
    }

    private fun readState(root: Path?): JSONObject? {
        if (root == null) return null
        val file = safeCandidate(root, "$stateRelative/$stateFile") ?: return null
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val state = runCatching { JSONObject(Files.readString(file, Charsets.UTF_8)) }.getOrNull() ?: return null
        return if (state.optBoolean("initialized")) state else null
    }

    private fun writeState(root: Path, state: JSONObject) {
        val directory = ensureDirectory(root, stateRelative) ?: return
        val target = safeCandidate(root, "$stateRelative/$stateFile") ?: return
        val temporary = directory.resolve(".state-" + UUID.randomUUID() + ".tmp")
        try {
            Files.writeString(temporary, state.toString(), Charsets.UTF_8)
            runCatching { Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING) }
                .getOrElse { Files.move(temporary, target, REPLACE_EXISTING) }
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    private fun appendReceipt(root: Path, receipt: JSONObject) {
        ensureDirectory(root, stateRelative) ?: return
        val target = safeCandidate(root, "$stateRelative/$receiptFile") ?: return
        if (Files.isSymbolicLink(target)) return
        runCatching {
            FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { channel ->
                channel.lock().use {
                    val bytes = (receipt.toString() + "\n").toByteArray(Charsets.UTF_8)
                    val buffer = java.nio.ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
            }
        }
    }

    private fun safeCandidate(root: Path, relative: String): Path? {
        if (relative.isEmpty() || relative.contains('\u0000')) return null
        val candidate = runCatching { root.resolve(relative).normalize() }.getOrNull() ?: return null
        if (candidate == root || !candidate.startsWith(root)) return null
        var current = root
        for (part in root.relativize(candidate)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return null
        }
        return candidate
    }

    private fun safeExisting(root: Path, candidate: Path): Path? {
        val normalized = candidate.toAbsolutePath().normalize()
        if (normalized == root || !normalized.startsWith(root)) return null
        var current = root
        for (part in root.relativize(normalized)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return null
        }
        return normalized
    }

    private fun ensureDirectory(root: Path, relative: String): Path? {
        val target = safeCandidate(root, relative) ?: return null
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            return if (Files.isDirectory(target, NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) target else null
        }
        val parts = root.relativize(target)
        var current = root
        for (part in parts) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return null
            if (!Files.exists(current, NOFOLLOW_LINKS)) {
                runCatching { Files.createDirectory(current) }.onFailure { return null }
            }
            if (!Files.isDirectory(current, NOFOLLOW_LINKS)) return null
        }
        return if (Files.isDirectory(target, NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) target else null
    }

    private fun retiredDestination(root: Path, category: String, name: String, now: Long): Path? {
        val date = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault()).toString()
        val directory = ensureDirectory(root, "retired/$date/$category") ?: return null
        var candidate = directory.resolve(name)
        var suffix = 1
        while (Files.exists(candidate, NOFOLLOW_LINKS)) {
            candidate = directory.resolve("$name-$suffix")
            suffix++
        }
        return if (candidate.startsWith(directory) && !Files.isSymbolicLink(candidate)) candidate else null
    }

    private fun move(source: Path, destination: Path): Boolean {
        if (Files.isSymbolicLink(source)) return false
        return runCatching {
            try {
                Files.move(source, destination, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, destination)
            }
        }.isSuccess
    }

    private fun deleteTree(root: Path) {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, error: java.io.IOException?): FileVisitResult {
                if (error != null) throw error
                Files.deleteIfExists(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun sizeOf(path: Path): Long {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return 0L
        if (Files.isSymbolicLink(path)) return 0L
        var total = 0L
        val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
            ?: return 0L
        if (attributes.isRegularFile) return attributes.size()
        if (!attributes.isDirectory) return 0L
        runCatching {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (attributes.isRegularFile && !attributes.isSymbolicLink) total += attributes.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
        return total
    }

    private fun inUse(root: Path, candidate: Path, checkLocks: Boolean): Boolean {
        val active = activePaths().map { it.toAbsolutePath().normalize() }.toSet()
        if (active.any { it == candidate || candidate.startsWith(it) || it.startsWith(candidate) }) return true
        val attributes = runCatching { Files.readAttributes(candidate, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
            ?: return true
        if (!checkLocks) return false
        if (attributes.isRegularFile) return !canLock(candidate)
        if (!attributes.isDirectory) return false
        var locked = false
        runCatching {
            Files.walkFileTree(candidate, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (!attributes.isRegularFile || attributes.isSymbolicLink) return FileVisitResult.CONTINUE
                    if (!canLock(file)) {
                        locked = true
                        return FileVisitResult.TERMINATE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult {
                    locked = true
                    return FileVisitResult.TERMINATE
                }
            })
        }.onFailure { locked = true }
        return locked
    }

    private fun canLock(path: Path): Boolean {
        return try {
            FileChannel.open(path, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                val lock: FileLock? = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lock == null) false else {
                    runCatching { lock.release() }
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }
}
