package com.mindtravel.reduction.checks.desktopwindows.capture

import com.mindtravel.reduction.app.desktophost.http.PageLink
import com.mindtravel.reduction.app.desktophost.capture.PageSpeech

import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal fun verifyPageSpeechDiagnostics() {
    val speech = PageSpeech(PageLink()) { it() }
    val facts = mutableListOf<SpeechPlaybackFact>()
    var businessDone = false
    val session = speech.start({}, { businessDone = true })
    speech.observePlayback(session, facts::add)
    runBlocking { check(speech.send(byteArrayOf(1, 0), session)) }
    speech.finish(session)
    speech.played(session)
    check(businessDone && facts.none { it.observed }) { "Duration callback cannot prove resource playback" }
    val fact = JSONObject().put("playbackGeneration", speech.playbackGeneration).put("session", session)
        .put("kind", "completed").put("sourceCount", 1).put("endedCount", 1).put("observation", "audio_buffer_source_onended")
    check(!speech.observed(JSONObject(fact.toString()).put("playbackGeneration", "old-generation")))
    check(runCatching { speech.observed(JSONObject(fact.toString()).put("endedCount", 0)) }.isFailure)
    check(runCatching { speech.observed(JSONObject(fact.toString()).put("sourceCount", 0).put("endedCount", 0)) }.isFailure)
    check(speech.observed(fact))
    check(facts.count { it.observed } == 1)
    check(speech.observed(fact))
    check(facts.count { it.observed } == 1) { "Lost acknowledgement must not duplicate the observation" }
    check(!speech.observed(JSONObject(fact.toString()).put("kind", "stopped")))
    val cancelled = speech.start({}, {})
    speech.observePlayback(cancelled, facts::add)
    runBlocking { check(speech.send(byteArrayOf(2, 0), cancelled)) }
    speech.stop()
    check(facts.last().kind == "stopped" && !facts.last().observed)
    check(speech.observed(JSONObject(fact.toString()).put("session", cancelled).put("kind", "stopped")))
    check(facts.last().observed && facts.last().kind == "stopped")
}
