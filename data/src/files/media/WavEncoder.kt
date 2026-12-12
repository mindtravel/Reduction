package com.mindtravel.reduction.data.files.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavEncoder {
    const val SAMPLE_RATE = 16_000

    fun pcm16ToWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray =
        encodeRange(pcm, sampleRate, 1, 0, pcm.size)

    fun encodeRange(pcm: ByteArray, rate: Int, channels: Int, from: Int, until: Int): ByteArray {
        val size = until - from
        val frameBytes = channels * 2
        require(from >= 0 && until <= pcm.size && size > 0 && size % frameBytes == 0)
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + size)
            put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(channels.toShort())
            putInt(rate); putInt(rate * frameBytes); putShort(frameBytes.toShort()); putShort(16)
            put("data".toByteArray()); putInt(size); put(pcm, from, size)
        }.array()
    }
}
