package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.runtime.api.audio.SpeechOutput

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFacts
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * Plays speech as it arrives: PCM pieces go into the audio queue a few at a time, so
 * speech takes its turn behind whatever is already playing.
 */
class PcmPlayer(
    context: Context,
    private val queue: AudioQueue,
    private val scope: CoroutineScope,
    private val sessions: AndroidAudioSessionCoordinator? = null
) : SpeechOutput, SpeechPlaybackFacts {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var job: Job? = null
    private var channel: Channel<ByteArray>? = null
    private var owner: Any? = null
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var focusGeneration = 0L
    @Volatile private var focusRequestId: String? = null

    @Volatile
    private var session = 0L
    private var observer: ((SpeechPlaybackFact) -> Unit)? = null
    override fun observePlayback(token: Long, observer: (SpeechPlaybackFact) -> Unit) { if(token==session)this.observer=observer }

    /** Begins a stretch of speech. [onStart] and [onDone] arrive on the main thread. */
    override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        stop()
        val current = ++session
        val audio = Channel<ByteArray>(capacity = QUEUED_AHEAD)
        val mine = Any()
        channel = audio
        owner = mine
        job = scope.launch(Dispatchers.IO) {
            val slots = Semaphore(QUEUED_AHEAD)
            val fullyPlayed=java.util.concurrent.atomic.AtomicBoolean(true)
            var pieces = 0
            for (pcm in audio) {
                if (pcm.isEmpty()) continue
                slots.acquire()
                if (current != session) return@launch
                val first = pieces++ == 0
                if (first && !requestFocus(current)) {
                    if (current == session) {
                        Logs.add("Speech not started: audio focus was not granted")
                        observer?.invoke(SpeechPlaybackFact("failed", true, JSONObject()
                            .put("boundary", "audio_focus.request").put("granted", false)))
                        withContext(Dispatchers.Main) { if (current == session) onDone() }
                    }
                    return@launch
                }
                queue.play(
                    pcm = pcm,
                    owner = mine,
                    onStart = if (first) ({ if (current == session) {
                        observer?.invoke(SpeechPlaybackFact("start_requested",false,JSONObject().put("boundary","audio_queue.before_write")))
                        onStart()
                    } }) else null,
                    onDone = { slots.release() },
                    onObserved = { result -> if(result!="played") fullyPlayed.set(false) }
                )
            }
            // Getting every slot back means everything queued has been played.
            repeat(QUEUED_AHEAD) { slots.acquire() }
            if (current == session) {
                Logs.add("Speech played pieces=$pieces")
                finishFocus()
                val observation=observer
                if(fullyPlayed.get()) observation?.invoke(SpeechPlaybackFact("completed",true,JSONObject()
                    .put("boundary","audio_queue.playback_head").put("allPiecesPlayed",true).put("pieces",pieces)))
                else queue.drop(mine) { observation?.invoke(SpeechPlaybackFact("failed",true,JSONObject()
                    .put("boundary","audio_queue.interrupted_owner_released").put("allPiecesPlayed",false).put("ownerReleased",true))) }
                withContext(Dispatchers.Main) { if (current == session) onDone() }
            }
        }
        return current
    }

    /** Hands over PCM, waiting while enough is already queued. Returns false once playback has stopped. */
    override suspend fun send(pcm: ByteArray, token: Long): Boolean {
        if (token != session) return false
        val audio = channel ?: return false
        return try {
            audio.send(pcm)
            token == session
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            false
        }
    }

    /** No more PCM is coming; onDone follows when what was sent has been played. */
    override fun finish(token: Long) {
        if (token == session) channel?.close()
    }

    /** Silences the speech now. No callback follows. */
    override fun stop() {
        val observation=observer
        observer=null
        if (owner != null) Logs.add("Speech stopped by the app")
        session++
        job?.cancel()
        job = null
        channel?.close()
        channel = null
        val prior=owner
        if(prior!=null) queue.drop(prior) { observation?.invoke(SpeechPlaybackFact("stopped",true,JSONObject()
            .put("boundary","audio_queue.owner_drop_completed").put("ownerReleased",true))) }
        else observation?.invoke(SpeechPlaybackFact("stopped",true,JSONObject().put("boundary","audio_queue.no_owner")))
        owner = null
        finishFocus()
    }

    private fun requestFocus(generation: Long): Boolean {
        val existing = focusRequest
        if (existing != null) return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                Logs.add("Speech audio focus change=$change")
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    sessions?.outputFocusLost(generation)
                }
            }
            .build()
        val requestId = "speech-$generation"
        focusRequest = request
        focusGeneration = generation
        focusRequestId = requestId
        fun actual(): Boolean = runCatching {
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        if (sessions == null) return actual()
        val handler = object : AndroidAudioSessionCoordinator.OwnerHandler {
            override fun open(intent: com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent): AndroidAudioSessionCoordinator.AcquireOutcome =
                if (actual()) AndroidAudioSessionCoordinator.AcquireOutcome.Acquired("focus-$requestId")
                else AndroidAudioSessionCoordinator.AcquireOutcome.Rejected(
                    com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Blocker.OUTPUT_FOCUS_LOST)
            override fun close(generation: Long, handle: String?) { if (focusGeneration == generation) abandonFocus() }
            override fun stopPlayback(owner: com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner) = stop()
        }
        val granted = sessions.requestOutput(
            com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent(
                com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner.SPEECH,
                requestId, generation, "media", resumable = false), handler = handler)
        if (!granted) abandonFocus()
        return granted
    }

    /** Normal end: release the output lease without replaying anything. */
    private fun finishFocus() {
        val generation = focusGeneration
        sessions?.outputFinished(generation)
        // A focus loss already moved the lease to Releasing; confirm the actual abandonment.
        sessions?.releaseObserved(
            com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Resource.OUTPUT, generation)
        abandonFocus()
    }

    private fun abandonFocus() {
        focusRequest?.let { request -> runCatching { audioManager.abandonAudioFocusRequest(request) } }
        focusRequest = null
        focusRequestId = null
    }

    private companion object {
        /** Pieces handed to the queue ahead of the one playing. */
        const val QUEUED_AHEAD = 3
    }
}
