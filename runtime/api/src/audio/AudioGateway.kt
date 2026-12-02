package com.mindtravel.reduction.core.audio

interface AudioGateway {
    fun cacheScope(handle: String): String = ""
    fun transcribe(apiKey: String, wav: ByteArray): String
    fun synthesize(apiKey: String, text: String, voice: String): ByteArray
}
