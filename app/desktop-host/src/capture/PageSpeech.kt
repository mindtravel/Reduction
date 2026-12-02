package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.app.desktophost.http.PageLink
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class PageSpeech(private val page: PageLink, private val onMain: (() -> Unit) -> Unit) : SpeechOutput,
    com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFacts {
    private val sessions = AtomicLong()
    private val ending = ConcurrentHashMap<Long, () -> Unit>()
    private val playbackObservers = ConcurrentHashMap<Long, (com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact) -> Unit>()
    private val playbackSourceCounts = ConcurrentHashMap<Long, Int>()
    val playbackGeneration: String = java.util.UUID.randomUUID().toString()
    private val playbackReceipts = ConcurrentHashMap<Long, String>()

    override fun observePlayback(token: Long, observer: (com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact) -> Unit) {
        if (token > 0 && token <= sessions.get()) playbackObservers[token] = observer
    }

    @Synchronized fun observed(value: JSONObject): Boolean {
        if (value.getString("playbackGeneration") != playbackGeneration) return false
        val session = value.getLong("session")
        val kind = value.getString("kind")
        require(kind in setOf("completed", "stopped", "failed"))
        val sources = value.getInt("sourceCount")
        val ended = value.getInt("endedCount")
        require(sources >= 0 && ended >= 0 && ended <= sources)
        val basis = value.getString("observation")
        require(basis in setOf("audio_buffer_source_onended", "empty_audio_queue"))
        require(kind == "failed" || sources == ended)
        require(basis != "empty_audio_queue" || sources == 0)
        val signature = "$kind/$sources/$ended/$basis"
        playbackReceipts[session]?.let { return it == signature }
        val observer = playbackObservers[session] ?: return false
        val sent = playbackSourceCounts[session] ?: return false
        require(if (kind == "failed") sources <= sent else sources == sent)
        if (!playbackObservers.remove(session, observer)) return false
        playbackSourceCounts.remove(session)
        playbackReceipts[session] = signature
        observer(com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact(kind, true, JSONObject(value.toString())
            .put("boundary", "browser_audio_resource")))
        return true
    }

    @Volatile
    private var current = 0L

    @Volatile
    private var started = false
    private var onStart: () -> Unit = {}

    @Synchronized override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        stop()
        val session = sessions.incrementAndGet()
        current = session
        started = false
        this.onStart = onStart
        ending[session] = onDone
        playbackSourceCounts[session] = 0
        return session
    }

    override suspend fun send(pcm: ByteArray, token: Long): Boolean = synchronized(this) {
        if (token == 0L || token != current) return@synchronized false
        play(token, pcm)
        if (!started) {
            started = true
            onMain { if (token == current) onStart() }
        }
        true
    }

    @Synchronized override fun finish(token: Long) {
        if (token == 0L || token != current) return
        page.audioEnd(token, playbackGeneration)
    }

    @Synchronized override fun stop() {
        if (current != 0L) {
            playbackObservers[current]?.invoke(com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact("stopped", false,
                JSONObject().put("session", current).put("observation", "stop_requested")))
            ending.remove(current)
            page.audioStop(current, playbackGeneration)
        }
        current = 0L
    }

    /** A sound on its own, such as a cue: played after whatever is already sounding. */
    @Synchronized fun play(session: Long, pcm: ByteArray) {
        if (pcm.size >= 2) playbackSourceCounts.computeIfPresent(session) { _, count -> count + 1 }
        page.audio(session, pcm, playbackGeneration)
    }

    /** The page has played everything of [session]. */
    fun played(session: Long) {
        val done = ending.remove(session) ?: return
        playbackObservers[session]?.invoke(com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact("completed", false,
            JSONObject().put("session", session).put("observation", "legacy_page_duration_timer")))
        onMain {
            synchronized(this) {
                if (session == current) { current = 0L; done() }
            }
        }
    }
}
