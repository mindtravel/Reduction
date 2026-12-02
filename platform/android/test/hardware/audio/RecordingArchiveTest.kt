package com.mindtravel.reduction.platform.android.hardware.audio

import com.mindtravel.reduction.platform.android.audio.RecordingArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RecordingArchiveTest {

    private val dir = Files.createTempDirectory("recordings").toFile()
    private var clock = 1_700_000_000_000L
    @Test fun sameMillisecondPreservesBothRecordingsAndTranscripts() {
        val archive = RecordingArchive(dir) { clock }
        archive.keep("turn",byteArrayOf(1),"first")
        archive.keep("turn",byteArrayOf(2),"second")
        assertEquals(mapOf(1 to "first",2 to "second"),archive.pending().associate {
            it.audio.readBytes().single().toInt() to it.note!!.readText().trim()
        })
    }

    @Test fun independentWritersCannotOverwriteEachOther() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..24).map { id ->
                pool.submit { RecordingArchive(dir) { clock }.keep("turn",byteArrayOf(id.toByte()),"note-$id") }
            }
            jobs.forEach { it.get() }
            val files = archive().pending()
            assertEquals(24,files.size)
            assertEquals((1..24).toSet(),files.map { it.audio.readBytes().single().toInt() }.toSet())
            for (item in files) assertEquals("note-" + item.audio.readBytes().single().toInt(),item.note!!.readText().trim())
        } finally { pool.shutdownNow() }
    }

    @Test fun oneCaptureKeepsOneNameAcrossIndependentLifetimes() {
        val log = com.mindtravel.reduction.logging.audit.PersonalLog(File(dir,"log"))
        val archive = archive()
        val recording = com.mindtravel.reduction.data.files.RecordingFiles.allocate(clock,"turn")
        val wav = byteArrayOf(1,2,3)
        archive.keep(recording,wav,"transcript")
        val saved = requireNotNull(log.audio("session",recording,wav,"transcript"))
        val pending = archive.pending().single()
        assertEquals(saved.name,pending.audio.name)
        archive.keep(recording,byteArrayOf(9),"wrong")
        assertTrue(wav.contentEquals(pending.audio.readBytes()))
        assertEquals("transcript",pending.note!!.readText().trim())
        archive.remove(pending)
        assertTrue(wav.contentEquals(saved.readBytes()))
    }

    private fun archive(maxBytes: Long = 1_000_000) = RecordingArchive(dir, maxBytes) { clock.also { clock += 1_000 } }

    @Test
    fun aRecordingWaitsWithWhatWasHeardInIt() {
        val archive = archive()
        archive.keep("turn", byteArrayOf(1, 2, 3), "明天提醒我开会")
        val item = archive.pending().single()
        assertTrue(item.audio.name.endsWith("-turn.wav"))
        assertEquals(listOf<Byte>(1, 2, 3), item.audio.readBytes().toList())
        assertEquals("明天提醒我开会\n", item.note!!.readText())
        assertEquals(item.audio.nameWithoutExtension, item.note!!.nameWithoutExtension)
    }

    @Test
    fun recordingsComeOutOldestFirstAndLeaveWhenRemoved() {
        val archive = archive()
        archive.keep("wake", byteArrayOf(1))
        archive.keep("turn", byteArrayOf(2), "好")
        val waiting = archive.pending()
        assertEquals(listOf("wake", "turn"), waiting.map { it.audio.nameWithoutExtension.substringAfterLast('-') })
        assertNull(waiting[0].note)
        waiting.forEach(archive::remove)
        assertTrue(archive.pending().isEmpty())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun whenFullTheOldestGoFirst() {
        val archive = archive(maxBytes = 250)
        archive.keep("turn", ByteArray(100), "一")
        archive.keep("turn", ByteArray(100), "二")
        archive.keep("turn", ByteArray(100), "三")
        val notes = archive.pending().map { it.note!!.readText().trim() }
        assertEquals(listOf("二", "三"), notes)
        assertEquals(4, dir.listFiles().orEmpty().size)
    }

    @Test
    fun anEmptyRecordingIsNotKept() {
        val archive = archive()
        archive.keep("turn", ByteArray(0), "x")
        assertTrue(archive.pending().isEmpty())
    }
}
