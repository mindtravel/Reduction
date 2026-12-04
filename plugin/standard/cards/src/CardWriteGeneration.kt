package com.mindtravel.reduction.plugin.standard.cards

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** A managed database restore can keep the library ID while losing newer operation receipts. */
object CardWriteGeneration {
    fun read(data: File): String = access(data, rotate = false)

    fun rotate(data: File) {
        access(data, rotate = true)
    }

    @Synchronized
    private fun access(data: File, rotate: Boolean): String {
        val directory = Files.createDirectories(data.toPath())
        val marker = directory.resolve(".card-write-generation")
        val lock = directory.resolve(".card-write-generation.lock")
        FileChannel.open(lock, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                if (rotate || Files.notExists(marker, NOFOLLOW_LINKS)) return replace(directory, marker)
                check(Files.isRegularFile(marker, NOFOLLOW_LINKS)) { "Invalid card write generation file" }
                val value = String(Files.readAllBytes(marker), Charsets.UTF_8)
                check(UUID.fromString(value).toString() == value) { "Invalid card write generation" }
                return value
            }
        }
    }

    private fun replace(directory: Path, marker: Path): String {
        val generation = UUID.randomUUID().toString()
        val temporary = Files.createTempFile(directory, ".card-write-generation-", ".tmp")
        try {
            Files.write(temporary, generation.toByteArray(Charsets.UTF_8))
            FileChannel.open(temporary, WRITE).use { it.force(true) }
            Files.move(temporary, marker, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return generation
    }
}
