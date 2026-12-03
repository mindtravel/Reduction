package com.mindtravel.reduction.checks.deliverybenchmarks

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal data class BenchmarkAttachment(val localPath: String, val sha256: String, val note: String)

internal data class BenchmarkCase(
    val id: String,
    val tier: String,
    val request: String?,
    val attachment: BenchmarkAttachment?,
) {
    fun matches(selector: String): Boolean = id == selector || id.startsWith(selector) || id.substringBefore('-') == selector
}

internal object BenchmarkCases {
    fun read(file: File): List<BenchmarkCase> {
        val rows = JSONObject(file.readText()).getJSONArray("cases")
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val attachment = row.optJSONObject("attachment")?.let {
                BenchmarkAttachment(it.getString("localPath"), it.getString("sha256"), it.optString("note"))
            }
            BenchmarkCase(row.getString("id"), row.getString("tier"), row.opt("request") as? String, attachment)
        }
    }

    /** The private attachment is checked against its recorded digest before anything is sent. */
    fun attachmentText(projectRoot: File, case: BenchmarkCase): File {
        val attachment = requireNotNull(case.attachment) { "${case.id} has no attachment" }
        val file = File(projectRoot, attachment.localPath)
        require(file.isFile) { "Missing private input ${attachment.localPath}; place the file before running ${case.id}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        require(digest == attachment.sha256) {
            "${attachment.localPath} does not match the recorded sha256 (expected ${attachment.sha256.take(12)}…, found ${digest.take(12)}…)"
        }
        return file
    }
}

/** Reads only the official DeepSeek api key; the key never reaches the transcript or an artifact. */
internal object DeepSeekCredential {
    fun fromEnvironment(): String = resolve(
        System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"),
        System.getenv("DEEPSEEK_API_KEY"),
    )

    fun resolve(authFile: String?, environmentKey: String?): String {
        if (authFile.isNullOrBlank()) {
            return requireNotNull(environmentKey?.takeIf(String::isNotBlank)) {
                "A live run needs REDUCTION_TEST_DEEPSEEK_AUTH_FILE or DEEPSEEK_API_KEY"
            }
        }
        try {
            val path = Path.of(authFile)
            require(path.isAbsolute && Files.isRegularFile(path))
            val rows = JSONObject(Files.readString(path))
            val entry = requireNotNull(rows.optJSONObject("deepseek")) { "missing deepseek entry" }
            require(entry.optString("type") == "api") { "deepseek entry is not an api credential" }
            return requireNotNull(entry.optString("key").takeIf(String::isNotBlank)) { "empty deepseek key" }
        } catch (_: Exception) {
            // Parser messages may quote the credential; keep this failure independent of its contents.
            throw IllegalArgumentException(
                "The supplied OpenCode auth file needs a readable deepseek entry with type=api and a nonempty key")
        }
    }
}

internal fun gitShortSha(projectRoot: File): String = runCatching {
    val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
        .directory(projectRoot).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() == 0 && output.matches(Regex("[0-9a-f]{4,40}"))) output else "unknown"
}.getOrDefault("unknown")

internal fun utcStamp(): String =
    java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
        .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now())
