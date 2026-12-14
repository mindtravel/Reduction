package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktopcommon.host.ProfileTemplate
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class BenchmarkAttachment(val localPath: String, val sha256: String, val note: String)

/** One thing the user says. Sent only after the previous turn's reply is saved in the conversation. */
internal data class BenchmarkTurn(
    val say: String,
    val after: String? = null,
    /** Answer the ticket's waiting question through the conversation entry instead of a fixed sentence. */
    val answerQuestion: String? = null,
    /** What the pointer is over when this message is sent. */
    val pointer: BenchmarkPointer? = null,
    /** Change one authorized folder's permission before this turn is sent. */
    val setAccess: BenchmarkDirectory? = null,
)

internal data class BenchmarkPointer(
    val card: String,
    val kind: String,
    val text: String? = null,
)

/** A folder the case authorizes in its isolated profile. */
internal data class BenchmarkDirectory(val name: String, val access: String)

/** A card placed in the personal library before the first turn, so the assistant has something to read. */
internal data class BenchmarkCardSeed(val title: String, val document: String)

internal data class BenchmarkCase(
    val id: String,
    val tier: String,
    val request: String?,
    val attachment: BenchmarkAttachment?,
    val workspace: BenchmarkWorkspace?,
    /** Who the user of this case is and what they want; the simulated user answers questions from it. */
    val persona: String = "",
    /**
     * What the simulated user says when a ticket's latest report stops and waits for confirmation
     * without a registered question. On by default for every case that has a persona.
     */
    val questionReply: String = "继续",
    /** A conversation case: the ordered turns of a live dialogue instead of one request. */
    val turns: List<BenchmarkTurn> = emptyList(),
    val cards: List<BenchmarkCardSeed> = emptyList(),
    /** A user-edited assistant dialogue prompt, read from the module and written into this run's profile. */
    val promptDraft: String? = null,
    /** 1-based turn in which the user confirms the hand-over; earlier turns must create no request. */
    val confirmationTurn: Int = 0,
    /** A pre-confirmation turn slower than this is reported as slow (speed is not model-judged). */
    val liveTurnBudgetSeconds: Long = 20,
    /** Optional per-case bound for one conversation turn; null uses the runner's -PturnTimeoutSeconds. */
    val turnTimeoutSeconds: Long? = null,
    /**
     * For the beta rule set: every rule the user stated that the ticket's worker inputs must carry.
     * The old chain has no such list; the checks read its rewritten briefs instead.
     */
    val workerRules: List<String> = emptyList(),
    val requiredFiles: List<String> = emptyList(),
    /** The live scenario that decides the extra hard checks; null keeps the original dialogue checks. */
    val scenario: String? = null,
    /** Folders this case authorizes in its isolated profile instead of the default Knowledge folder. */
    val directories: List<BenchmarkDirectory> = emptyList(),
    /** Kinds the task must declare when it is accepted, such as slides or paper. */
    val requiredDeliverables: List<String> = emptyList(),
    /** Distinct topics the cards of the parallel case must cover, one each. */
    val expectedTopics: List<String> = emptyList(),
    /** File a permission case tries to write, and the text it must contain once allowed. */
    val probeFile: String? = null,
    val probeContent: String = "",
    val note: String = "",
) {
    fun missingFiles(root: File) = requiredFiles.filterNot { name ->
        val file = File(root, name)
        java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            file.canRead() && file.length() > 0
    }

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
            val turns = row.optJSONArray("turns")?.let { array ->
                (0 until array.length()).map { turnIndex ->
                    val turn = array.getJSONObject(turnIndex)
                    val after = turn.optString("after").takeIf(String::isNotBlank)
                    require(after == null || after in setOf("delivered", "worker-started", "master-running")) {
                        "${row.getString("id")} turn ${turnIndex + 1}: unknown after=$after"
                    }
                    val answerQuestion = turn.optString("answerQuestion").takeIf(String::isNotBlank)
                    val say = turn.optString("say")
                    require(say.isNotBlank() || answerQuestion != null) {
                        "${row.getString("id")} turn ${turnIndex + 1}: needs say or answerQuestion"
                    }
                    val pointer = turn.optJSONObject("pointer")?.let {
                        require(it.keys().asSequence().all { key -> key in setOf("card", "kind", "text") }) {
                            "${row.getString("id")} turn ${turnIndex + 1}: unknown pointer field"
                        }
                        BenchmarkPointer(it.getString("card"), it.getString("kind"), it.optString("text").takeIf(String::isNotBlank))
                    }
                    val setAccess = turn.optJSONObject("setAccess")?.let {
                        require(it.keys().asSequence().all { key -> key in setOf("workspace", "access") }) {
                            "${row.getString("id")} turn ${turnIndex + 1}: unknown setAccess field"
                        }
                        BenchmarkDirectory(it.getString("workspace"), it.getString("access"))
                    }
                    BenchmarkTurn(say, after, answerQuestion, pointer, setAccess)
                }
            }.orEmpty()
            val cards = row.optJSONArray("cards")?.let { array ->
                (0 until array.length()).map { cardIndex ->
                    val card = array.getJSONObject(cardIndex)
                    BenchmarkCardSeed(card.getString("title"), card.getString("document"))
                }
            }.orEmpty()
            val workerRules = row.optJSONArray("workerRules")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            }.orEmpty()
            val directories = row.optJSONArray("directories")?.let { array ->
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    val access = item.getString("access")
                    require(access in setOf("read", "write", "full")) { "${row.getString("id")}: unknown access=$access" }
                    BenchmarkDirectory(item.getString("name"), access)
                }
            }.orEmpty()
            val requiredDeliverables = row.optJSONArray("requiredDeliverables")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            }.orEmpty()
            val expectedTopics = row.optJSONArray("expectedTopics")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            }.orEmpty()
            val request = row.opt("request") as? String
            val confirmationTurn = row.optInt("confirmationTurn", 0)
            require(turns.isEmpty() || request.isNullOrBlank()) { "${row.getString("id")}: use either request or turns, not both" }
            require(turns.isNotEmpty() || !request.isNullOrBlank()) { "${row.getString("id")}: needs a request or turns" }
            require(turns.isEmpty() || confirmationTurn == 0 || confirmationTurn in 1..turns.size) {
                "${row.getString("id")}: confirmationTurn $confirmationTurn must name a turn 1..${turns.size}"
            }
            BenchmarkCase(
                id = row.getString("id"),
                tier = row.getString("tier"),
                request = request,
                attachment = attachment,
                workspace = workspace,
                persona = row.optString("persona"),
                questionReply = row.optString("questionReply", "继续"),
                turns = turns,
                cards = cards,
                promptDraft = row.optString("promptDraft").takeIf(String::isNotBlank),
                confirmationTurn = confirmationTurn,
                liveTurnBudgetSeconds = row.optLong("liveTurnBudgetSeconds", 20),
                turnTimeoutSeconds = row.optLong("turnTimeoutSeconds", 0).takeIf { it != 0L }?.also {
                    require(it > 0) { "${row.getString("id")}: turnTimeoutSeconds must be positive" }
                },
                workerRules = workerRules,
                requiredFiles = if (!row.has("requiredFiles")) emptyList() else row.getJSONArray("requiredFiles").let { files ->
                    List(files.length()) { files.getString(it).also { name ->
                        require(name.matches(Regex("[A-Za-z0-9_-]+[.][A-Za-z0-9]+"))) { "Expected a root file name" }
                    } }
                },
                scenario = row.optString("scenario").takeIf(String::isNotBlank),
                directories = directories,
                requiredDeliverables = requiredDeliverables,
                expectedTopics = expectedTopics,
                probeFile = row.optString("probeFile").takeIf(String::isNotBlank),
                probeContent = row.optString("probeContent"),
                note = row.optString("note"),
            )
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
