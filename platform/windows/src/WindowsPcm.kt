package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.PcmAudioProcesses


import java.security.MessageDigest
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

/** Raw PCM pipe for the Windows desktop. The parent owns the recording lifetime. */
object WindowsPcm {
    data class Input(val id: String, val name: String)

    private fun captureMixers(): Map<String, Mixer.Info> = AudioSystem.getMixerInfo().mapNotNull { info ->
        val captures = runCatching { AudioSystem.getMixer(info).targetLineInfo.any {
            TargetDataLine::class.java.isAssignableFrom(it.lineClass)
        } }.getOrDefault(false)
        if (!captures) null else {
            val description = listOf(info.name, info.vendor, info.version, info.description).joinToString("\u0000")
            val id = MessageDigest.getInstance("SHA-256").digest(description.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            "mic-$id" to info
        }
    }.groupBy({ it.first }, { it.second }).mapNotNull { (id, matching) ->
        matching.singleOrNull()?.let { id to it }
    }.toMap()

    internal fun inputs(): List<Input> {
        val mixers = captureMixers()
        val names = mixers.values.groupingBy { it.name }.eachCount()
        return mixers.map { (id, info) ->
            Input(id, if (names.getValue(info.name) == 1) info.name else "${info.name} · ${id.takeLast(6)}")
        }
    }

    private val pcm = AudioFormat(PcmAudioProcesses.RECORD_RATE.toFloat(), 16, 1, true, false)

    private fun openInput(id: String?): TargetDataLine {
        val mixer = id?.let { key ->
            AudioSystem.getMixer(captureMixers()[key] ?: error("Selected microphone is unavailable"))
        }
        val formats = listOf(pcm) + listOf(48_000f, 44_100f, 32_000f, 16_000f, 8_000f).flatMap { rate ->
            listOf(1, 2).map { channels -> AudioFormat(rate, 16, channels, true, false) }
        }.filterNot { it.matches(pcm) }
        for (format in formats) {
            val info = DataLine.Info(TargetDataLine::class.java, format)
            if (mixer?.isLineSupported(info) == false || !AudioSystem.isConversionSupported(pcm, format)) continue
            val line = try {
                if (mixer == null) AudioSystem.getTargetDataLine(format) else mixer.getLine(info) as TargetDataLine
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: LineUnavailableException) {
                continue
            }
            try {
                line.open(format)
                line.start()
                return line
            } catch (error: Exception) {
                line.close()
                if (error !is IllegalArgumentException && error !is LineUnavailableException) throw error
            }
        }
        error("Could not open the microphone")
    }

    // PcmAudioProcesses keeps the child's stdin pipe open for the recording lifetime.
    // EOF also works if the parent dies while the audio driver is blocked in read().
    internal fun recordWhileOwned(capture: () -> Unit) {
        kotlin.concurrent.thread(isDaemon = true, name = "recording-owner") {
            try {
                while (System.`in`.read() != -1) { /* The pipe carries lifetime only. */ }
            } finally {
                kotlin.system.exitProcess(0)
            }
        }
        capture()
    }

    @JvmStatic fun main(args: Array<String>) {
        val chunk = ByteArray(640)
        when (args.firstOrNull()) {
            "record" -> recordWhileOwned {
                require(args.size <= 2)
                openInput(args.getOrNull(1)).use { line ->
                    val raw = AudioInputStream(line)
                    val input = if (line.format.matches(pcm)) raw else AudioSystem.getAudioInputStream(pcm, raw)
                    input.use {
                        while (true) {
                            val count = it.read(chunk)
                            if (count < 0) break
                            if (count > 0) System.out.write(chunk, 0, count)
                            if (System.out.checkError()) break
                        }
                    }
                }
            }
            "play" -> {
                require(args.size == 1)
                val format = AudioFormat(PcmAudioProcesses.PLAY_RATE.toFloat(), 16, 1, true, false)
                AudioSystem.getSourceDataLine(format).use { line ->
                    line.open(format)
                    line.start()
                    javax.sound.sampled.AudioInputStream(System.`in`, format, AudioSystem.NOT_SPECIFIED.toLong()).use { input ->
                        while (true) {
                            val count = input.read(chunk)
                            if (count < 0) break
                            if (count > 0) line.write(chunk, 0, count)
                        }
                    }
                    line.drain()
                }
            }
            else -> error("Unknown audio mode")
        }
    }
}
