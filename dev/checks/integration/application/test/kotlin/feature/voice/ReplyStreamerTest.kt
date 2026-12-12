package com.mindtravel.reduction.checks.application.feature.voice

import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.StreamingSpeech

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReplyStreamerTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(10)

    private class Synth : AudioGateway {
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)

        override fun transcribe(apiKey: String, wav: ByteArray): String = ""

        override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
            if (text.contains("旧")) {
                oldStarted.countDown()
                releaseOld.await(5, TimeUnit.SECONDS)
                return ByteArray(1200)
            }
            return ByteArray(2400)
        }
    }

    private class Output : SpeechOutput {
        @Volatile
        private var session = 0L
        val oldSendEntered = CountDownLatch(1)
        val releaseOldSend = CountDownLatch(1)
        val newAccepted = CountDownLatch(1)
        val accepted = Collections.synchronizedList(ArrayList<Pair<Long, Int>>())
        @Volatile
        var rejectedOld = false

        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            session++
            return session
        }

        override suspend fun send(pcm: ByteArray, token: Long): Boolean {
            if (pcm.size == 1200) {
                oldSendEntered.countDown()
                releaseOldSend.await(5, TimeUnit.SECONDS)
            }
            if (token != session) {
                if (pcm.size == 1200) rejectedOld = true
                return false
            }
            accepted += token to pcm.size
            if (pcm.size == 2400) newAccepted.countDown()
            return true
        }

        override fun finish(token: Long) = Unit

        override fun stop() {
            session++
        }
    }

    @Test
    fun anOlderPieceCannotBePlayedAfterANewerStretchBegins() {
        val dir = Files.createTempDirectory("streamer").toFile()
        val synth = Synth()
        val output = Output()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val streamer = ReplyStreamer(TtsSynthesizer(synth, TtsCache(dir)), output, scope)
        val events = object : ReplyStreamer.Events {
            override fun onStart() = Unit
            override fun onDone() = Unit
            override fun onError(message: String) = Unit
        }
        try {
            streamer.start("key", "stella", events)
            streamer.push("旧句子拖长一点。")
            streamer.finish()
            synth.releaseOld.countDown() // This test blocks at the player, after synthesis.
            assertTrue("the old piece reached the player", output.oldSendEntered.await(3, TimeUnit.SECONDS))

            streamer.stop()
            streamer.start("key", "stella", events)
            streamer.push("新句子拖长一点。")
            streamer.finish()
            assertTrue("the new piece was played", output.newAccepted.await(3, TimeUnit.SECONDS))

            output.releaseOldSend.countDown()
            synth.releaseOld.countDown()
            Thread.sleep(200)

            assertTrue("the stale piece was refused", output.rejectedOld)
            assertEquals(listOf(2400), output.accepted.map { it.second })
            assertFalse("nothing else was accepted", output.accepted.any { it.second == 1200 })
        } finally {
            output.releaseOldSend.countDown()
            synth.releaseOld.countDown()
            streamer.stop()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
    private class NoSynthesis : AudioGateway {
        @Volatile var called = false
        override fun transcribe(apiKey: String, wav: ByteArray): String = ""
        override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
            called = true
            throw AssertionError("the whole-sentence synthesiser must not be used on the realtime chain")
        }
    }

    @Test
    fun theRealtimeChainSpeaksThroughTheStreamingProviderAndStopsAtTheSameSwitch() {
        val dir = Files.createTempDirectory("streamer-realtime").toFile()
        val synth = NoSynthesis()
        val output = Output()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val spoken = Collections.synchronizedList(ArrayList<String>())
        val finished = CountDownLatch(1)
        val streaming = object : StreamingSpeech {
            override suspend fun speak(text: String, emit: suspend (ByteArray) -> Boolean): Boolean {
                spoken += text
                return emit(ByteArray(480))
            }
            override fun finish() = finished.countDown()
            override fun stop() = Unit
        }
        val streamer = ReplyStreamer(TtsSynthesizer(synth, TtsCache(dir)), output, scope,
            streaming = streaming, streamingActive = { true })
        val events = object : ReplyStreamer.Events {
            override fun onStart() = Unit
            override fun onDone() = Unit
            override fun onError(message: String) = Unit
        }
        try {
            streamer.start("key", "stella", events)
            streamer.push("实时句子。")
            streamer.finish()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (output.accepted.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("a realtime piece reached the player", output.accepted.isNotEmpty())
            assertEquals(480, output.accepted.single().second)
            assertEquals(listOf("实时句子。"), spoken)
            assertTrue("the streaming provider was closed", finished.await(3, TimeUnit.SECONDS))
            assertFalse("the gateway was bypassed", synth.called)
        } finally {
            streamer.stop()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

}
