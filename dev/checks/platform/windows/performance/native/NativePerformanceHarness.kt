package com.mindtravel.reduction.perftest

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.data.storage.library.PersonalStore
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path

/** Production native paths; unused model/audio ports throw if accidentally invoked. */
object NativePerformanceHarness {
    private lateinit var output: Path
    private lateinit var dataRoot: Path
    private lateinit var markers: Path
    private var counting=false
    private val windows=JSONArray()
    private val cases=JSONArray()
    private val body="native-body:"+"x".repeat(8180)
    @JvmStatic fun main(args:Array<String>) {
        require(args.size==3)
        output=Path.of(args[0]);dataRoot=Path.of(args[1]);counting=args[2]=="counts"
        require(args[2] in setOf("timing","counts"))
        Files.createDirectories(output);Files.createDirectories(dataRoot)
        markers=output.resolve("markers");Files.createDirectories(markers)
        check(!counting||NativeCounters.agentActive)
        case("P7","draft-save",JSONObject().put("episodes",1).put("K",1)) { draftEpisode() }
        case("P7","event-scale",JSONObject().put("smallEvents",100).put("largeEvents",10000)
            .put("fixedPayload",true).put("repetitions",if(counting)1 else 3)) { eventScale() }
        case("P8","render-ack",JSONObject().put("smallHistory",20).put("largeHistory",100).put("bodyBytes",body.toByteArray().size)
            .put("warmupAcks",8).put("repetitions",if(counting)1 else 3).put("acksPerCohort",if(counting)5 else 64)
            .put("target","latest persisted assistant message")) { renderAcks() }
        case("P11","server-outbox",JSONObject().put("draftEpisodes",3).put("factsPerEpisode",3).put("queueTarget",2)
            .put("queue","native durable facts, not browser diagnostic.pending")) { serverOutbox() }
        persist()
        if((0 until cases.length()).any { cases.getJSONObject(it).getString("status")!="measured" }) kotlin.system.exitProcess(1)
    }
    private fun case(id:String,name:String,workload:JSONObject,work:()->JSONObject) {
        val row=JSONObject().put("id",id).put("name",name).put("workload",workload)
        try {row.put("metrics",work()).put("status","measured")}
        catch(failure:Throwable){row.put("status","error").put("error",failure.toString()).put("stack",failure.stackTraceToString())}
        finally {cases.put(row);persist();println(JSONObject().put("id",id).put("name",name).put("status",row.getString("status")))}
    }
    private fun persist() {
        Files.writeString(output.resolve("raw.json"),JSONObject().put("schema",1).put("pass",if(counting)"counts" else "timing")
            .put("native",true).put("sourceOfObservations","production JVM methods and real SQLite/files")
            .put("agentActive",NativeCounters.agentActive).put("coverage",JSONArray(NativeCounters.coverage()))
            .put("java",System.getProperty("java.version")).put("os",System.getProperty("os.name"))
            .put("dataRoot",dataRoot.toString()).put("cases",cases).put("windows",windows).toString(2)+"\n")
    }
    private fun evidenceCount(root:Path):Long {
        val folder=root.resolve("diagnostics/v2/evidence")
        return if(!Files.isDirectory(folder))0 else Files.walk(folder).use { files->files.filter { Files.isRegularFile(it) }.count() }
    }
    private fun <T> window(label:String,root:Path,content:String?=null,action:()->T):T {
        val before=evidenceCount(root)
        NativeCounters.begin(markers.toString(),label,content)
        val started=System.nanoTime();var completed=false
        try {return action().also {completed=true}}
        finally {
            val elapsed=System.nanoTime()-started
            val counts=NativeCounters.end(markers.toString(),label)
            windows.put(JSONObject().put("label",label).put("root",root.toString()).put("elapsedNs",elapsed)
                .put("completed",completed).put("counterSupported",NativeCounters.agentActive)
                .put("counters",JSONObject(counts)).put("evidenceFilesDelta",evidenceCount(root)-before))
        }
    }
    private class Fixture(val root:Path,seed:Int=0):AutoCloseable {
        val store=PersonalStore(JdbcLedger(root.resolve("personal.sqlite3").toFile()))
        val log=DiagnosticLog(root.resolve("diagnostics").toFile(),"native-performance",lowSpaceBytes=0)
        var available:DiagnosticLog?=log
        val history=HistoryRepository(store,root.resolve("context").toFile()) {available}
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val conversationId=history.diagnosticConversationId()
        val conversation:Conversation
        init {
            if(seed>0) {
                val rows=(0 until seed).map {HistoryRepository.Entry("message-$it","assistant",body,it.toLong()+1)}
                val facts=rows.map { row->
                    log.span("origin","conversation",JSONObject().put("conversationId",conversationId)
                        .put("originMessageId","origin").put("messageId",row.id))
                        .prepare("conversation.reply.persisted",JSONObject().put("messageId",row.id).put("content",row.content).put("at",row.at),
                            "ok",eventId="seed-"+row.id)
                }
                check(history.load { }.save(HistoryRepository.Snapshot(rows,0,emptySet()),false,facts)==HistoryRepository.SaveResult.SAVED)
            }
            val settings=object:SettingsGateway { override fun load()=AppSettings(autoSpeak=false) }
            val emitter=object:EventSink { override fun emit(event:NativeEvent)=Unit }
            val audio=object:AudioGateway {
                override fun transcribe(apiKey:String,wav:ByteArray):String=error("No transcription expected")
                override fun synthesize(apiKey:String,text:String,voice:String):ByteArray=error("No speech expected")
            }
            val output=object:SpeechOutput {
                override fun start(onStart:()->Unit,onDone:()->Unit):Long=error("No playback expected")
                override suspend fun send(pcm:ByteArray,token:Long):Boolean=error("No playback expected")
                override fun finish(token:Long)=Unit
                override fun stop()=Unit
            }
            val cache=TtsCache(root.resolve("tts").toFile())
            val speech=SpeechController(settings,ReplyStreamer(TtsSynthesizer(audio,cache),output,scope),cache,emitter)
            val engine=object:ChatEngine {
                override fun run(request:ChatRequest,tools:ToolRegistry,callbacks:ChatCallbacks)=error("No model request expected")
            }
            val controller=ChatController(settings,engine,speech=speech,say={},emitter=emitter,scope=scope)
            conversation=Conversation(settings,history,CardRepository(store,root.resolve("cards").toFile()),com.mindtravel.reduction.plugin.skill.PromptPack,controller,emitter,{"2026-11-29"})
            check(conversation.chatPageState(JSONObject().put("pageInstanceId","native-page").put("visible",true).put("subscribed",true).toString()))
        }
        fun pending():JSONObject=store.transaction {JSONObject(meta("diagnostics.outbox.v2")?:"{}")}
        override fun close(){scope.cancel();log.close()}
    }
    private fun draftFact(id:String)=JSONObject().put("eventId",id).put("atUtc","2026-11-29T00:00:00Z")
        .put("pageInstanceId","native-page").put("observerPageInstanceId","native-page").put("draftId","native-draft")
        .put("revision","revision-1").put("event","saved").put("source","local_save").put("sha256","a".repeat(64))
        .put("length",64).put("persisted",true).put("digestScope","business_payload")
    private fun draftEpisode():JSONObject {
        val root=dataRoot.resolve("p7-draft");Files.createDirectories(root)
        val fixture=window("p7-draft-init",root){Fixture(root)}
        val accepted=try {window("p7-draft-episode",root){fixture.conversation.recordChatDraft(draftFact("p7-event").toString())}}
            finally {window("p7-draft-close",root){fixture.close()}}
        check(accepted)
        val trace=DiagnosticLog(root.resolve("diagnostics").toFile(),"readback",lowSpaceBytes=0).use {it.readTrace("draft-p7-event")}
        val types=(0 until trace.length()).map {trace.getJSONObject(it).getString("eventType")}
        check(types==listOf("trace.started","draft.saved","trace.finished"))
        return JSONObject().put("accepted",accepted).put("readbackEventTypes",JSONArray(types))
            .put("windows",JSONArray(listOf("p7-draft-init","p7-draft-episode","p7-draft-close")))
    }
    private fun eventScale():JSONObject {
        val small=JSONArray();val large=JSONArray();val cohorts=JSONArray()
        repeat(if(counting)1 else 3){ repetition->
            for(count in if(repetition%2==0)listOf(100,10000) else listOf(10000,100)) {
                val label="p7-scale-$count-$repetition";val root=dataRoot.resolve(label);Files.createDirectories(root)
                val log=DiagnosticLog(root.resolve("diagnostics").toFile(),"event-scale",lowSpaceBytes=0)
                val context=log.span("fixed-trace","conversation",JSONObject().put("conversationId","fixed-conversation").put("originMessageId","fixed-origin"))
                val payload=JSONObject().put("messageId","fixed-message").put("contentDigest","f".repeat(64)).put("pageInstanceId","fixed-page")
                val payloadBefore=payload.toString();val samples=JSONArray();var total=0L
                window(label,root){
                    val totalStart=System.nanoTime()
                    repeat(count){val begin=System.nanoTime();check(context.event("conversation.rendered",payload,"ok")!=null);samples.put(System.nanoTime()-begin)}
                    total=System.nanoTime()-totalStart
                }
                check(payload.toString()==payloadBefore);check(log.readTrace("fixed-trace").length()==count)
                window("$label-close",root){log.close()}
                val perEvent=total.toDouble()/count;(if(count==100)small else large).put(perEvent)
                cohorts.put(JSONObject().put("events",count).put("repetition",repetition).put("window",label).put("totalNs",total)
                    .put("perEventNs",perEvent).put("eventSamplesNs",samples).put("fixedPayload",payloadBefore).put("evidenceFiles",evidenceCount(root)))
            }
        }
        return JSONObject().put("smallPerEventNs",small).put("largePerEventNs",large).put("cohorts",cohorts)
            .put("interpretation","Finite 100/10000-event comparison only; not a mathematical complexity proof")
    }
    private fun renderAcks():JSONObject {
        val small=JSONArray();val large=JSONArray();val cohorts=JSONArray()
        repeat(if(counting)1 else 3){ repetition->
            for(size in if(repetition%2==0)listOf(20,100) else listOf(100,20)) {
                val root=dataRoot.resolve("p8-$size-$repetition");Files.createDirectories(root)
                Fixture(root,size).use {fixture->
                    val receipt=JSONObject().put("messageId","message-"+(size-1)).put("pageInstanceId","native-page")
                        .put("conversationId",fixture.conversationId).put("originMessageId","origin").put("contentDigest",DiagnosticMaterials.digest(body)).toString()
                    repeat(8){check(fixture.conversation.acknowledgeChatRender(receipt))}
                    val labels=JSONArray();val samples=JSONArray();val count=if(counting)5 else 64
                    repeat(count){index->
                        val label="p8-$size-$repetition-$index";var duration=0L
                        val accepted=window(label,root,body){val start=System.nanoTime();fixture.conversation.acknowledgeChatRender(receipt).also {duration=System.nanoTime()-start}}
                        check(accepted);samples.put(duration);(if(size==20)small else large).put(duration);labels.put(label)
                    }
                    val trace=fixture.log.readTrace("origin")
                    val rendered=(0 until trace.length()).count {trace.getJSONObject(it).getString("eventType")=="conversation.rendered"}
                    check(rendered==count+8)
                    cohorts.put(JSONObject().put("historyEntries",size).put("repetition",repetition).put("bodyBytes",body.toByteArray().size)
                        .put("samplesNs",samples).put("windows",labels).put("renderedReadback",rendered))
                }
            }
        }
        return JSONObject().put("smallNs",small).put("largeNs",large).put("cohorts",cohorts)
    }
    private fun serverOutbox():JSONObject {
        val root=dataRoot.resolve("p11-outbox");Files.createDirectories(root)
        Fixture(root).use {fixture->
            val batches=(0 until 3).map {index->
                val id="outbox-$index"
                val context=fixture.log.span(id,"browser.draft",JSONObject().put("draftId","draft-$index").put("pageInstanceId","native-page"))
                listOf(context.prepare("trace.started",JSONObject().put("profile","draft").put("profileVersion",2)
                        .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)),eventId="$id-start"),
                    context.prepare("draft.saved",draftFact(id).put("draftId","draft-$index").put("observationScope","browser.localStorage"),"ok",eventId=id),
                    context.prepare("trace.finished",JSONObject().put("result","recorded"),eventId="$id-end"))
            }
            fixture.available=null // Existing provider seam: real commits while publication is unavailable.
            val pending=JSONArray()
            for((index,facts) in batches.withIndex()){
                check(window("p11-enqueue-$index",root){fixture.history.recordDraftObservations(facts)});pending.put(fixture.pending().length())
            }
            val before=fixture.pending();check(before.length()==9)
            val durable=PersonalStore(JdbcLedger(root.resolve("personal.sqlite3").toFile()))
            val reopenedCount=durable.transaction {JSONObject(meta("diagnostics.outbox.v2")?:"{}").length()};check(reopenedCount==9)
            val reopened=HistoryRepository(durable,root.resolve("context-reopened").toFile()){fixture.log}
            val recovered=window("p11-recover",root){reopened.drainDiagnostics()};check(recovered==9&&fixture.pending().length()==0)
            check(window("p11-repeat-drain",root){reopened.drainDiagnostics()}==0)
            check(window("p11-retry-identical",root){reopened.recordDraftObservations(batches.first())})
            val rows=(0 until 3).flatMap {index->val trace=fixture.log.readTrace("outbox-$index");(0 until trace.length()).map(trace::getJSONObject)}
            val ids=rows.map {it.getString("eventId")};check(rows.size==9&&ids.toSet().size==9&&fixture.pending().length()==0)
            return JSONObject().put("pendingByEpisode",pending).put("pendingPeak",(0 until pending.length()).maxOf {pending.getInt(it)})
                .put("pendingFinal",fixture.pending().length()).put("durablePendingAfterReopen",reopenedCount).put("recoveredEvents",recovered)
                .put("uniquePersistedEvents",ids.toSet().size).put("duplicateEvents",rows.size-ids.toSet().size).put("lostEvents",9-ids.toSet().size)
                .put("originalEventIds",JSONArray(ids.sorted())).put("fault","Real HistoryRepository outbox; publication provider temporarily unavailable")
        }
    }
}