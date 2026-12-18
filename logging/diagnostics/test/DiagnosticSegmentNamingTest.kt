package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DiagnosticSegmentNamingTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun log(root: File) = DiagnosticLog(root,"segment-name-fixture",freeSpace={Long.MAX_VALUE})
    private fun append(log: DiagnosticLog, writer: Int = 0, item: Int = 0): JSONObject =
        requireNotNull(log.context(TRACE,"fixture").event("trace.finished",
            JSONObject().put("result","ok").put("writer",writer).put("item",item),"ok"))
    private fun files(root: File) = File(root,"v2/traces/"+TRACE).listFiles()!!.filter { it.extension=="jsonl" }.sortedBy { it.name }
    private fun startupSegment(root: File, event: JSONObject) =
        File(root,"v2/traces/"+event.getString("traceId")+"/"+event.getString("segmentId")+".jsonl")
    private fun compact(file: File, event: JSONObject) {
        assertEquals(59,file.name.length)
        assertEquals(event.getString("segmentId")+".jsonl",file.name)
        assertTrue(file.name.matches(Regex("[0-9]{16}-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}\\.jsonl")))
        assertTrue(file.name.endsWith("-"+event.getString("processInstanceId")+".jsonl"))
    }

    /** A genuine pre-shortening v2 row and its content-addressed body from the sealed candidate-06 acceptance. */
    private fun installOldSegment(root: File): File {
        val store=File(root,"v2").apply { mkdirs() }
        File(store,"manifest.json").writeText(JSONObject().put("schemaVersion",2).put("deviceId",DEVICE)
            .put("retention","retain_all").toString())
        val evidence=File(store,"evidence/"+BODY_HASH.take(2)+"/"+BODY_HASH)
        evidence.parentFile.mkdirs()
        evidence.writeText(OLD_BODY)
        val file=File(store,"traces/"+TRACE+"/"+OLD_NAME)
        file.parentFile.mkdirs()
        file.writeText(OLD_ROW+"\n")
        assertEquals(96,file.name.length)
        return file
    }

    @Test fun historicalLongAndCompactNamesReadTogetherAcrossRestartWithoutRewritingEither() {
        val root=temporary.newFolder()
        val old=installOldSegment(root)
        val oldBytes=old.readBytes()
        lateinit var newer: File
        lateinit var newBytes: ByteArray
        log(root).use { recorder ->
            val initial=recorder.readTraceReport(TRACE)
            assertTrue(initial.toString(),initial.getBoolean("storageComplete"))
            assertEquals(1,initial.getJSONArray("events").length())
            val event=append(recorder)
            newer=files(root).single { it!=old }
            compact(newer,event)
            assertEquals(2L,newer.name.substringBefore('-').toLong())
            assertEquals(old.nameWithoutExtension,event.getString("previousSegmentId"))
            assertEquals(2,recorder.readTrace(TRACE).length())
            assertArrayEquals(oldBytes,old.readBytes())
            newBytes=newer.readBytes()
        }
        log(root).use { restarted ->
            val report=restarted.readTraceReport(TRACE)
            assertTrue(report.toString(),report.getBoolean("storageComplete"))
            val rows=report.getJSONArray("events")
            assertEquals(2,rows.length())
            assertEquals("trace.started",rows.getJSONObject(0).getString("eventType"))
            assertEquals("trace.finished",rows.getJSONObject(1).getString("eventType"))
            assertEquals(OLD_NAME.removeSuffix(".jsonl"),rows.getJSONObject(0).getString("segmentId"))
            assertArrayEquals(oldBytes,old.readBytes())
            assertArrayEquals(newBytes,newer.readBytes())
            assertEquals(listOf(old.name,newer.name),files(root).map(File::getName))
        }
    }

    @Test fun damagedHistoricalTailIsRetainedAndRecoveredOnlyIntoCompactSegments() {
        val root=temporary.newFolder()
        val old=installOldSegment(root)
        old.appendText("{\"partial\":")
        val damaged=old.readBytes()
        lateinit var newer: File
        lateinit var newBytes: ByteArray
        log(root).use { recorder ->
            val appended=append(recorder)
            val report=recorder.readTraceReport(TRACE)
            assertFalse(report.getBoolean("storageComplete"))
            assertTrue(report.getJSONArray("issues").toString().contains("segment_tail_incomplete"))
            val events=report.getJSONArray("events")
            assertEquals(2,events.length())
            val observations=report.getJSONArray("observations")
            val recovery=(0 until observations.length()).map(observations::getJSONObject).single { it.getString("eventType")=="recovery.observed" }
            val data=JSONObject(recorder.readEvidence(recovery.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals("segment_damaged",data.getString("reason"))
            assertEquals(old.nameWithoutExtension,data.getJSONObject("recoveredFrom").getString("segmentId"))
            newer=files(root).single { it!=old }
            compact(newer,appended)
            compact(startupSegment(root,recovery),recovery)
            assertArrayEquals(damaged,old.readBytes())
            newBytes=newer.readBytes()
        }
        log(root).use { restarted ->
            assertEquals(2,restarted.readTrace(TRACE).length())
            assertEquals(2,files(root).size)
            assertArrayEquals(damaged,old.readBytes())
            assertArrayEquals(newBytes,newer.readBytes())
        }
    }

    @Test fun interruptedHistoricalRecorderKeepsFullOwnerIdentityAndRecoversIntoAShortName() {
        val root=temporary.newFolder()
        val old=installOldSegment(root)
        val original=old.readBytes()
        val recorders=File(root,"v2/recorders").apply { mkdirs() }
        File(recorders,OWNER+".json").writeText(JSONObject().put("schemaVersion",2).put("processInstanceId",OWNER)
            .put("startedAtUtc","2026-11-28T12:46:53Z").toString())
        File(recorders,OWNER+".lock").writeBytes(byteArrayOf())
        log(root).use { recorder ->
            val rows=recorder.readTraceReport(TRACE).getJSONArray("observations")
            val recovery=(0 until rows.length()).map(rows::getJSONObject).single { it.getString("eventType")=="recovery.observed" }
            val data=JSONObject(recorder.readEvidence(recovery.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals(OWNER,data.getString("previousProcessInstanceId"))
            assertEquals("recorder_interrupted",data.getString("reason"))
            assertFalse(data.has("exitCode"))
            compact(startupSegment(root,recovery),recovery)
            assertEquals(listOf(old),files(root))
            assertArrayEquals(original,old.readBytes())
        }
        log(root).use { restarted ->
            assertEquals(1,restarted.readTrace(TRACE).length())
            assertEquals(1,restarted.readTraceReport(TRACE).getJSONArray("observations").length())
            assertEquals(listOf(old),files(root))
            assertArrayEquals(original,old.readBytes())
        }
    }

    @Test fun concurrentRecordersNeverReplaceHistoricalOrAnotherRecordersCompactSegment() {
        val root=temporary.newFolder()
        val old=installOldSegment(root)
        val original=old.readBytes()
        val writers=List(4) { log(root) }
        val executor=Executors.newFixedThreadPool(writers.size)
        val gate=CountDownLatch(1)
        val events=try {
            val jobs=writers.mapIndexed { index, recorder -> executor.submit(Callable {
                gate.await()
                (0 until 12).map { append(recorder,index,it) }
            }) }
            gate.countDown()
            jobs.flatMap { it.get(30,TimeUnit.SECONDS) }
        } finally {
            gate.countDown()
            executor.shutdownNow()
            writers.forEach(DiagnosticLog::close)
        }
        val segments=files(root)
        assertEquals(5,segments.size)
        assertEquals(4,events.map { it.getString("processInstanceId") }.toSet().size)
        assertEquals(4,events.map { it.getString("segmentId") }.toSet().size)
        for(event in events) compact(segments.single { it.nameWithoutExtension==event.getString("segmentId") },event)
        val frozen=segments.associate { it.name to it.readBytes() }
        log(root).use { restarted ->
            val report=restarted.readTraceReport(TRACE)
            assertTrue(report.toString(),report.getBoolean("storageComplete"))
            val rows=report.getJSONArray("events")
            assertEquals(49,rows.length())
            assertEquals(49,(0 until rows.length()).map { rows.getJSONObject(it).getString("eventId") }.toSet().size)
            for(file in files(root)) assertArrayEquals(frozen.getValue(file.name),file.readBytes())
            assertArrayEquals(original,old.readBytes())
        }
    }

    companion object {
        private const val TRACE="61d9b952-efe4-4d8a-b227-fab4f22b08f3"
        private const val OWNER="498ef488-7e0d-454e-990a-8b09a3152d7f"
        private const val DEVICE="fe74f79d-1abd-481b-9f49-34d1dff676da"
        private const val BODY_HASH="e2a6f126bcbdbea04304881745cc29d9624c86452e74fbd1f817c3b1097f4641"
        private const val OLD_NAME="0000000000000001-498ef488-7e0d-454e-990a-8b09a3152d7f-7404ac6a-f301-413b-8477-f26b06acec28.jsonl"
        private const val OLD_BODY="""{"conditions":{"modelExpected":true,"remoteExpected":false,"speechExpected":false,"uiSubscribed":false},"profile":"text_chat","profileVersion":2}"""
        private const val OLD_ROW="""{"businessRefs":{"turnId":"cfc7ecf5-4baf-4a47-9ff0-058f70b4190e","notificationSource":"desktop","conversationId":"7c0f1233-604a-4a4b-8046-6fe0e7834dee","originMessageId":"61d9b952-efe4-4d8a-b227-fab4f22b08f3"},"observedAtUtc":"2026-11-28T12:46:54.390Z","completeness":"complete","dataRef":{"schemaVersion":2,"sha256":"e2a6f126bcbdbea04304881745cc29d9624c86452e74fbd1f817c3b1097f4641","redacted":true,"bytes":145,"name":"event-data","mimeType":"application/json","completeness":"redacted","complete":true},"deviceId":"fe74f79d-1abd-481b-9f49-34d1dff676da","contractVersion":2,"spanId":"c20800a1-027b-4da0-a3b5-f2178f2d9ad4","monotonicOffsetNs":1260975039,"segmentId":"0000000000000001-498ef488-7e0d-454e-990a-8b09a3152d7f-7404ac6a-f301-413b-8477-f26b06acec28","fingerprint":"ee268609dbe986cac6e1ead26411007ab277d24aa05bf8649d390e0d70d5a934","links":[],"contractIssues":[],"outcome":"","traceId":"61d9b952-efe4-4d8a-b227-fab4f22b08f3","eventId":"ff732a52-485e-461c-acb8-84125cf5e2d8","processInstanceId":"498ef488-7e0d-454e-990a-8b09a3152d7f","schemaVersion":2,"originProcessInstanceId":"498ef488-7e0d-454e-990a-8b09a3152d7f","recordDigest":"a967b401a6f9c0c8008d6fed45a06e974355107fed8e0938ad853b730988784d","eventType":"trace.started","parentSpanId":null,"sequence":1,"component":"conversation","previousSegmentId":null,"build":"a1cc3e88a36fee8fbc6dd4598398e2bfcc62f936769f8e76ac7c029f71f694e1","atUtc":"2026-11-28T12:46:54.377Z"}"""
    }
}
