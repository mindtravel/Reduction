package com.mindtravel.reduction.plugin.standard.voice.realtime

/** User controls shared by duplex voice providers. The provider owns its wire protocol. */
interface RealtimeVoiceSession : AutoCloseable {
    val isReady: Boolean
    val isFailed: Boolean get() = false
    fun connect()
    fun beginTurn(turnId: String): Boolean
    fun finishTurn(turnId: String)
    fun cancelTurn(turnId: String)
    fun interrupt()
}

fun interface RealtimePlaybackClock {
    fun playedFrames(token: Long): Long?
}

data class RealtimeModel(val providerId: String, val modelId: String) {
    init { require(providerId.isNotBlank() && modelId.isNotBlank()) }
}

/** One configured entry in the voice picker. Credentials and device handles stay in the factory. */
class RealtimeVoiceBinding(
    val model: RealtimeModel,
    val displayName: String,
    val createSession: (credential: String?) -> RealtimeVoiceSession
) {
    init { require(displayName.isNotBlank()) }
}

/** Selection is applied when opening a session. Each returned session owns its subsequent turns. */
class RealtimeVoiceCatalog(entries: List<RealtimeVoiceBinding>) {
    private val bindings = entries.associateBy { it.model }
    init { require(bindings.size == entries.size) { "Duplicate realtime model binding" } }

    val models: Map<RealtimeModel, String> get() = bindings.mapValues { it.value.displayName }

    fun open(model: RealtimeModel, credential: String? = null): RealtimeVoiceSession {
        val session = requireNotNull(bindings[model]) { "Realtime model is unavailable" }.createSession(credential)
        try {
            session.connect()
        } catch (error: Exception) {
            runCatching { session.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        return session
    }
}

/** Owned by a single conversation on its serial executor. Null selects the existing ASR/TTS path. */
class VoiceModelSelection(private val catalog: RealtimeVoiceCatalog) : AutoCloseable {
    val models get() = catalog.models
    var selected: RealtimeModel? = null
        private set
    private var activeModel: RealtimeModel? = null
    private var active: RealtimeVoiceSession? = null

    fun select(model: RealtimeModel?) {
        require(model == null || model in models) { "Realtime model is unavailable" }
        selected = model
    }

    /** Call at a conversation turn boundary. Changing the picker never interrupts an ongoing turn. */
    fun sessionForNextTurn(credential: String? = null): RealtimeVoiceSession? {
        if (selected == activeModel) return active
        active?.close()
        active = null
        activeModel = null
        val next = selected ?: return null
        return catalog.open(next,credential).also { active = it; activeModel = next }
    }

    override fun close() {
        active?.close()
        active = null
        activeModel = null
        selected = null
    }
}
