package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import java.util.UUID

/** The foreground service owns the microphone only until release. The talk survives through ASR. */
internal class PetTalk(val id: String, private val haptic: (PetHaptic) -> Unit = {}) {
    enum class Phase { STARTING, SPEAKING, RECOGNIZING, IDLE }

    var phase = Phase.STARTING
        private set
    private var destination: HoldIntent? = null
    val holding get() = phase == Phase.STARTING || phase == Phase.SPEAKING

    fun started(session: String): Boolean {
        if (session != id || phase != Phase.STARTING) return false
        phase = Phase.SPEAKING
        haptic(PetHaptic.RECORDING_START)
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

internal fun deliverPetResult(result: NativeEvent.AsrResult, destination: HoldIntent,
                              send: (NativeEvent.AsrResult) -> Boolean,
                              capture: (NativeEvent.AsrResult) -> Unit,
                              tidy: (String) -> Unit,
                              fail: (String) -> Unit) {
    when {
        // 附图不以识别出文字为前提：没识别到文字时只发截图。
        destination == HoldIntent.SCREEN ->
            capture(if (result.ok && result.text.isNotBlank()) result else NativeEvent.AsrResult(result.id, true, ""))
        !result.ok || result.text.isBlank() -> fail(result.text.ifBlank { "没有识别到内容" })
        destination == HoldIntent.TIDY -> tidy(result.text)
        else -> if (!send(result)) fail("发送失败")
    }
}

/** Dictation keeps one live result; starting another round makes the older callback stale. */
internal class PetDictation(
    private val tidy: (String, (Result<String>) -> Unit) -> Unit,
    private val copy: (String) -> Unit,
    private val show: (String) -> Unit
) {
    enum class Phase { IDLE, TIDYING }

    var phase = Phase.IDLE
        private set
    var copied: String? = null
        private set
    var shown: String? = null
        private set
    private var generation = 0L

    fun start(text: String) {
        val token = ++generation
        phase = Phase.TIDYING
        notice("整理中…")
        tidy(text) { result -> finish(token, text, result) }
    }

    fun cancel() {
        generation++
        phase = Phase.IDLE
    }

    private fun finish(token: Long, original: String, result: Result<String>) {
        if (token != generation) return
        val written = result.getOrNull()?.trim().orEmpty()
        val delivered = written.ifBlank { original }
        phase = Phase.IDLE
        copied = delivered
        copy(delivered)
        notice(if (written.isNotBlank()) "$delivered · 已复制" else "$delivered · 已复制原文")
    }

    private fun notice(text: String) {
        shown = text
        show(text)
    }
}

/** Main-thread consent, frame and teardown callbacks share a single pending request. */
internal class PetScreen {
    private class Request(val voice: NativeEvent.AsrResult, val token: String = UUID.randomUUID().toString())
    private var request: Request? = null
    val pending get() = request != null

    fun begin(voice: NativeEvent.AsrResult): String {
        check(!pending)
        return Request(voice).also { request = it }.token
    }

    fun matches(token: String?) = token != null && request?.token == token

    fun finish(token: String?): Boolean {
        if (!matches(token)) return false
        request = null
        return true
    }

    fun deliver(token: String?, send: (NativeEvent.AsrResult) -> Boolean): Boolean {
        val voice = request?.voice ?: return false
        return finish(token) && send(voice)
    }
}
