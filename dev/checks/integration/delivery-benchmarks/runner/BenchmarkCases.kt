package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktopsuperagent.host.ProfileTemplate
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class BenchmarkAttachment(val localPath: String, val sha256: String, val note: String)

internal data class BenchmarkCase(
    val id: String,
    val tier: String,
    val request: String?,
    val attachment: BenchmarkAttachment?,
    val workspace: BenchmarkWorkspace?,
    /** The simulated user's replies, used in order whenever the product asks a question. */
    val answers: List<String> = emptyList(),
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
            val workspace = row.optJSONObject("workspace")?.let {
                BenchmarkWorkspace(
                    localPath = it.getString("localPath"),
                    sha256 = it.getString("sha256"),
                    files = it.optInt("files", -1),
                    name = it.optString("name"),
                    note = it.optString("note"),
                )
            }
            val answers = row.optJSONArray("answers")?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()
            BenchmarkCase(row.getString("id"), row.getString("tier"), row.opt("request") as? String, attachment, workspace, answers)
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
    fun fromEnvironment(): String = ProfileTemplate.fromEnvironment()

    fun resolve(authFile: String?, environmentKey: String?): String =
        ProfileTemplate.resolve(authFile, environmentKey)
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
