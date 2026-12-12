package com.mindtravel.reduction.plugin.standard.voice.model

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Synthesised speech kept in [dir], so the same words are not paid for twice. */
class TtsCache(private val dir: File) {

    companion object {
        private const val MAX_BYTES = 50L * 1024 * 1024
        private const val TRIM_TO_BYTES = 40L * 1024 * 1024
        private val CACHE_NAME = Regex("""[0-9a-f]{64}\.pcm(?:\.tmp)?""")
    }

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun get(voice: String, text: String): ByteArray? {
        val file = File(dir, key(voice, text))
        if (!file.exists()) return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
        if (bytes != null) file.setLastModified(System.currentTimeMillis())
        return bytes
    }

    @Synchronized
    fun put(voice: String, text: String, pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val file = File(dir, key(voice, text))
        val tmp = File(dir, file.name + ".tmp")
        runCatching {
            tmp.writeBytes(pcm)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
        trim()
    }

    @Synchronized
    fun clear(): Long {
        if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return 0L
        val files = cacheFiles() ?: throw IOException("无法读取朗读缓存目录")
        var removed = 0L
        var failure: IOException? = null
        for (file in files) {
            val length = file.length()
            try {
                if (Files.deleteIfExists(file.toPath())) removed += length
            } catch (error: IOException) {
                failure = error
            }
        }
        failure?.let { throw it }
        return removed
    }

    @Synchronized
    fun size(): Long {
        return cacheFiles()?.sumOf { it.length() } ?: 0L
    }

    private fun cacheFiles() = dir.listFiles { file ->
        CACHE_NAME.matches(file.name) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    private fun trim() {
        var total = size()
        if (total <= MAX_BYTES) return
        val files = cacheFiles()?.sortedBy { it.lastModified() } ?: return
        for (file in files) {
            if (total <= TRIM_TO_BYTES) break
            val length = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= length
            }
        }
    }

    private fun key(voice: String, text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(voice.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(text.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".pcm"
    }
}
