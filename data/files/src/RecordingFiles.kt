package com.mindtravel.reduction.core.journal

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Allocate once per capture. The device journal and the transfer queue can keep separate copies. */
object RecordingFiles {
    class Recording internal constructor(val at: Long, val kind: String, internal val stem: String)

    fun allocate(at: Long, kind: String): Recording {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(at))
        val label = kind.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "audio" }
        return Recording(at, kind, "$stamp-${UUID.randomUUID()}-$label")
    }

    fun store(directory: File, recording: Recording, wav: ByteArray, transcript: String = ""): File {
        val folder = Files.createDirectories(directory.toPath())
        val audio = folder.resolve("${recording.stem}.wav")
        val note = folder.resolve("${recording.stem}.txt")
        val stage = Files.createFile(folder.resolve("${recording.stem}.tmp"))
        var published = false
        var createdNote = false
        try {
            if (Files.exists(audio) || Files.exists(note)) throw FileAlreadyExistsException(audio.toString())
            Files.write(stage, wav)
            if (transcript.isNotBlank()) {
                Files.createFile(note)
                createdNote = true
                Files.write(note, (transcript.trim() + "\n").toByteArray(Charsets.UTF_8), StandardOpenOption.WRITE)
            }
            Files.move(stage, audio)
            published = true
            return audio.toFile()
        } finally {
            if (!published) {
                try {
                    if (createdNote) Files.deleteIfExists(note)
                } finally {
                    Files.deleteIfExists(stage)
                }
            }
        }
    }
}
