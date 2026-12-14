package com.mindtravel.reduction.checks.application.feature.voice

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController

import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFacts
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SpeechDiagnosticsTest {
    @get:Rule val temporary=TemporaryFolder()
    private class Output : SpeechOutput, SpeechPlaybackFacts {
        private var token=0L
        private var done:()->Unit={}
        var observer:((SpeechPlaybackFact)->Unit)?=null
        val finishRequested=CountDownLatch(1)
        var bytes:ByteArray?=null
        var started:()->Unit={}
        override fun start(onStart:()->Unit,onDone:()->Unit):Long { started=onStart;done=onDone;return ++token }
        override suspend fun send(pcm:ByteArray,token:Long):Boolean { bytes=pcm.copyOf();return true }
        override fun finish(token:Long) { finishRequested.countDown() }
        override fun stop() { token++ }
        override fun observePlayback(token:Long,observer:(SpeechPlaybackFact)->Unit) { this.observer=observer }
        fun fact(kind:String,observed:Boolean) { observer?.invoke(SpeechPlaybackFact(kind,observed,JSONObject().put("boundary","fixture_resource_receipt"))) }
        fun completed() { fact("completed",true);done() }
    }
    private val callbacks=object:ReplyStreamer.Events { override fun onStart(){};override fun onDone(){};override fun onError(message:String){} }
    private fun rows(log:DiagnosticLog)=log.traceIds().flatMap { id -> log.readTrace(id).let { events ->
        (0 until events.length()).map { i -> events.getJSONObject(i).let { it to JSONObject(log.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8)) } }
    } }
    private fun api(generate:()->ByteArray)=object:AudioGateway {
        override fun transcribe(apiKey:String,wav:ByteArray)=""
        override fun synthesize(apiKey:String,text:String,voice:String)=generate()
    }
    private fun awaitJobs(scope:CoroutineScope)=runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
    @Test fun playbackIdentitySurvivesLateCallbacksButNotSilentStop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val output = Output()
        val cache = TtsCache(temporary.newFolder())
        val streamer = ReplyStreamer(TtsSynthesizer(api { error("fixture synthesis failed") }, cache), output, scope)
        val settings = object : com.mindtravel.reduction.runtime.config.SettingsGateway {
            override fun load() = com.mindtravel.reduction.runtime.config.AppSettings(apiKey="fixture", autoSpeak=true, voice="stella")
        }
        val controller = SpeechController(settings, streamer, cache, object : com.mindtravel.reduction.runtime.api.events.EventSink {
            override fun emit(event: com.mindtravel.reduction.runtime.api.events.NativeEvent) {}
        })
        val trace = org.json.JSONArray()
        fun observe(edge: String, expected: String?) {
            val actual = controller.playingId
            assertEquals("pet-reply.md $edge", expected, actual)
            trace.put(JSONObject().put("event", edge).put("state", if (actual == null) "quiet" else "playing"))
        }
        fun begin(id: String) {
            controller.open(id, null) {}
            controller.push(id, "unfinished")
            assertNull(controller.playingId)
            output.started()
            observe("PA01", id)
        }
        try {
            begin("old")
            val stale = output.started
            controller.stop(notify=false)
            observe("PA03", null)
            begin("new")
            stale()
            observe("PA05", "new")
            output.completed()
            observe("PA02", null)
            begin("failed")
            controller.close("failed")
            awaitJobs(scope)
            observe("PA04", null)
            val check = ProcessBuilder("node", "pet-playback.mjs", trace.toString()).redirectErrorStream(true).start()
            assertEquals(check.inputStream.bufferedReader().readText(), 0, check.waitFor())
        } finally { controller.dispose(); scope.cancel() }
    }
    @Test fun automaticDeliverySpeechKeepsTheSuppliedConversationOriginInsteadOfTheUiOwnerId() {
        val log=DiagnosticLog(temporary.newFolder());val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val output=Output();val cache=TtsCache(temporary.newFolder())
        // An absent global log makes losing the explicitly supplied context observable.
        val streamer=ReplyStreamer(TtsSynthesizer(api { ByteArray(2400) },cache),output,scope,diagnosticLog={null})
        val settings=object:com.mindtravel.reduction.runtime.config.SettingsGateway {
            override fun load()=com.mindtravel.reduction.runtime.config.AppSettings(apiKey="secret",autoSpeak=true,voice="stella")
        }
        val controller=SpeechController(settings,streamer,cache,object:com.mindtravel.reduction.runtime.api.events.EventSink {
            override fun emit(event:com.mindtravel.reduction.runtime.api.events.NativeEvent) {}
        })
        val origin=log.span("actual-user-trace","notification",JSONObject().put("conversationId","actual-conversation")
            .put("originMessageId","actual-user-message").put("deliveryId","actual-delivery"))
        try {
            origin.event("trace.started",JSONObject().put("profile","system").put("profileVersion",2)
                .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
            controller.autoReadIfIdle("different-ui-owner","The final background delivery is ready.",origin)
            assertTrue(output.finishRequested.await(5,TimeUnit.SECONDS));awaitJobs(scope)
            val linked=rows(log).single { it.first.getString("eventType")=="conversation.speech.linked" }
            assertEquals(origin.traceId,linked.first.getString("traceId"))
            val childId=linked.second.getString("speechTraceId")
            val child=log.readTrace(childId).getJSONObject(0)
            val refs=child.getJSONObject("businessRefs")
            assertEquals("actual-user-message",refs.getString("originMessageId"))
            assertEquals("actual-conversation",refs.getString("conversationId"))
            assertEquals("actual-delivery",refs.getString("deliveryId"))
            assertEquals("different-ui-owner",refs.getString("speechOwnerId"))
            assertTrue(refs.getBoolean("originKnown"))
            assertTrue(child.isNull("parentSpanId"))
            val links=child.getJSONArray("links");val link=links.getJSONObject(links.length()-1)
            assertEquals("reply_playback",link.getString("relation"))
            assertEquals(origin.traceId,link.getString("traceId"));assertEquals(origin.spanId,link.getString("spanId"))
            assertFalse(rows(log).any { it.first.getString("eventType")=="speech.finished" })
            output.completed()
            assertEquals(childId,rows(log).single { it.first.getString("eventType")=="speech.finished" }.first.getString("traceId"))
        } finally { controller.dispose();scope.cancel();log.close() }
    }
    @Test fun queueSubmissionAndEstimatedTimeCannotBecomePlaybackCompletion() {
        val log=DiagnosticLog(temporary.newFolder());val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val output=Output();val raw=ByteArray(2400) { (it%63).toByte() };val cache=TtsCache(temporary.newFolder())
        val streamer=ReplyStreamer(TtsSynthesizer(api { raw },cache),output,scope,diagnosticLog={log})
        try {
            streamer.start("secret","stella",callbacks,speechId="reply-1");streamer.push("A complete spoken sentence.");streamer.finish()
            assertTrue(output.finishRequested.await(5,TimeUnit.SECONDS));awaitJobs(scope)
            output.fact("completion_estimated",false)
            assertFalse(rows(log).any { it.first.getString("eventType")=="speech.finished" })
            val generated=rows(log).single { it.first.getString("eventType")=="tts.returned" }.second
            assertArrayEquals(raw,log.readEvidence(generated.getJSONObject("rawAudioRef")))
            assertArrayEquals(output.bytes,log.readEvidence(generated.getJSONObject("audioRef")))
            cache.clear()
            assertArrayEquals(raw,log.readEvidence(generated.getJSONObject("rawAudioRef")))
            output.completed()
            val terminal=rows(log).single { it.first.getString("eventType")=="speech.finished" }.second
            assertTrue(terminal.getJSONObject("playbackObservation").getBoolean("workerEnded"))
        } finally { streamer.stop();scope.cancel();log.close() }
    }
    @Test fun cancellationWaitsForBothActualPlayerStopAndBlockingSynthesisReturn() {
        val log=DiagnosticLog(temporary.newFolder());val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val output=Output();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val raw=ByteArray(2400)
        val streamer=ReplyStreamer(TtsSynthesizer(api { entered.countDown();check(release.await(5,TimeUnit.SECONDS));raw },
            TtsCache(temporary.newFolder())),output,scope,diagnosticLog={log})
        try {
            streamer.start("secret","stella",callbacks);streamer.push("A blocking spoken sentence.");streamer.finish()
            assertTrue(entered.await(5,TimeUnit.SECONDS));streamer.stop()
            output.fact("stopped",true)
            assertFalse(rows(log).any { it.first.getString("eventType")=="speech.cancelled" })
            release.countDown();awaitJobs(scope)
            assertEquals(1,rows(log).count { it.first.getString("eventType")=="speech.cancelled" })
            assertEquals(1,rows(log).count { it.first.getString("eventType")=="cancellation.observed" })
            val generated=rows(log).single { it.first.getString("eventType")=="tts.returned" }.second
            assertArrayEquals(raw,log.readEvidence(generated.getJSONObject("rawAudioRef")))
            assertNull(output.bytes)
        } finally { release.countDown();streamer.stop();scope.cancel();log.close() }
    }
}
