package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import java.util.UUID

/** The foreground service owns the microphone only until release. The talk survives through ASR. */
internal class PetTalk(val id: String, private val hold: Boolean) {
    enum class Phase { STARTING, SPEAKING, RECOGNIZING, IDLE }

    var phase = Phase.STARTING
        private set
    private var destination: HoldIntent? = null
    val holding get() = hold && (phase == Phase.STARTING || phase == Phase.SPEAKING)

    fun started(session: String): Boolean {
        if (session != id || phase != Phase.STARTING) return false
        phase = Phase.SPEAKING
        return true
    }

    fun failed(session: String): Boolean {
        if (session != id || phase == Phase.IDLE) return false
        phase = Phase.IDLE
        return true
    }

    fun stop(choice: HoldIntent): Boolean {
        if (phase == Phase.STARTING || choice == HoldIntent.CANCEL) {
            phase = Phase.IDLE
            return false
        }
        if (phase != Phase.SPEAKING) return false
        destination = choice
        phase = Phase.RECOGNIZING
        return true
    }

    fun destinationFor(resultId: String): HoldIntent? {
        if (id != resultId || phase != Phase.RECOGNIZING) return null
        phase = Phase.IDLE
        return destination
    }
}

/** Main-thread consent, frame and teardown callbacks share a single pending request. */
internal class PetScreen {
    private class Request(val voice: NativeEvent.AsrResult?, val token: String = UUID.randomUUID().toString())
    private var request: Request? = null
    val pending get() = request != null

    fun begin(voice: NativeEvent.AsrResult?): String {
        check(!pending)
        return Request(voice).also { request = it }.token
    }

    fun matches(token: String?) = token != null && request?.token == token

    fun finish(token: String?): Boolean {
        if (!matches(token)) return false
        request = null
        return true
    }

    fun deliver(token: String?, send: (NativeEvent.AsrResult?) -> Boolean): Boolean {
        val voice = request?.voice
        return finish(token) && send(voice)
    }
}
