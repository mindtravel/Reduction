package com.mindtravel.reduction.plugin.device.desktopcapture

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A process handle is retained until exit is verified, including cancellation during device startup. */
class ProcessCaptureRecording(private val process: Process, private val onBytes: ((ByteArray) -> Unit)? = null) : CaptureRecording {
    private val buffer = ByteArrayOutputStream()
    private val awake = CountDownLatch(1)
    @Volatile private var overflow = false
    private var released = false
    private val reader = Thread({
        try {
            val chunk = ByteArray(3200)
            while (true) {
                val count = process.inputStream.read(chunk)
                if (count < 0) break
                synchronized(buffer) {
                    if (buffer.size() + count > CaptureCoordinator.MAX_AUDIO_BYTES - 44) {
                        overflow = true
                        runCatching { process.outputStream.close() }
                        process.destroyForcibly()
                    } else if (!overflow) buffer.write(chunk,0,count)
                }
                if (!overflow && count > 0) onBytes?.invoke(chunk.copyOf(count))
                awake.countDown()
                if (overflow) break
            }
        } catch (_: java.io.IOException) {
            // Interrupted pipes are verified through the process handle below.
        } finally { awake.countDown() }
    }, "reduction-microphone").apply { isDaemon = true; start() }

    override fun awaitReady(): Boolean = awake.await(2500, TimeUnit.MILLISECONDS) &&
        process.isAlive && synchronized(buffer) { buffer.size() > 0 }

    @Synchronized override fun release(): ByteArray? {
        check(!released) { "Capture resource has already been released" }
        runCatching { process.outputStream.close() }
        if (!process.waitFor(500,TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            check(process.waitFor(1500,TimeUnit.MILLISECONDS)) { "Recording process exit is unconfirmed" }
        }
        reader.join(200)
        check(!process.isAlive && !reader.isAlive) { "Recording process or reader remains alive" }
        released = true
        val pcm = synchronized(buffer) { buffer.toByteArray() }
        if (overflow || pcm.size < SystemAudio.RECORD_RATE / 5 * 2) return null
        val out = ByteArrayOutputStream(44+pcm.size)
        fun le32(v: Int) = out.write(byteArrayOf(v.toByte(),(v shr 8).toByte(),(v shr 16).toByte(),(v shr 24).toByte()))
        fun le16(v: Int) = out.write(byteArrayOf(v.toByte(),(v shr 8).toByte()))
        out.write("RIFF".toByteArray()); le32(36+pcm.size); out.write("WAVEfmt ".toByteArray()); le32(16)
        le16(1); le16(1); le32(SystemAudio.RECORD_RATE); le32(SystemAudio.RECORD_RATE*2); le16(2); le16(16)
        out.write("data".toByteArray()); le32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    @Synchronized override fun forceRelease(): Boolean {
        if (released) return true
        runCatching { process.outputStream.close() }
        process.destroyForcibly()
        val exited = try { process.waitFor(1500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        reader.join(200)
        val confirmed = exited && !process.isAlive && !reader.isAlive
        if (confirmed) released = true
        return confirmed
    }
}
