package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.config.SettingsGateway

import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** The cue vocabulary now lives with the other speech contracts. */
typealias Cue = com.mindtravel.reduction.runtime.api.audio.Cue

/**
 * The cues as sound, ready before they are needed — they are what is heard when the
 * network is down, so they cannot depend on it. Each is synthesised once per voice, in
 * the background, and kept; until then, and whenever that is impossible, the recording
 * bundled with the app is played. All are as loud as the speech around them.
 */
class SpokenCues(
    private val settingsRepository: SettingsGateway,
    private val synthesizer: TtsSynthesizer,
    bundled: Map<Cue, ByteArray>,
    private val sampleRate: Int,
    private val scope: CoroutineScope
) {
    private val bundled = bundled.mapValues { Loudness.leveled(it.value) }
    private val spoken = ConcurrentHashMap<String, ByteArray>()
    private val asked = ConcurrentHashMap.newKeySet<String>()

    /** What to play now. Never waits, never fails. */
    fun sound(cue: Cue): ByteArray {
        val voice = settingsRepository.load().voice
        val handle = settingsRepository.audioHandle("tts")
        return spoken[key("$handle/$voice", cue)] ?: bundled.getValue(cue).also { prepare() }
    }

    /** Gets every cue ready in the current voice, if it is not already. */
    fun prepare() {
        val settings = settingsRepository.load()
        val voice = settings.voice
        val handle = settingsRepository.audioHandle("tts")
        if (voice == "android-system" || handle.isBlank()) return
        for (cue in Cue.entries) {
            val key = key("$handle/$voice", cue)
            if (spoken.containsKey(key) || !asked.add(key)) continue
            scope.launch(Dispatchers.IO) {
                try {
                    val pcm = Loudness.trimmed(synthesizer.synthesize(handle, voice, cue.text), sampleRate)
                    val millis = pcm.size / 2 * 1000L / sampleRate
                    check(millis in MIN_MS..(MS_PER_CHAR * cue.text.length)) { "it came out ${millis}ms long" }
                    spoken[key] = Loudness.leveled(pcm)
                    Logs.add("Cue ${cue.name} ready in voice=$voice ${millis}ms")
                } catch (t: Throwable) {
                    Logs.add("Cue ${cue.name} not synthesised for voice=$voice: ${t.message}")
                    asked.remove(key)
                }
            }
        }
    }

    private fun key(voice: String, cue: Cue) = "$voice/${cue.name}"

    private companion object {
        /** Outside these bounds it is not the words that were asked for. */
        const val MIN_MS = 200L
        const val MS_PER_CHAR = 450L
    }
}
