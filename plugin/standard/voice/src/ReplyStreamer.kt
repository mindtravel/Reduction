package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFacts

import com.mindtravel.reduction.logging.diagnostics.Logs

import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.audio.SpeechVoice
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Streaming speech: reply text goes in as it is generated, audio comes out as soon
 * as the first piece is synthesised. Later pieces are synthesised ahead of playback.
 * Audio goes into the shared audio queue, so speech follows a cue instead of talking over it.
 */
class ReplyStreamer(
    private val synthesizer: TtsSynthesizer,
    private val player: SpeechOutput,
    private val scope: CoroutineScope,
    private val openNativeVoice: (suspend () -> SpeechVoice)? = null,
    private val streaming: StreamingSpeech? = null,
    private val streamingActive: () -> Boolean = { false },
    private val diagnosticLog: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current }
) {
    /** Delivered on the thread of the scope this was given. Exactly one of onDone / onError ends a session that is not stopped. */
    interface Events {
        fun onFirstAudio() {}
        fun onStart()
        fun onDone()
        fun onError(message: String)
    }

    @Volatile
    private var session = 0
    private var job: Job? = null
    private var texts: Channel<String>? = null
    private var extractor = SpeechTextExtractor()
    private var splitter = SentenceSplitter()
    private var diagnostic: SpeechDiagnostics? = null

    @Synchronized
    fun start(apiKey: String, voice: String, events: Events, speechId: String? = null,
              diagnosticContext: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null) {
        stop()
        val observed=SpeechDiagnostics(diagnosticLog(),speechId,voice,apiKey,diagnosticContext).also { diagnostic=it }
        val current = ++session
        extractor = SpeechTextExtractor()
        splitter = SentenceSplitter()
        val queue = Channel<String>(Channel.UNLIMITED)
        texts = queue
        val streamingForReply = streaming?.takeIf { streamingActive() }

        val fail = { message: String ->
            if (abort(current)) scope.launch { events.onError(message) }
        }
        val token = try { player.start(
            onStart = {
                if(player !is SpeechPlaybackFacts) observed.observation(SpeechPlaybackFact("started",false,JSONObject().put("boundary","SpeechOutput.onStart")))
                if (current == session) events.onStart()
            },
            onDone = {
                if(player !is SpeechPlaybackFacts) observed.observation(SpeechPlaybackFact("completed",false,JSONObject().put("boundary","SpeechOutput.onDone")))
                if (current == session) events.onDone()
            }
        ) } catch(error:Throwable) {
            observed.failed(error)
            observed.observation(SpeechPlaybackFact("start_failed",false,JSONObject().put("boundary","SpeechOutput.start").put("resourceState","not_observed")))
            observed.workerEnded(false)
            throw error
        }
        (player as? SpeechPlaybackFacts)?.observePlayback(token,observed::observation)
        job = scope.launch(Dispatchers.IO) {
            var native: SpeechVoice? = null
            try {
                if (voice == "android-system") native = checkNotNull(openNativeVoice) { "此设备不支持安卓原生朗读" }.invoke()
                var index = 0
                for (text in queue) {
                    if (streamingForReply != null) {
                        // The realtime chain has no whole-sentence cache: the provider gives audio
                        // pieces while it speaks, and the player hears each one as it arrives.
                        var first = true
                        val ok = streamingForReply.speak(text) { chunk ->
                            if (current != session) return@speak false
                            val accepted = player.send(chunk, token)
                            if (accepted && first) { first = false; events.onFirstAudio() }
                            accepted
                        }
                        if (!ok) { streamingForReply.stop(); return@launch }
                        Logs.add("TTS realtime piece ${index++} chars=${text.length}")
                        continue
                    }
                    // Timings go to the log: they show where a pause in speech comes from.
                    val synthStart = System.currentTimeMillis()
                    // Every piece at one loudness: the same as the cues around it.
                    val synthesis=observed.synthesis(text,voice,index)
                    var source=if(native!=null) "android_system" else "audio_provider"
                    val raw=try { native?.synthesize(text) ?: synthesizer.synthesize(apiKey, voice, text) { source=it } }
                        catch(error:Throwable) { observed.synthesisFailed(synthesis,error); throw error }
                    val pcm = Loudness.leveled(raw.copyOf())
                    val audio=observed.generated(synthesis,raw,pcm,source)
                    if (pcm.isEmpty()) continue
                    val synthMs = System.currentTimeMillis() - synthStart
                    if (current != session) return@launch
                    val queueStart = System.currentTimeMillis()
                    if (current != session) return@launch
                    val accepted=player.send(pcm, token)
                    observed.queued(index,audio,accepted)
                    if(!accepted)return@launch
                    if (index == 0) events.onFirstAudio()
                    val audioMs = pcm.size / 48L
                    Logs.add(
                        "TTS piece ${index++} chars=${text.length} synth=${synthMs}ms " +
                            "audio=${audioMs}ms waitedForPlayer=${System.currentTimeMillis() - queueStart}ms"
                    )
                }
                if (current == session) streamingForReply?.finish()
                if (current == session) player.finish(token)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                observed.failed(t)
                Logs.add("TTS synthesis failed: ${t.message}")
                fail(t.message ?: "TTS 失败")
            } finally {
                runCatching { streamingForReply?.stop() }
                try { native?.close() } catch(error:Throwable) { observed.failed(error); throw error }
                finally { observed.workerEnded(current != session) }
            }
        }.also { running -> running.invokeOnCompletion { cause -> observed.workerEnded(cause is CancellationException || current != session) } }
    }

    /** Feeds raw reply text. Markdown is allowed: what cannot be read aloud is left out. */
    @Synchronized
    fun push(text: String) {
        val queue = texts ?: return
        diagnostic?.text(text)
        for (piece in splitter.push(extractor.push(text))) queue.trySend(piece)
    }

    /** No more text is coming; the session ends after the queued audio has played. */
    @Synchronized
    fun finish() {
        val queue = texts ?: return
        val tail = extractor.finish()
        for (piece in splitter.push(tail) + splitter.finish()) queue.trySend(piece)
        queue.close()
        texts = null
    }

    /** Stops at once. No event is delivered for the stopped session. */
    @Synchronized
    fun stop() {
        val wasRunning = job != null
        if(wasRunning) diagnostic?.cancel()
        session++
        job?.cancel()
        job = null
        texts?.close()
        texts = null
        if (wasRunning) Logs.add("TTS stream stopped at ${System.currentTimeMillis()}")
        streaming?.stop()
        player.stop()
        if(wasRunning && player !is SpeechPlaybackFacts) diagnostic?.observation(SpeechPlaybackFact("stop_returned",false,JSONObject().put("boundary","SpeechOutput.stop")))
    }

    @Synchronized
    private fun abort(current: Int): Boolean {
        if (current != session) return false
        stop()
        return true
    }
}
