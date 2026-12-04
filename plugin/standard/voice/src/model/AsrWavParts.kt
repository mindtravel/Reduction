package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.data.files.media.WavPcm

/** Split only the provider requests. The capture and its archive retain the complete WAV. */
fun asrWavParts(original: ByteArray, maxSeconds: Int): Sequence<ByteArray> = sequence {
    require(maxSeconds > 0)
    val pcm = WavPcm.parse(original)
    val limit = pcm.sampleRate.toLong() * maxSeconds
    if (pcm.frames <= limit) {
        yield(original)
        return@sequence
    }
    val parts = ((pcm.frames + limit - 1) / limit).toInt()
    val frameBytes = 2 * pcm.channels
    var from = 0
    for (remaining in parts downTo 1) {
        val end = if (remaining == 1) pcm.frames else {
            val middle = from + (pcm.frames - from) / remaining
            val radius = pcm.sampleRate / 2
            val earliest = maxOf(from.toLong() + 1, middle.toLong() - radius, pcm.frames - (remaining - 1) * limit).toInt()
            val latest = minOf(from + limit, middle.toLong() + radius, pcm.frames.toLong() - remaining + 1).toInt()
            pcm.quietCut(earliest, latest, middle)
        }
        yield(WavEncoder.encodeRange(pcm.data, pcm.sampleRate, pcm.channels, from * frameBytes, end * frameBytes))
        from = end
    }
}

// Prefer a quiet 20 ms window close to the balanced cut. Equal energies favour the midpoint.
private fun WavPcm.quietCut(first: Int, last: Int, middle: Int): Int {
    val window = maxOf(1,sampleRate / 50)
    var best = middle.coerceIn(first,last)
    var bestEnergy = Long.MAX_VALUE
    for (start in first..(last-window) step window) {
        var energy = 0L
        for (i in start*channels until (start+window)*channels) {
            val sample = (data[i*2].toInt() and 255) or (data[i*2+1].toInt() shl 8)
            energy += kotlin.math.abs(sample)
        }
        val cut = start + window/2
        if (energy < bestEnergy || energy == bestEnergy && kotlin.math.abs(cut-middle) < kotlin.math.abs(best-middle)) {
            best = cut
            bestEnergy = energy
        }
    }
    return best
}
