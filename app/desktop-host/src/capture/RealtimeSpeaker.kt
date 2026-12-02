package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimePlaybackClock
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

/** Uses the mixer's frame counter for interruption and drain for completion. */
internal class RealtimeSpeaker(private val callbacks: Executor, private val failed: () -> Unit) : SpeechOutput, RealtimePlaybackClock {
    private class Playback(val line: SourceDataLine) {
        val queue = ArrayBlockingQueue<ByteArray>(256)
        val bytes = AtomicInteger()
        @Volatile var finalFrames: Long? = null
    }
    private val format = AudioFormat(24000f,16,1,true,false)
    private var token = 0L
    @Volatile private var active: Playback? = null
    override fun playedFrames(token: Long) = active?.takeIf { token == this.token }?.let { it.finalFrames ?: it.line.longFramePosition }
    override fun start(onStart: () -> Unit,onDone: () -> Unit): Long {
        stop()
        val line = AudioSystem.getSourceDataLine(format)
        try { line.open(format); line.start() } catch (e: Exception) { line.close(); throw e }
        val playback = Playback(line)
        active = playback
        val id = ++token
        kotlin.concurrent.thread(isDaemon=true,name="realtime-speaker") {
            try {
                var first = true
                while (active === playback) {
                    val chunk = playback.queue.take()
                    if (chunk.isEmpty()) break
                    var at = 0
                    while (at < chunk.size && active === playback) {
                        val wrote = line.write(chunk,at,chunk.size-at)
                        check(wrote > 0)
                        at += wrote
                    }
                    playback.bytes.addAndGet(-chunk.size)
                    if (first) { first = false; callbacks.execute { if (active === playback) onStart() } }
                }
                if (active === playback) {
                    line.drain()
                    playback.finalFrames = line.longFramePosition
                    callbacks.execute { if (active === playback) onDone() }
                }
            } catch (e: Exception) {
                callbacks.execute { if (active === playback) failed() }
            } finally { line.close() }
        }
        return id
    }
    override suspend fun send(pcm: ByteArray, token: Long): Boolean {
        val playback = active ?: return false
        if (token != this.token || pcm.isEmpty() || pcm.size % 2 != 0) return false
        return playback.bytes.addAndGet(pcm.size) <= 48000 * 4 && playback.queue.offer(pcm)
    }
    override fun finish(token: Long) {
        if (this.token == token && active?.queue?.offer(ByteArray(0)) == false) failed()
    }
    override fun stop() {
        val playback = active ?: return
        active = null
        playback.queue.clear()
        playback.queue.offer(ByteArray(0))
        playback.line.stop()
        playback.line.flush()
        playback.line.close()
    }
}
