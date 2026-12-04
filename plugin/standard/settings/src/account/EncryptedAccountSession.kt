package com.mindtravel.reduction.plugin.standard.settings.account

import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** A device-only file outside the personal library. Only authenticated ciphertext reaches disk. */
class EncryptedAccountSession(private val file: Path, private val cipher: (Boolean) -> SettingsCipher) : AccountSessionStore {
    override fun load(): String? {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) in 1..8192)
        return cipher(false).open(String(Files.readAllBytes(file), Charsets.UTF_8))
    }

    override fun save(value: String) {
        val sealed = cipher(true).seal(value)
        val directory = Files.createDirectories(file.parent)
        val staged = Files.createTempFile(directory, ".account-", ".pending")
        try {
            Files.write(staged, sealed.toByteArray(Charsets.UTF_8))
            try { Files.move(staged, file, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(staged, file, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(staged) }
    }

    override fun clear() { Files.deleteIfExists(file) }
}
