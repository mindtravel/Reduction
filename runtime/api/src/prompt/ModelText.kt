package com.mindtravel.reduction.runtime.api.prompt

import org.json.JSONObject
import java.security.MessageDigest

/** An entry is either referenced by Kotlin code or kept as a user draft that no code reads yet. */
enum class ModelTextStatus { REFERENCED, DRAFT }

/**
 * One model-visible text, identified by a stable [id]. [version] moves when the text is
 * deliberately changed; [sha256] records the bytes that were moved into the catalog.
 */
data class ModelTextEntry(
    val id: String,
    val version: Int,
    val body: String,
    val status: ModelTextStatus,
    val sha256: String
)

/**
 * The one place model-visible text lives. Kotlin code holds an id, never the words.
 *
 * A packaged manifest names every entry and the file that holds its body. Loading fails
 * when the manifest is unreadable, an id repeats, or a body is missing: there is no
 * silent fallback to an empty string. [text] also fails for an id nobody defined.
 */
class ModelTextCatalog private constructor(private val entriesById: Map<String, ModelTextEntry>) {
    val entries: List<ModelTextEntry> get() = entriesById.values.toList()

    fun entry(id: String): ModelTextEntry =
        entriesById[id] ?: throw IllegalArgumentException("Unknown model text: $id")

    /** The body as written. A template keeps named [values] unfilled and therefore throws. */
    fun text(id: String): String = text(id, emptyMap())

    fun text(id: String, values: Map<String, String>): String {
        val entry = entry(id)
        var body = entry.body
        for ((key, value) in values) body = body.replace("{$key}", value)
        require(!placeholder.containsMatchIn(body)) {
            "Unfilled placeholder ${placeholder.find(body)?.value} in model text $id"
        }
        return body
    }

    companion object {
        private const val MANIFEST = "prompts/catalog/catalog.json"
        private const val ROOT = "prompts/catalog/"
        private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9_./-]*")
        private val placeholder = Regex("\\{[A-Za-z_][A-Za-z0-9_]*\\}")
        private val shaPattern = Regex("[a-f0-9]{64}")

        fun loadFromClasspath(): ModelTextCatalog {
            val manifest = resource(MANIFEST) ?: error("Missing packaged model text catalog: $MANIFEST")
            return parse(manifest) { resource(ROOT + it) }
        }

        /** Separated from class loading so tests can reject duplicate ids and missing bodies. */
        internal fun parse(manifest: String, body: (String) -> String?): ModelTextCatalog {
            val root = JSONObject(manifest)
            require(root.optInt("schemaVersion") == 1) { "Unsupported model text catalog schema" }
            val rows = root.optJSONArray("entries") ?: throw IllegalArgumentException("Model text catalog has no entries")
            val entries = LinkedHashMap<String, ModelTextEntry>()
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val id = row.getString("id")
                require(idPattern.matches(id)) { "Invalid model text id: $id" }
                val version = row.getInt("version")
                require(version > 0) { "Model text $id has no version" }
                val file = row.getString("file")
                require(safePath(file)) { "Unsafe model text file for $id: $file" }
                val status = when (row.getString("status")) {
                    "referenced" -> ModelTextStatus.REFERENCED
                    "draft" -> ModelTextStatus.DRAFT
                    else -> throw IllegalArgumentException("Unknown model text status for $id")
                }
                val sha256 = row.getString("sha256")
                require(shaPattern.matches(sha256)) { "Model text $id has no recorded sha256" }
                val text = body(file) ?: throw IllegalArgumentException("Missing model text body for $id: $file")
                require(text.isNotEmpty()) { "Empty model text body for $id: $file" }
                require(entries.put(id, ModelTextEntry(id, version, text, status, sha256)) == null) {
                    "Duplicate model text id: $id"
                }
            }
            require(entries.isNotEmpty()) { "Model text catalog is empty" }
            return ModelTextCatalog(entries)
        }

        private fun safePath(file: String): Boolean =
            file.isNotBlank() && !file.startsWith("/") && !file.contains("\\") &&
                file.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                !Regex("^[A-Za-z]:").containsMatchIn(file)

        private fun resource(path: String): String? =
            ModelTextCatalog::class.java.getResourceAsStream("/$path")?.use {
                String(it.readBytes(), Charsets.UTF_8)
            }

        internal fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

object ModelText {
    private val catalog = ModelTextCatalog.loadFromClasspath()

    fun text(id: String): String = catalog.text(id)

    fun text(id: String, vararg values: Pair<String, String>): String = catalog.text(id, values.toMap())

    fun entry(id: String): ModelTextEntry = catalog.entry(id)

    fun entries(): List<ModelTextEntry> = catalog.entries

    fun sha256(text: String): String = ModelTextCatalog.digest(text)
}
