package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONArray
import org.json.JSONObject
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

private data class MaintenanceWorkPlan(val items: List<MaintenanceWorkItem>, val outside: Int, val notes: List<String>)

private data class MaintenanceTicket(
    val id: String,
    val directory: Path?,
    val endedAt: Long?,
    val delivered: Boolean,
    val reason: String,
    val cards: List<String>,
)

private data class MaintenanceTrace(
    val traceId: String,
    val directory: Path,
    val reportDirectory: Path?,
    val newest: Long,
)

/**
 * Automatic data-directory cleanup. [DataDirectoryManifest] is the only list of paths this class
 * may touch; every rule reads its roots from that table. The first completed run only moves
 * eligible entries to `retired/<date>/` and writes a batch receipt there; later runs delete a
 * batch only after its own receipt says it is old enough and enough later runs have happened.
 * Every run appends one receipt with class, count and bytes only.
 */
class DataDirectoryMaintenance(
    private val data: File,
    private val policy: DataDirectoryMaintenancePolicy = DataDirectoryManifest.defaults,
    private val clock: () -> Long = System::currentTimeMillis,
    private val activePaths: () -> Set<Path> = { emptySet() },
    private val activeTraceIds: () -> Set<String> = { emptySet() },
    /**
     * True only after this launch opened the personal library through its one open path. The host
     * sets it there ([LibraryHealth]); cleanup never opens or inspects the library to decide.
     */
    private val libraryOpened: () -> Boolean,
    /**
     * The running desktop's data-directory lease ([DataDirectoryLock]). Cleanup never creates a
     * second holder; without a valid lease it runs nothing at all.
     */
    private val lease: DataDirectoryLock?,
    /**
     * Traces that belong to a task or conversation that has not ended, from the host's in-memory
     * state. Null means the host cannot say, and then no trace is cleaned.
     */
    private val unfinishedTraceIds: () -> Set<String>?,
    private val onMoved: (String) -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    /** The thread currently inside [cleanup], so [close] can wait for its short read connections. */
    @Volatile private var running: Thread? = null
    private val dayMillis = 24L * 60L * 60L * 1000L
    private val stateRelative = DataDirectoryManifest.directoryPath(DataDirectoryManifest.entry("maintenance-state"))
    private val retiredRelative = DataDirectoryManifest.directoryPath(DataDirectoryManifest.entry("retired"))
    private val stateFile = "state.json"
    private val receiptFile = "receipts.jsonl"
    private val batchFile = ".batch.json"
    private val usageCacheMillis = 30_000L
    @Volatile private var cachedUsage: JSONObject? = null
    @Volatile private var cachedUsageAt = 0L

    override fun close() {
        closed.set(true)
        // Exit stops the maintenance thread before the libraries close. Waiting for the run to
        // return means its read-only SQLite connections are closed too, so the later
        // wal_checkpoint(TRUNCATE) does not find a reader and leave -wal/-shm behind. The run
        // checks [closed] between items and its own busy timeout is shorter than this wait.
        val thread = running
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(3_000L) }
        }
    }

    /** Sizes and last cleanup time for Settings. Cached and budgeted so opening Settings never blocks. */
    fun usage(): JSONObject {
        val cached = cachedUsage
        if (cached != null && System.currentTimeMillis() - cachedUsageAt < usageCacheMillis) return cached
        val usage = JSONObject()
        for (group in DataUsageGroup.entries) usage.put(group.name.lowercase(), 0L)
        val root = runCatching { data.toPath().toRealPath() }.getOrNull()
        val deadline = System.nanoTime() + 500_000_000L
        if (root != null && !closed.get() && Files.isDirectory(root, NOFOLLOW_LINKS)) {
            runCatching {
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult =
                        if (closed.get() || System.nanoTime() > deadline) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

                    override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                        if (closed.get() || System.nanoTime() > deadline) return FileVisitResult.TERMINATE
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
        val result = JSONObject()
            .put("usage", usage)
            .put("lastCleanupAt", if (state.has("lastCleanupAt")) state.optLong("lastCleanupAt") else 0L)
            .put("retainedWork", JSONArray(retainedWork(root).map { JSONObject().put("name", it.first).put("reason", it.second) }))
        cachedUsage = result
        cachedUsageAt = System.currentTimeMillis()
        return result
    }

    @Synchronized
    fun cleanup(): JSONObject {
        val thread = Thread.currentThread()
        running = thread
        try {
            return runCleanup()
        } finally {
            if (running === thread) running = null
        }
    }

    private fun runCleanup(): JSONObject {
        val now = clock()
        if (closed.get()) return JSONObject().put("status", "closed").put("at", now)
        if (lease?.isValid() != true) return JSONObject().put("status", "no_lease").put("at", now)
        // No cleanup at all unless this launch opened the personal library through its own open
        // path (integrity, recovery and migration already ran there): moving old markers away would
        // weaken the empty-library guard.
        if (!libraryOpened()) return JSONObject().put("status", "library_unhealthy").put("at", now)
        val root = data.toPath().toRealPath()
        val stateDirectory = ensureDirectory(root, stateRelative)
        val currentState = readState(root)
        val firstRun = currentState == null
        val actions = linkedMapOf<String, LinkedHashMap<String, MaintenanceCounter>>()
        val skipped = linkedMapOf<String, MaintenanceCounter>()
        val retainedWork = ArrayList<Pair<String, String>>()
        val deadline = System.nanoTime() + policy.runBudgetMillis * 1_000_000L
        fun outOfTime() = closed.get() || System.nanoTime() > deadline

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

        fun retire(candidate: Path, category: String): Boolean {
            if (closed.get()) return false
            val verified = safeExisting(root, candidate)
            if (verified == null) {
                skip(category, "outside_or_symlink")
                return false
            }
            if (!Files.exists(verified, NOFOLLOW_LINKS)) return false
            if (inUse(root, verified)) {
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

        fun retireRelative(relative: String, category: String): Boolean {
            val candidate = safeCandidate(root, relative) ?: run {
                skip(category, "outside_or_symlink")
                return false
            }
            if (!Files.exists(candidate, NOFOLLOW_LINKS)) return false
            return retire(candidate, category)
        }

        if (stateDirectory == null) return cleanupResult(now, firstRun, actions, skipped, retainedWork)

        // Old versions' files: verified not read by current production paths; move, never delete here.
        for (entry in DataDirectoryManifest.entries.filter { it.policy == DataDirectoryPolicy.LEGACY }) {
            for (relative in entry.paths) {
                if (outOfTime()) break
                retireRelative(relative, "legacy")
            }
        }

        // Migration backups: exact name prefixes this program wrote, newest N per class kept and
        // everything younger than the minimum age kept. Any other root entry with `.before-` in
        // its name is not ours and stays unknown.
        if (!outOfTime()) {
            val prefixes = DataDirectoryManifest.migrationBackupPrefixes()
            val backups = root.toFile().listFiles().orEmpty().mapNotNull { file ->
                val prefix = prefixes.firstOrNull { file.name.length > it.length && file.name.startsWith(it) }
                    ?: return@mapNotNull null
                val path = file.toPath()
                val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
                    ?: return@mapNotNull null
                if (attributes.isSymbolicLink) {
                    skip("migration-backup", "outside_or_symlink")
                    return@mapNotNull null
                }
                Triple(prefix, path, attributes.lastModifiedTime().toMillis())
            }
            for ((_, group) in backups.groupBy { it.first }) {
                val ordered = group.sortedByDescending { it.third }
                for ((index, item) in ordered.withIndex()) {
                    if (outOfTime()) break
                    val fresh = now - item.third < policy.migrationMinDays.toLong() * dayMillis
                    if (index < policy.migrationKeepCount || fresh) continue
                    retire(item.second, "migration-backup")
                }
            }
        }

        if (!outOfTime()) {
            cleanupDiagnostics(root, now, ::action, ::skip, ::retire, deadline)
            if (closed.get()) return cleanupResult(now, firstRun, actions, skipped, retainedWork)
        } else {
            skip("diagnostics-trace", "budget")
        }

        if (!outOfTime()) {
            val plan = workPlan(root, now)
            retainedWork += plan.items.filter { !it.eligible }.map { it.name to it.reason }
            if (plan.outside > 0) skip("task-work", "outside", plan.outside)
            plan.notes.forEach { skip("task-work", it) }
            val workRoot = safeCandidate(root, DataDirectoryManifest.directoryPath(DataDirectoryManifest.entry("task-work")))
            if (workRoot != null) {
                for (item in plan.items) {
                    if (outOfTime()) break
                    if (!item.eligible) continue
                    val candidate = workRoot.resolve(item.name)
                    if (!retire(candidate, "task-work")) {
                        if (!retainedWork.any { it.first == item.name }) retainedWork += item.name to "retained"
                    }
                }
            }
        } else {
            skip("task-work", "budget")
        }

        // Purge old retired batches only after the first completed run, from the batch's own receipt.
        if (!closed.get() && !firstRun) {
            purgeRetired(root, now, currentState, ::action, ::skip)
        }

        if (closed.get()) return cleanupResult(now, firstRun, actions, skipped, retainedWork)
        val runDays = runDays(currentState, now)
        val receiptId = UUID.randomUUID().toString()
        val receipt = JSONObject()
            .put("schema", 1)
            .put("id", receiptId)
            .put("at", now)
            .put("firstRun", firstRun)
            .put("actions", actionsArray(actions))
            .put("skipped", skippedArray(skipped))
        appendReceipt(root, receipt)
        writeState(root, JSONObject().put("schema", 1).put("initialized", true).put("lastCleanupAt", now)
            .put("lastReceipt", receiptId).put("runDays", JSONArray(runDays)))
        cachedUsage = null
        return cleanupResult(now, firstRun, actions, skipped, retainedWork).put("receipt", receipt)
    }

    private fun purgeRetired(
        root: Path,
        now: Long,
        state: JSONObject?,
        action: (String, String, Long) -> Unit,
        skip: (String, String, Int) -> Unit,
    ) {
        val retiredRoot = safeCandidate(root, retiredRelative) ?: return
        if (!Files.isDirectory(retiredRoot, NOFOLLOW_LINKS) || Files.isSymbolicLink(retiredRoot)) return
        // A clock behind the last completed run is not allowed to delete anything: the calendar
        // test below would otherwise see days that never happened.
        val lastRun = state?.optLong("lastCleanupAt", 0L) ?: 0L
        if (lastRun > 0L && now < lastRun) {
            skip("retired", "clock_backwards", 1)
            return
        }
        // Stored days plus this run's day. The current run is itself monotonic evidence: it is
        // happening, and the batch is only deleted inside it.
        val runDays = runDays(state, now)
        val batches = runCatching { Files.newDirectoryStream(retiredRoot).use { it.toList() } }.getOrDefault(emptyList())
            .sortedBy { it.fileName.toString() }
        for (batch in batches) {
            if (closed.get()) break
            if (!Files.isDirectory(batch, NOFOLLOW_LINKS) || Files.isSymbolicLink(batch)) continue
            // Only batches this module created carry a receipt; anything else is left alone.
            val receipt = batch.resolve(batchFile)
            if (!Files.isRegularFile(receipt, NOFOLLOW_LINKS) || Files.isSymbolicLink(receipt)) {
                skip("retired", "no_receipt", 1)
                continue
            }
            val data = runCatching { JSONObject(Files.readString(receipt, Charsets.UTF_8)) }.getOrNull()
            val movedAt = data?.optLong("movedAt", 0L) ?: 0L
            if (movedAt <= 0L || now < movedAt) continue
            // A batch is released only when all three hold: 30 calendar days passed since it was
            // moved, at least five distinct run days happened on this machine after the move, and
            // this run's clock is not behind the last completed one. The run days are monotonic
            // local evidence, so a clock that is persistently fast still needs five real launches.
            if (now - movedAt < policy.retiredPurgeDays.toLong() * dayMillis) continue
            val movedDay = today(movedAt)
            if (runDays.count { it > movedDay } < policy.retiredPurgeRunDays) continue
            if (inUse(root, batch)) {
                skip("retired", "in_use", 1)
                continue
            }
            val bytes = sizeOf(batch)
            val deleted = runCatching { deleteTree(batch) }.isSuccess
            if (deleted) action("retired", "deleted", bytes) else skip("retired", "delete_failed", 1)
        }
    }

    private fun cleanupDiagnostics(
        root: Path,
        now: Long,
        action: (String, String, Long) -> Unit,
        skip: (String, String, Int) -> Unit,
        retire: (Path, String) -> Boolean,
        deadline: Long,
    ) {
        val (tracesRelative, reportsRelative) = DataDirectoryManifest.diagnosticsRoots() ?: return
        val tracesRoot = safeCandidate(root, tracesRelative.dropLast(1)) ?: return
        if (!Files.isDirectory(tracesRoot, NOFOLLOW_LINKS) || Files.isSymbolicLink(tracesRoot)) return
        val reportsRoot = reportsRelative?.let { safeCandidate(root, it.dropLast(1)) }
        // A trace of an unfinished task or conversation is never touched; when the host cannot say
        // which traces those are, nothing here is cleaned.
        val unfinished = unfinishedTraceIds() ?: run {
            skip("diagnostics-trace", "unfinished_unknown", 1)
            return
        }
        val activeIds = activeTraceIds()
        val active = activePaths().map { it.toAbsolutePath().normalize() }.toSet()
        val traceDirectories = runCatching { Files.newDirectoryStream(tracesRoot).use { it.toList() } }.getOrDefault(emptyList())
            .filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
        if (traceDirectories.isEmpty()) return
        // Roll by directory time; never parse trace content. Oldest first, so one run continues where
        // the last stopped and a 10,000-directory directory stays inside the per-run budget.
        val sorted = traceDirectories.mapNotNull { directory ->
            runCatching { Files.getLastModifiedTime(directory, NOFOLLOW_LINKS).toMillis() }.getOrNull()
                ?.let { directory to it }
        }.sortedBy { it.second }
        val inspected = sorted.take(policy.diagnosticEntryBudget)
        if (sorted.size > inspected.size) skip("diagnostics-trace", "budget", sorted.size - inspected.size)
        val traces = ArrayList<MaintenanceTrace>()
        for ((directory, attributeTime) in inspected) {
            if (closed.get() || System.nanoTime() > deadline) break
            val newest = newestModified(directory)
            val traceId = directory.fileName.toString()
            val reportDirectory = reportsRoot?.resolve(traceId)?.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
            val isActive = traceId in activeIds || traceId in unfinished || active.any { directory == it || directory.startsWith(it) || it.startsWith(directory) }
            if (isActive) {
                skip("diagnostics-trace", "active", 1)
                continue
            }
            traces += MaintenanceTrace(traceId, directory, reportDirectory, newest)
        }
        traces.sortBy { it.newest }
        val cutoff = now - policy.diagnosticsMaxDays.toLong() * dayMillis
        val selected = LinkedHashSet<String>()
        for (trace in traces) if (trace.newest < cutoff) selected += trace.traceId
        if (selected.size < traces.size) {
            var total = 0L
            for (trace in traces) {
                if (System.nanoTime() > deadline) break
                total += sizeOf(trace.directory) + (trace.reportDirectory?.let(::sizeOf) ?: 0L)
            }
            for (trace in traces) {
                if (System.nanoTime() > deadline) break
                if (total <= policy.diagnosticsMaxBytes) break
                if (!selected.add(trace.traceId)) continue
                total -= sizeOf(trace.directory) + (trace.reportDirectory?.let(::sizeOf) ?: 0L)
            }
        }
        for (trace in traces) {
            if (closed.get()) return
            if (trace.traceId !in selected) continue
            if (Files.exists(trace.directory, NOFOLLOW_LINKS)) retire(trace.directory, "diagnostics-trace")
            trace.reportDirectory?.let { report ->
                if (!closed.get() && Files.exists(report, NOFOLLOW_LINKS)) retire(report, "diagnostics-report")
            }
        }
    }

    private fun workPlan(root: Path, now: Long): MaintenanceWorkPlan {
        val workRoot = safeCandidate(root, DataDirectoryManifest.directoryPath(DataDirectoryManifest.entry("task-work")))
        val database = safeCandidate(root, DataDirectoryManifest.entry("native-runtime-ledger").paths
            .first { it.endsWith("orchestrator.sqlite3") })
        val tickets = database?.let { readTickets(root, it) }
            ?: return MaintenanceWorkPlan(emptyList(), 0, listOf("ledger_unreadable"))
        val outside = tickets.count { record ->
            val directory = record.directory ?: return@count false
            workRoot == null || !directory.startsWith(workRoot)
        }
        if (workRoot == null || !Files.isDirectory(workRoot, NOFOLLOW_LINKS) || Files.isSymbolicLink(workRoot)) {
            return MaintenanceWorkPlan(emptyList(), outside, emptyList())
        }
        val directories = runCatching { Files.newDirectoryStream(workRoot).use { it.toList() } }.getOrDefault(emptyList())
            .filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
            .sortedBy { it.fileName.toString() }
        if (directories.isEmpty()) return MaintenanceWorkPlan(emptyList(), outside, emptyList())
        // Card liveness through the same read-only WAL view the main process holds; a rollback-journal
        // library could block the user's save, so it is treated as unknown and nothing is cleaned.
        val liveCards = readLiveCardIds(root) ?: return MaintenanceWorkPlan(emptyList(), outside, listOf("library_unreadable"))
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
        return MaintenanceWorkPlan(items, outside, emptyList())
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

    private fun readTickets(root: Path, database: Path): List<TicketRecord>? {
        if (!Files.isRegularFile(database, NOFOLLOW_LINKS)) return emptyList()
        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro").use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=2000") }
                if (!isWal(connection)) return@use null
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
        }.getOrNull()
    }

    private fun latestReadyReport(ticket: JSONObject): JSONObject? {
        val assignments = ticket.optJSONArray("assignments") ?: return null
        for (index in assignments.length() - 1 downTo 0) {
            val report = assignments.optJSONObject(index)?.optJSONObject("report") ?: continue
            if (report.optString("state") == "ready") return report
        }
        return null
    }

    /** Card ids for the liveness check, or null when the library cannot be read without risk. */
    private fun readLiveCardIds(root: Path): Set<String>? {
        val database = safeCandidate(root, DataDirectoryManifest.entry("library-core").paths.first()) ?: return null
        if (!Files.isRegularFile(database, NOFOLLOW_LINKS) || Files.size(database) == 0L) return null
        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro").use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=2000") }
                if (!isWal(connection)) return@use null
                val ids = HashSet<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT id FROM records WHERE kind='card' AND deleted=0").use { rows ->
                        while (rows.next()) ids += rows.getString(1)
                    }
                }
                ids
            }
        }.getOrNull()
    }

    private fun isWal(connection: java.sql.Connection): Boolean =
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA journal_mode").use { rows -> rows.next() && rows.getString(1).equals("wal", true) }
        }

    /**
     * Newest file time under a trace directory. Stat only; trace content is never parsed. The
     * directory's own time is used only when it holds no files, because creating a directory does
     * not make an old trace fresh.
     */
    private fun newestModified(directory: Path): Long {
        var newest = 0L
        var sawFile = false
        runCatching {
            Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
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

    private fun today(millis: Long): String =
        LocalDate.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()).toString()

    private fun recordedRunDays(state: JSONObject?): List<String> {
        val days = linkedSetOf<String>()
        state?.optJSONArray("runDays")?.let { array ->
            for (index in 0 until array.length()) array.optString(index).takeIf { it.isNotBlank() }?.let(days::add)
        }
        return days.toList()
    }

    private fun runDays(state: JSONObject?, now: Long): List<String> =
        (recordedRunDays(state) + today(now)).distinct().takeLast(policy.retiredRunDayMemory)

    private fun readState(root: Path?): JSONObject? {
        if (root == null) return null
        val file = safeCandidate(root, relative(stateRelative, stateFile)) ?: return null
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val state = runCatching { JSONObject(Files.readString(file, Charsets.UTF_8)) }.getOrNull() ?: return null
        return if (state.optBoolean("initialized")) state else null
    }

    private fun writeState(root: Path, state: JSONObject) {
        val directory = ensureDirectory(root, stateRelative) ?: return
        val target = safeCandidate(root, relative(stateRelative, stateFile)) ?: return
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
        val directory = ensureDirectory(root, stateRelative) ?: return
        val target = safeCandidate(root, relative(stateRelative, receiptFile)) ?: return
        if (Files.isSymbolicLink(target)) return
        runCatching {
            if (Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) > 256L * 1024L) {
                Files.move(target, directory.resolve("receipts.1.jsonl"), REPLACE_EXISTING)
            }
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

    /** Joins a data-directory relative path from manifest-derived parts; the separator lives here only. */
    private fun relative(vararg parts: String): String = parts.joinToString("/")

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
        val date = today(now)
        val batch = ensureDirectory(root, relative(retiredRelative, date)) ?: return null
        val batchReceipt = safeCandidate(root, relative(retiredRelative, date, batchFile)) ?: return null
        if (!Files.exists(batchReceipt, NOFOLLOW_LINKS)) {
            // A date folder without our receipt was not created by this module; never adopt it.
            if (runCatching { Files.newDirectoryStream(batch).use { it.iterator().hasNext() } }.getOrDefault(true)) return null
            runCatching {
                Files.writeString(batchReceipt,
                    JSONObject().put("schema", 1).put("movedAt", now).toString(),
                    Charsets.UTF_8)
            }
                .onFailure { return null }
        }
        val directory = ensureDirectory(root, relative(retiredRelative, date, category)) ?: return null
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
        val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
            ?: return 0L
        if (attributes.isRegularFile) return attributes.size()
        if (!attributes.isDirectory) return 0L
        var total = 0L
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

    private fun inUse(root: Path, candidate: Path): Boolean {
        val active = activePaths().map { it.toAbsolutePath().normalize() }.toSet()
        if (active.any { it == candidate || candidate.startsWith(it) || it.startsWith(candidate) }) return true
        val attributes = runCatching { Files.readAttributes(candidate, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
            ?: return true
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

    /**
     * A file is free when this process can take an exclusive lock on it. Read-only files (restored
     * from backup media or a memory card) cannot be opened for writing; they are probed with a
     * shared lock on a read channel instead, so they are not treated as permanently in use.
     */
    private fun canLock(path: Path): Boolean {
        try {
            FileChannel.open(path, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                return exclusiveProbe(channel)
            }
        } catch (_: java.nio.file.AccessDeniedException) {
            // Fall through to the read-only probe below.
        } catch (_: Exception) {
            return false
        }
        return try {
            FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
                val lock = try { channel.tryLock(0L, Long.MAX_VALUE, true) } catch (_: OverlappingFileLockException) { null }
                if (lock == null) false else {
                    runCatching { lock.release() }
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun exclusiveProbe(channel: FileChannel): Boolean {
        val lock: FileLock? = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
        if (lock == null) return false
        runCatching { lock.release() }
        return true
    }
}
