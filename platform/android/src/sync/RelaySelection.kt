package com.mindtravel.reduction.platform.android.sync

import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The relay base and library chosen by the last scan. No secret is stored here. */
data class RelayChoice(val library: String, val base: String)

interface RelayDirectory {
    fun load(): RelayChoice?
    fun save(choice: RelayChoice)
    fun clear()
}

class RelaySelection(private val file: File) : RelayDirectory {
    override fun load(): RelayChoice? = runCatching {
        if (!file.isFile) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        RelayChoice(json.getString("library"), json.getString("relay"))
            .takeIf { it.library.isNotBlank() && base(it.base) != null }
    }.getOrNull()

    override fun save(choice: RelayChoice) {
        val base = requireNotNull(base(choice.base)) { "无效的转接地址" }
        require(LIBRARY.matches(choice.library)) { "无效的电脑个人库标识" }
        val directory = Files.createDirectories(file.toPath().parent)
        val staged = Files.createTempFile(directory, ".relay-", ".pending")
        try {
            Files.write(staged, JSONObject().put("library", choice.library).put("relay", base)
                .toString().toByteArray(Charsets.UTF_8))
            try { Files.move(staged, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) {
                Files.move(staged, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { Files.deleteIfExists(staged) }
    }

    override fun clear() { file.delete() }

    private fun base(raw: String): String? {
        val value = raw.trim().trimEnd('/')
        return value.takeIf { it.startsWith("https://") && it.length <= 512 && !it.any(Char::isWhitespace) }
    }

    private companion object {
        val LIBRARY = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    }
}

/** Files written by the removed cloud pairing and account session are discarded without being read. */
object LegacyPairingCleanup {
    const val CLOUD_PAIRING = "cloud-pairing.v1"
    const val ACCOUNT_SESSION = "account-session.v1"
    const val TRANSPORT_PREFERENCES = "reduction-computer-transport"

    fun purge(noBackupDirectory: File, preferences: android.content.SharedPreferences) {
        for (name in listOf(CLOUD_PAIRING, ACCOUNT_SESSION)) {
            runCatching { File(noBackupDirectory, name).delete() }
        }
        runCatching { preferences.edit().clear().commit() }
    }
}
