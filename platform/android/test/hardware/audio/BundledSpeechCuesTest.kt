package com.mindtravel.reduction.platform.android.hardware.audio

import com.mindtravel.reduction.data.files.media.WavPcm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class BundledSpeechCuesTest {
    @Test
    fun theBundledCuesAreValid() {
        val raw = requireNotNull(generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "plugin/standard/voice/resources/android/raw") }
            .firstOrNull(File::isDirectory)) { "Missing shared Android speech cues" }
        val cues = raw.listFiles { file -> file.name.startsWith("ack_") }!!.sortedBy { it.name }
        assertEquals(listOf("ack_done.wav", "ack_hum.wav"), cues.map { it.name })
        for (cue in cues) {
            val pcm = WavPcm.parse(cue.readBytes())
            assertEquals(cue.name, 24_000, pcm.sampleRate)
            // The hum is stereo; what is spoken is mono.
            assertEquals(cue.name, if (cue.name == "ack_hum.wav") 2 else 1, pcm.channels)
        }
    }
}
