package com.mindtravel.reduction.logging.audit

import com.mindtravel.reduction.data.files.RecordingFiles

import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.runtime.api.io.installFrom
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The author's own log: what was said, the raw audio the user chose to record, and what
 * the app did, grouped by the exchange each belongs to.
 *
 * It is private to this device: one JSON Lines file and the audio beside it.
 * Nothing here is sent to a model, a card or another device. Only things the user started
 * enter it: a spoken or typed exchange, a recording the user began, an action in the app.
 * Nothing listens in the background.
 *
 * A session is the id of one exchange — the same id the conversation already uses for a
 * reply. Entries can be read back by that id, in the order they happened.
 */
class PersonalLog(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis
) : com.mindtravel.reduction.runtime.api.workflow.SessionMaterialSource {
    private val journal = File(directory, "journal.jsonl")
    private val audioDirectory = File(directory, "audio")
    private val safe = Regex("[^A-Za-z0-9._-]")

    /** The exchange the app is in now; entries without a session of their own go here. */
    @Volatile
    var currentSession: String = APP_SESSION
        private set

    @Synchronized
    fun begin(session: String): String {
        currentSession = normalise(session)
        return currentSession
    }

    fun session(): String = currentSession

    /** Clear only dated chat message rows. The recording archive and the operation trail have separate owners. */
    @Synchronized
    fun clearMessages(through: Long) {
        Files.createDirectories(directory.toPath())
        privateDirectory(directory)
        val temporary = Files.createTempFile(directory.toPath(), "clear-messages-", ".tmp").toFile()
        try {
            privateFile(temporary)
            var changed = false
            var recorded = false
            temporary.outputStream().buffered().use { output ->
                var needsNewline = false
                if (!Files.notExists(journal.toPath())) journalLines { raw ->
                    val row = runCatching { JSONObject(raw.toString(Charsets.UTF_8)) }.getOrNull()
                    if (row?.optString("name") == "history.clear" && row.optLong("through", -1) == through &&
                        row.optString("type") == "action") recorded = true
                    if (row?.optString("type") == "message" && row.optString("line").isNotBlank() &&
                        (row.optString("role") == "user" || row.optString("role") == "assistant") && row.optString("session").isNotBlank() &&
                        row.optLong("at", Long.MAX_VALUE) in 1..through) {
                        changed = true
                    } else {
                        output.write(raw)
                        needsNewline = raw.last() != '\n'.code.toByte()
                    }
                }
                if (!recorded) {
                    val audit = JSONObject().put("at", clock()).put("type", "action").put("session", currentSession)
                        .put("name", "history.clear").put("detail", "").put("through", through)
                    sourceVersion?.let { audit.put("sourceVersion", it) }
                    if (needsNewline) output.write('\n'.code)
                    output.write((audit.toString() + "\n").toByteArray(Charsets.UTF_8))
                    changed = true
                }
            }
            if (changed) journal.installFrom(temporary)
        } finally {
            temporary.delete()
        }
    }

    // Keep the original bytes and separators of every unrelated line, including unrecognised legacy entries.
    private fun journalLines(consume: (ByteArray) -> Unit) {
        journal.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            val line = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                var start = 0
                for (i in 0 until count) if (buffer[i] == '\n'.code.toByte()) {
                    line.write(buffer, start, i - start + 1)
                    consume(line.toByteArray())
                    line.reset()
                    start = i + 1
                }
                line.write(buffer, start, count - start)
            }
            if (line.size() > 0) consume(line.toByteArray())
        }
    }

    /** A line of the conversation, kept under the id of the exchange it belongs to. */
    @Synchronized
    fun message(session: String, role: String, line: String, text: String, at: Long = clock()) {
        if (text.isBlank()) return
        write(JSONObject()
            .put("at", at)
            .put("session", normalise(session))
            .put("type", "message")
            .put("role", role)
            .put("line", line)
            .put("text", clean(text)))
    }

    /** Something the user did in the app, such as recording, sending or opening a card. */
    @Synchronized
    fun action(name: String, detail: String = "", session: String = currentSession) {
        if (name.isBlank()) return
        write(JSONObject()
            .put("at", clock())
            .put("session", normalise(session))
            .put("type", "action")
            .put("name", clean(name))
            .put("detail", clean(detail)))
    }

    /** Capture the initiating session before the operation and hold the journal lock only while appending a row. */
    fun <T> traceOperation(name: String, outcome: (T) -> String, perform: () -> T): T {
        val session = currentSession
        val operationId = UUID.randomUUID().toString()
        fun record(phase: String, result: String? = null) = synchronized(this) {
            write(JSONObject().put("at", clock()).put("type", "action").put("name", name)
                .put("session", session).put("detail", "").put("operationId", operationId)
                .put("phase", phase).apply { if (result != null) put("result", result) })
        }
        record("started")
        val value = try {
            perform()
        } catch (e: Exception) {
            record("finished", "error")
            throw e
        }
        record("finished", outcome(value))
        return value
    }

    /** A session started by the already-working Codex entry, and what it is doing. */
    @Synchronized
    fun codex(kind: String, job: String = "", session: String = currentSession, result: String = "") {
        write(JSONObject()
            .put("at", clock())
            .put("session", normalise(session))
            .put("type", "codex")
            .put("kind", clean(kind))
            .put("job", clean(job))
            .put("result", clean(result)))
    }

    /**
     * The raw audio of one exchange. It is written whole under [directory]/audio, with the
     * words heard beside it in the same record, and never read by the assistant. Returns
     * the file, or null when there was nothing to keep.
     */
    fun audio(session: String, kind: String, wav: ByteArray, transcript: String = ""): File? =
        audio(session,RecordingFiles.allocate(clock(),kind),wav,transcript)

    @Synchronized
    fun audio(session: String, recording: RecordingFiles.Recording, wav: ByteArray, transcript: String): File? {
        if (wav.isEmpty()) return null
        val id = normalise(session)
        val folder = File(audioDirectory, safeName(id)).apply {
            mkdirs()
            privateDirectory(this)
        }
        return try {
            val file = RecordingFiles.store(folder,recording,wav)
            privateFile(file)
            write(JSONObject()
                .put("at", recording.at)
                .put("session", id)
                .put("type", "audio")
                .put("kind", clean(recording.kind))
                .put("file", file.relativeTo(directory).invariantSeparatorsPath)
                .put("bytes", wav.size)
                .put("transcript", clean(transcript)))
            file
        } catch (t: Throwable) {
            null
        }
    }

    /** Everything kept for [session], oldest first, as JSON. Blank reads the current one; "*" reads all. */
    @Synchronized
    fun entries(session: String = currentSession): String {
        val wanted = when (session) {
            "" -> currentSession
            "*", ALL -> null
            else -> normalise(session)
        }
        val list = JSONArray()
        eachEntry { entry,_ ->
            if (wanted == null || entry.optString("session") == wanted) list.put(entry)
        }
        return JSONObject()
            .put("session", wanted ?: ALL)
            .put("count", list.length())
            .put("entries", list)
            .toString()
    }

    /** Which exchanges there are, and how much each holds. */
    @Synchronized
    override fun sessions(): String {
        class Span(var count: Int, var first: Long, var last: Long)
        val spans = LinkedHashMap<String, Span>()
        eachEntry { entry,_ ->
            val id = entry.optString("session")
            if (id.isEmpty()) return@eachEntry
            val at = entry.optLong("at")
            val span = spans[id]
            if (span == null) {
                spans[id] = Span(1, at, at)
            } else {
                span.count++
                span.first = minOf(span.first, at)
                span.last = maxOf(span.last, at)
            }
        }
        return JSONObject()
            .put("current", currentSession)
            .put("sessions", JSONArray().apply {
                for ((id, span) in spans) {
                    put(JSONObject().put("id", id).put("count", span.count).put("first", span.first).put("last", span.last))
                }
            })
            .toString()
    }

    /** Where the private files live; for a page that wants to show or back them up. */
    fun location(): String = directory.path

    /** Freeze one explicitly selected session for a workspace. Wildcard reads belong to the owner's log viewer. */
    @Synchronized override fun copySession(session:String,write:(String)->Unit):Int {
        require(session.isNotBlank() && session!=ALL && normalise(session)==session) { "请选择一段已保存的会话日志" }
        var count=0
        eachEntry { entry,line -> if(entry.optString("session")==session){ write(line);count++ } }
        return count
    }

    private fun eachEntry(visit:(JSONObject,String)->Unit) {
        if(journal.isFile)journal.forEachLine { line ->
            val entry=runCatching { JSONObject(line) }.getOrNull()
            if(entry!=null)visit(entry,line)
        }
    }

    private fun write(entry: JSONObject) {
        try {
            directory.mkdirs()
            privateDirectory(directory)
            sourceVersion?.let { entry.put("sourceVersion", it) }
            journal.appendText(entry.toString() + "\n")
            privateFile(journal)
        } catch (t: Throwable) {
            // A log that cannot be written must not stop the conversation.
        }
    }

    private fun normalise(session: String): String {
        val id = session.trim()
        return if (id.isEmpty()) APP_SESSION else safeName(id)
    }

    private fun safeName(value: String): String = value.replace(safe, "_").take(120)

    private fun clean(text: String): String = text
        .replace(Regex("(?im)\\b(?:set-cookie|cookie|authorization|proxy-authorization)\\s*:\\s*[^\\r\\n]*"), "[redacted header]")
        .replace(Regex("(?im)\\b(?:ZHIHU_COOKIE|[A-Z0-9_]*API_KEY|PASSWORD|ACCESS_TOKEN)\\s*=\\s*[^\\r\\n]*"), "[redacted credential]")
        .replace(Regex("sk-[A-Za-z0-9_-]+"), "sk-***")
        .replace(Regex("(?i)Bearer\\s+\\S+"), "Bearer ***")
        .filter { it == '\n' || it == '\t' || it >= ' ' }

    private fun privateDirectory(dir: File) {
        runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------")) }
    }

    private fun privateFile(file: File) {
        runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
    }

    companion object {
        private val sourceVersion by lazy {
            PersonalLog::class.java.getResourceAsStream("/reduction-source-version.txt")
                ?.bufferedReader()?.use { it.readText().trim() }
        }
        const val APP_SESSION = "app"
        const val ALL = "*"
    }
}
