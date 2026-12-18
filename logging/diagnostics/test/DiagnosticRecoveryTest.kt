package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DiagnosticRecoveryTest {
    @Test fun deferredHistoryRetainsEvidenceAndRecordsBeforeRecoveryRuns() {
        val root = temporary.newFolder()
        lateinit var recorded: JSONObject
        log(root).use { first ->
            recorded = requireNotNull(first.context("earlier","fixture").event("trace.finished",JSONObject().put("result","ok"),"ok"))
        }
        val storage = File(root,"v2")
        val owner = recorded.getString("processInstanceId")
        // Recreate an interrupted recorder with a partial final line.
        check(File(storage,"recorders/$owner.closed.json").delete())
        val segment = File(storage,"traces/earlier").listFiles()!!.single { it.extension == "jsonl" }
        segment.appendText("{")
        val original = segment.readBytes()
        val queue = java.util.ArrayDeque<Runnable>()
        val evidence=JSONObject()
        DiagnosticLog.configure(root,"test",java.util.concurrent.Executor(queue::addLast)) {}.use { next ->
            evidence.put("pending",next.status())
            assertEquals("pending",next.status().getString("historyRecovery"))
            assertFalse(next.status().getBoolean("complete"))
            assertNotNull(next.context("new","fixture").event("trace.finished",JSONObject().put("result","ok"),"ok"))
            assertEquals(1,next.readTrace("new").length())
            evidence.put("newEvents",next.readTrace("new").length())
            assertTrue(next.readTraceReport("earlier").getJSONArray("issues").toString().contains("history_recovery_pending"))
            queue.removeFirst().run()
            assertEquals("complete",next.status().getString("historyRecovery"))
            assertFalse(next.status().getBoolean("complete"))
            assertTrue(recoveries(next,"earlier").all { it.getString("traceId")==next.startupTraceId })
            val reasons=recoveries(next,"earlier")
                .map { JSONObject(next.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8)).getString("reason") }
            assertEquals(setOf("recorder_interrupted","segment_damaged"),reasons.toSet())
            assertEquals(2,reasons.size)
            assertArrayEquals(original,segment.readBytes())
            evidence.put("checked",next.status()).put("reasons",JSONArray(reasons)).put("originalIntact",original.contentEquals(segment.readBytes()))
        }
        val early = DiagnosticLog.configure(root,"test",java.util.concurrent.Executor(queue::addLast)) {}
        early.close()
        val files = storage.walkTopDown().filter(File::isFile).associate { it.relativeTo(storage) to sha(it.readBytes()) }
        queue.removeFirst().run()
        val after=storage.walkTopDown().filter(File::isFile).associate { it.relativeTo(storage) to sha(it.readBytes()) }
        assertEquals(files,after)
        evidence.put("closed",early.status()).put("noLateWrites",files==after)
        val report=temporary.newFile("recovery.json").also { it.writeText(evidence.toString()) }
        val checker=File(System.getProperty("reduction.repository"),"dev/checks/logging/diagnostics/diagnostics.mjs")
        val process=ProcessBuilder("node",checker.absolutePath,"--history-recovery",report.absolutePath).redirectErrorStream(true).start()
        val message=process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(message,0,process.waitFor())
    }

    @get:Rule val temporary = TemporaryFolder()
    private fun log(root: File = temporary.newFolder()) = DiagnosticLog(root, "fixture", freeSpace = { Long.MAX_VALUE })
    private fun completed(context: DiagnosticContext, text: String = "done") =
        context.event("trace.finished", JSONObject().put("result", "ok").put("text", text), "ok")!!
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Opens one recorder and leaves its lock released without a close marker, like an abrupt exit. */
    private fun interruptedRound(root: File, body: (DiagnosticLog) -> Unit): String {
        val folder = File(root, "v2/recorders")
        fun recorders() = folder.listFiles().orEmpty()
            .filter { it.extension == "json" && !it.name.endsWith(".closed.json") }
            .map { it.nameWithoutExtension }.toSet()
        val before = recorders()
        val recorder = log(root)
        try { body(recorder) } finally { recorder.close() }
        val owner = (recorders() - before).single()
        File(folder, "$owner.closed.json").delete()
        return owner
    }
    /** Recovery facts about a trace, whether a legacy recorder appended them or a startup trace links to it. */
    private fun recoveries(recorder: DiagnosticLog, traceId: String): List<JSONObject> {
        val report = recorder.readTraceReport(traceId)
        return listOf(report.getJSONArray("events"), report.getJSONArray("observations"))
            .flatMap { rows -> (0 until rows.length()).map(rows::getJSONObject) }
            .filter { it.getString("eventType") == "recovery.observed" }
    }
    private fun recoveryCount(recorder: DiagnosticLog, traceId: String): Int = recoveries(recorder, traceId).size
    private fun started(context: DiagnosticContext) {
        assertNotNull(context.event("trace.started", JSONObject().put("profile", "device").put("profileVersion", 2)
            .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)), "", null, null))
    }

    @Test fun restartsRecordReDisplayAndRecoveryInTheirOwnTraceAndLinkBack() {
        val root = temporary.newFolder()
        val refs = JSONObject().put("conversationId", "conversation-1").put("originMessageId", "turn")
        fun segments() = File(root, "v2/traces/turn").list().orEmpty().filter { it.endsWith(".jsonl") }.sorted()
        fun rendered(recorder: DiagnosticLog, page: String) = assertNotNull(recorder.observationContext("turn", "conversation.render", refs)
            .event("conversation.rendered", JSONObject().put("messageId", "reply").put("contentDigest", "digest").put("pageInstanceId", page), "ok"))
        // The turn's recorder exits abruptly before a result, so every later start can see the interruption.
        interruptedRound(root) { recorder ->
            val turn = recorder.context("turn", "conversation", refs)
            assertNotNull(turn.event("trace.started", JSONObject().put("profile", "system").put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false))))
        }
        val finished = segments()
        val bytes = finished.associateWith { File(root, "v2/traces/turn/$it").readBytes().toList() }
        val startups = mutableListOf<String>()
        repeat(3) { round ->
            log(root).use { recorder ->
                rendered(recorder, "page-$round")
                startups += recorder.startupTraceId
            }
            assertEquals("A restart must not add segments to a finished trace", finished, segments())
        }
        for ((name, content) in bytes) assertEquals(content, File(root, "v2/traces/turn/$name").readBytes().toList())
        log(root).use { recorder ->
            assertEquals(startups.sorted(), recorder.observingTraces("turn"))
            val report = recorder.readTraceReport("turn")
            assertEquals(1, report.getJSONArray("events").length())
            assertEquals(startups.sorted(), (0 until report.getJSONArray("observedBy").length()).map(report.getJSONArray("observedBy")::getString))
            val observed = report.getJSONArray("observations").let { rows -> (0 until rows.length()).map(rows::getJSONObject) }
            assertEquals(3, observed.count { it.getString("eventType") == "conversation.rendered" })
            assertEquals("One recovery conclusion for one interruption, however often the app restarts",
                1, observed.count { it.getString("eventType") == "recovery.observed" })
            assertEquals(0, report.getJSONArray("observationIssues").length())
            for (startup in startups) {
                val verified = recorder.verifyTrace(startup)
                assertTrue(verified.toString(), verified.getBoolean("complete"))
            }
            // The original trace keeps reporting the interruption, now found through the link.
            assertTrue(recorder.verifyTrace("turn").getJSONArray("gaps").toString().contains("recorder_interrupted"))
            // Actually continuing the turn is part of the turn and still goes to its own trace.
            assertNotNull(recorder.context("turn", "conversation", refs).event("trace.coverage",
                JSONObject().put("stage", "resume").put("status", "observed").put("reason", "continued")))
            assertTrue(recorder.appendedByThisProcess("turn"))
            assertEquals(finished.size + 1, segments().size)
        }
    }

    @Test fun reDisplayAfterACleanExitKeepsTheTraceVerified() {
        val root = temporary.newFolder()
        val refs = JSONObject().put("conversationId", "conversation-1").put("originMessageId", "clean")
        log(root).use { recorder ->
            val turn = recorder.context("clean", "conversation", refs)
            assertNotNull(turn.event("trace.started", JSONObject().put("profile", "system").put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false))))
            completed(turn)
        }
        val before = log(root).use { it.verifyTrace("clean") }
        assertTrue(before.toString(), before.getBoolean("complete"))
        repeat(3) { round -> log(root).use { recorder ->
            assertNotNull(recorder.observationContext("clean", "conversation.render", refs).event("conversation.rendered",
                JSONObject().put("messageId", "reply").put("contentDigest", "digest").put("pageInstanceId", "page-$round"), "ok"))
        } }
        log(root).use { recorder ->
            assertEquals(1, File(root, "v2/traces/clean").list()!!.count { it.endsWith(".jsonl") })
            assertEquals(3, recorder.readTraceReport("clean").getJSONArray("observations").length())
            val after = recorder.verifyTrace("clean")
            assertTrue(after.toString(), after.getBoolean("complete"))
        }
    }

    @Test fun repeatedReopenStopsReportingRecoveryOnlyRecordersAsInterrupted() {
        val root = temporary.newFolder()
        val open = listOf("open-a", "open-b", "open-c")
        val traces = open + "finished"
        val totals = mutableListOf(0)
        val finishedCounts = mutableListOf(0)
        lateinit var counts: Map<String, Int>
        interruptedRound(root) { recorder ->
            for (id in traces) {
                val context = recorder.context(id, "fixture")
                started(context)
                if (id == "finished") completed(context)
            }
            counts = traces.associateWith { recoveryCount(recorder, it) }
        }
        assertEquals(0, open.sumOf { counts.getValue(it) })
        assertEquals(0, counts.getValue("finished"))
        repeat(3) {
            interruptedRound(root) { recorder ->
                counts = traces.associateWith { recoveryCount(recorder, it) }
            }
            totals += open.sumOf { counts.getValue(it) }
            finishedCounts += counts.getValue("finished")
        }
        assertEquals(listOf(0, 3, 3, 3), totals)
        assertEquals(listOf(0, 0, 0, 0), finishedCounts)
    }

    @Test fun recorderThatWroteBusinessAfterRecoveryIsStillReportedInterrupted() {
        val root = temporary.newFolder()
        val traceId = "mixed"
        val seed = interruptedRound(root) { recorder -> started(recorder.context(traceId, "fixture")) }
        val recoveryOnly = interruptedRound(root) { recorder ->
            assertEquals(1, recoveryCount(recorder, traceId))
            assertNotNull(recorder.context(traceId, "fixture").event("trace.coverage",
                JSONObject().put("stage", "recovery").put("status", "observed").put("reason", "mixed_business")))
        }
        interruptedRound(root) { recorder ->
            val previous = recoveries(recorder, traceId).map {
                JSONObject(recorder.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                    .getString("previousProcessInstanceId")
            }
            assertEquals(2, previous.size)
            assertEquals(setOf(seed, recoveryOnly), previous.toSet())
        }
    }

    @Test fun historicalV1BytesAreNeverRewrittenByV2StartupReadOrWrite() {
        val root = temporary.newFolder()
        val bytes = """{"text":"historical evidence"}""".toByteArray()
        val hash = sha(bytes)
        File(root, "evidence/"+hash.take(2)).mkdirs()
        File(root, "evidence/"+hash.take(2)+"/"+hash).writeBytes(bytes)
        File(root, "manifest.json").writeText("""{"schemaVersion":1,"deviceId":"legacy-device","retention":"retain_all"}""")
        val ref = JSONObject().put("schemaVersion",1).put("sha256",hash).put("bytes",bytes.size)
            .put("mimeType","application/json").put("complete",true).put("redacted",false)
        val row = JSONObject().put("schemaVersion",1).put("eventId","legacy-event").put("eventType","legacy.observed")
            .put("traceId","legacy-trace").put("dataRef",ref)
        File(root,"traces").mkdirs()
        File(root,"traces/legacy-trace.jsonl").writeText(row.toString()+"\n")
        val original=root.walkTopDown().filter(File::isFile).associate { it.relativeTo(root).path to sha(it.readBytes()) }
        log(root).use { recorder ->
            assertEquals(0,recorder.readTrace("legacy-trace").length())
            val report = recorder.readLegacyTraceReport("legacy-trace")
            assertEquals("legacy_unverified",report.getString("status"))
            assertEquals(1,report.getJSONArray("events").length())
            assertTrue(report.getBoolean("storageComplete"))
            assertFalse(report.getBoolean("complete"))
            assertArrayEquals(bytes,recorder.readEvidence(ref))
            completed(recorder.context("new-trace","test"))
        }
        for ((path, digest) in original) assertEquals(path,digest,sha(File(root,path).readBytes()))
        assertEquals(original.keys,root.walkTopDown().filter { it.isFile && !it.relativeTo(root).invariantSeparatorsPath.startsWith("v2/") }
            .map { it.relativeTo(root).path }.toSet())
    }

    @Test fun damagedTailIsPreservedAndRecoveryUsesANewSegment() {
        val root=temporary.newFolder()
        log(root).use { completed(it.context("damaged","test"),"first") }
        val original=File(root,"v2/traces/damaged").listFiles()!!.single { it.extension=="jsonl" }
        original.appendText("{\"partial\":")
        val before=original.readBytes()
        log(root).use { recorder ->
            completed(recorder.context("damaged","test"),"second")
            val report=recorder.readTraceReport("damaged")
            assertFalse(report.getBoolean("storageComplete"))
            val events=report.getJSONArray("events")
            assertEquals(2,events.length())
            assertEquals(1,recoveries(recorder,"damaged").size)
            assertTrue(report.getJSONArray("issues").toString().contains("segment_tail_incomplete"))
            assertArrayEquals(before,original.readBytes())
            assertEquals(2,File(root,"v2/traces/damaged").listFiles()!!.count { it.extension=="jsonl" })
        }
    }

    @Test fun outboxPublicationIsStableAcrossRestartAndRejectsIdentityConflict() {
        val root=temporary.newFolder()
        val prepared=log(root).use { recorder ->
            recorder.context("outbox","test",spanId="saved-span").prepare("trace.finished",
                JSONObject().put("result","ok").put("text","committed"),"ok",eventId="transaction-event",
                occurredAtUtc="2026-11-28T00:00:00Z")
        }
        log(root).use { recorder ->
            val first=recorder.publish(prepared)!!
            val retry=recorder.publish(JSONObject(prepared.toString()))!!
            assertEquals(first.toString(),retry.toString())
            assertEquals("2026-11-28T00:00:00Z",first.getString("atUtc"))
            assertTrue(first.has("observedAtUtc"))
            assertEquals(1,recorder.readTrace("outbox").length())
            val conflict=recorder.context("outbox","test",spanId="saved-span").prepare("trace.finished",
                JSONObject().put("result","failed").put("text","conflicting"),"failed",eventId="transaction-event")
            assertNull(recorder.publish(conflict))
            assertEquals(1,recorder.readTrace("outbox").length())
            assertFalse(recorder.status().getBoolean("complete"))
        }
    }

    @Test fun missingNestedEvidenceDoesNotHideTheEventOrOtherEvidence() {
        log().use { recorder ->
            val context=recorder.context("nested","test")
            val image=context.blob(byteArrayOf(7,8,9),"image/png","image")
            context.event("trace.finished",JSONObject().put("result","ok").put("attachments",JSONArray().put(image)))
            val hash=image.getString("sha256")
            assertTrue(recorder.evidenceLocation(image).also { assertEquals(hash, it.name) }.delete())
            val report=recorder.readTraceReport("nested")
            assertEquals(1,report.getJSONArray("events").length())
            assertFalse(report.getBoolean("storageComplete"))
            assertTrue(report.getJSONArray("issues").toString().contains(hash))
        }
    }

    @Test fun staleEventIdentityWarningIsClearedWhenTheTraceHasNoConflictingFacts() {
        val root = temporary.newFolder()
        log(root).use { recorder -> completed(recorder.context("clean-trace", "test")) }
        File(root, "v2/health.json").writeText(JSONObject().put("schemaVersion", 2)
            .put("warnings", JSONArray().put(JSONObject().put("code", "event_id_conflict")
                .put("message", "诊断日志未能完整保存，请检查存储。IllegalStateException: Event identity refers to different facts")
                .put("traceId", "clean-trace"))).put("incompleteTraces", JSONArray()).toString())
        log(root).use { recorder ->
            assertEquals(0, recorder.status().getJSONArray("warnings").length())
        }
    }

    @Test fun successfulRecoveryClearsAnEarlierRecoveryFailureWarning() {
        val root = temporary.newFolder()
        log(root).close()
        File(root, "v2/health.json").writeText(JSONObject().put("schemaVersion", 2)
            .put("warnings", JSONArray().put(JSONObject().put("code", "history_recovery_failed")
                .put("message", "old lock failure"))).put("incompleteTraces", JSONArray()).toString())
        log(root).use { recorder ->
            assertEquals("complete", recorder.status().getString("historyRecovery"))
            assertEquals(0, recorder.status().getJSONArray("warnings").length())
        }
    }

    @Test fun lowSpaceRecoveryClearsCurrentWarningAndPreservesWarningHistory() {
        var free=12L
        val warnings=mutableListOf<JSONObject>()
        DiagnosticLog(temporary.newFolder(), freeSpace={free}, lowSpaceBytes=100, warning={warnings+=it}).use { recorder ->
            val events=File(recorder.storageDirectory,"health-events.jsonl")
            val before=events.readBytes()
            repeat(5) { recorder.status() }
            assertArrayEquals(before,events.readBytes())
            assertEquals(1,warnings.size)
            free=1000
            assertFalse(recorder.status().getBoolean("migrationRequired"))
            assertEquals(0,recorder.status().getJSONArray("warnings").length())
            val history=events.readLines().map(::JSONObject)
            assertEquals(listOf("low_space","low_space_resolved"),history.map { it.getString("code") })
        }
    }

    @Test fun cancellationFailureIsNotReclassifiedAsBusinessFailure() {
        log().use { recorder ->
            val event=recorder.context("cancelled","test").failure("model.exception",java.util.concurrent.CancellationException("cancelled"))!!
            assertEquals("cancelled",event.getString("outcome"))
        }
    }

    @Test fun malformedManifestAndHealthArePreservedAndDoNotCrashTheHost() {
        for (target in listOf("manifest.json","health.json")) {
            val root=temporary.newFolder()
            log(root).close()
            val file=File(root,"v2/"+target)
            file.writeText("{malformed")
            val original=file.readBytes()
            log(root).use { recorder ->
                assertFalse(recorder.status().getBoolean("initialized"))
                assertNull(recorder.context("unavailable","test").event("trace.finished",JSONObject().put("result","ok")))
            }
            assertArrayEquals(original,file.readBytes())
        }
    }

    @Test fun slowEvidenceReaderDoesNotBlockAppendingAnEvent() {
        log().use { recorder ->
            val context=recorder.context("parallel","test")
            val ref=context.blob(ByteArray(100_000){7},"application/octet-stream")
            val started=CountDownLatch(1);val release=CountDownLatch(1)
            val executor=Executors.newFixedThreadPool(2)
            try {
                val read=executor.submit { recorder.copyEvidence(ref,object:OutputStream(){
                    override fun write(value:Int) {}
                    override fun write(bytes:ByteArray,offset:Int,length:Int) { started.countDown();check(release.await(5,TimeUnit.SECONDS)) }
                }) }
                assertTrue(started.await(5,TimeUnit.SECONDS))
                val append=executor.submit<JSONObject> { completed(context) }
                assertNotNull(append.get(2,TimeUnit.SECONDS))
                release.countDown();read.get(5,TimeUnit.SECONDS)
            } finally { release.countDown();executor.shutdownNow() }
        }
    }

    @Test fun abruptJvmExitIsObservedWithoutInventingTheToolResult() {
        val root=temporary.newFolder()
        val classpath=listOf(DiagnosticCrashFixture::class.java,DiagnosticLog::class.java,JSONObject::class.java,kotlin.Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }.distinct().joinToString(File.pathSeparator)
        val java=File(System.getProperty("java.home"),"bin/java").absolutePath
        val process=ProcessBuilder(java,"-cp",classpath,DiagnosticCrashFixture::class.java.name,root.absolutePath)
            .redirectErrorStream(true).start()
        assertTrue(process.waitFor(20,TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(),23,process.exitValue())
        log(root).use { recorder ->
            val events=recorder.readTrace("crashed")
            assertEquals(1,recoveries(recorder,"crashed").size)
            assertFalse((0 until events.length()).any { events.getJSONObject(it).getString("eventType")=="evidence.capture.finished" })
            val count=events.length()
            log(root).use { second ->
                assertEquals(count,second.readTrace("crashed").length())
                assertEquals(1,recoveries(second,"crashed").size)
            }
        }
    }

    @Test fun newlineFreeOutputUsesBoundedRedactionAndPreservesBusinessBytes() {
        val redactor=DiagnosticRedactor()
        redactor.register("secret-cross-boundary")
        val stream=DiagnosticStreamRedactor(redactor)
        val actual=StringBuilder()
        val business="a".repeat(2_000_000)
        for(chunk in business.chunked(197)) {
            stream.append(chunk,actual::append)
            assertTrue(stream.bufferedCharacters < 5000)
        }
        for(chunk in " API_KEY=\"secret-cross-boundary\" end".chunked(3)) stream.append(chunk,actual::append)
        stream.finish(actual::append)
        assertEquals(business+" API_KEY=\"[redacted]\" end",actual.toString())
    }

    @Test fun veryLongCredentialValueIsDiscardedWithoutBufferingIt() {
        val stream=DiagnosticStreamRedactor(DiagnosticRedactor())
        val output=StringBuilder()
        stream.append("Authorization: Bearer ",output::append)
        repeat(10_000) { stream.append("secret".repeat(20),output::append); assertTrue(stream.bufferedCharacters < 5000) }
        stream.append("\nvisible\n",output::append);stream.finish(output::append)
        assertEquals("[redacted header]\nvisible\n",output.toString())
    }

    @Test fun encodedJsonCredentialsAndArbitraryWhitespaceAreRedactedAcrossBoundaries() {
        val nested=JSONObject().put("arguments",JSONObject().put("apiKey","encoded-private-value")
            .put("subject","business retained").toString()).toString()
        val source=nested+"\nAPI_KEY"+" ".repeat(2000)+"="+" ".repeat(2000)+"whitespace-private-value\nvisible"
        val stream=DiagnosticStreamRedactor(DiagnosticRedactor())
        val output=StringBuilder()
        for (chunk in source.chunked(17)) stream.append(chunk,output::append)
        stream.finish(output::append)
        val first=JSONObject(output.lineSequence().first()).getString("arguments")
        assertEquals("[redacted]",JSONObject(first).getString("apiKey"))
        assertEquals("business retained",JSONObject(first).getString("subject"))
        assertFalse(output.contains("whitespace-private-value"))
        assertTrue(output.endsWith("\nvisible"))
    }

    @Test fun eventDigestIsStableForJsonNumericRepresentationsAndDetectsEnvelopeDamage() {
        log().use { recorder ->
            val context=recorder.context("numbers","test",JSONObject().put("numeric",1.0))
            completed(context)
            assertTrue(recorder.readTraceReport("numbers").getBoolean("storageComplete"))
            val file=File(recorder.storageDirectory,"traces/numbers").listFiles()!!.single { it.extension == "jsonl" }
            val event=JSONObject(file.readText())
            event.put("outcome","failed")
            file.writeText(event.toString()+"\n")
            val report=recorder.readTraceReport("numbers")
            assertFalse(report.getBoolean("storageComplete"))
            assertEquals(0,report.getJSONArray("events").length())
            assertTrue(report.getJSONArray("issues").toString().contains("digest mismatch"))
        }
    }

    @Test fun correlationIndexFindsActualBindingsAndRebuildsAfterCacheDamage() {
        val root=temporary.newFolder()
        log(root).use { recorder ->
            val context=recorder.context("capture-origin","capture",JSONObject().put("captureId","capture-1"))
            context.event("capture.bound",JSONObject().put("captureId","capture-1").put("submissionId","submission-1"))
            recorder.ioStats.reset()
            assertEquals(listOf("capture-origin"),recorder.findTraces("submissionId","submission-1"))
            assertEquals(1,recorder.ioStats.findTracesCalls)
            assertTrue(recorder.ioStats.directoriesListed > 0)
            assertTrue(recorder.ioStats.filesInspected > 0)
            assertTrue(recorder.ioStats.findTracesNanos > 0)
            assertEquals(listOf("capture-origin"),recorder.findTraces("captureId","capture-1"))
            assertTrue(recorder.findTraces("submissionId","absent").isEmpty())
            assertTrue(runCatching { recorder.findTraces("apiKey","private") }.isFailure)
            log(root).use { second ->
                completed(second.context("second-origin","capture",JSONObject().put("captureId","capture-1")))
                assertEquals(listOf("capture-origin","second-origin"),recorder.findTraces("captureId","capture-1"))
            }
        }
        File(root,"v2/index/references.json").writeText("{bad cache")
        log(root).use { reopened ->
            assertEquals(listOf("capture-origin"),reopened.findTraces("submissionId","submission-1"))
            assertEquals(listOf("capture-origin","second-origin"),reopened.findTraces("captureId","capture-1"))
        }
    }

    @Test fun repeatedCorrelationQueryDoesNotRewriteAnUnchangedValidIndex() {
        val root = temporary.newFolder()
        log(root).use { recorder ->
            completed(recorder.context("stable-index-origin", "capture", JSONObject().put("captureId", "stable-capture")))
            assertEquals(listOf("stable-index-origin"), recorder.findTraces("captureId", "stable-capture"))
            val index = File(recorder.storageDirectory, "index/references.json").toPath()
            val bytes = java.nio.file.Files.readAllBytes(index)
            // A past sentinel makes a rewrite observable even on coarse timestamp filesystems.
            // This changes only fixture metadata; the valid index bytes and source segments stay intact.
            val stamp = java.nio.file.attribute.FileTime.fromMillis(946684800000L)
            java.nio.file.Files.setLastModifiedTime(index, stamp)
            val before = java.nio.file.Files.readAttributes(index, java.nio.file.attribute.BasicFileAttributes::class.java)
            repeat(3) {
                assertEquals(listOf("stable-index-origin"), recorder.findTraces("captureId", "stable-capture"))
                assertArrayEquals("A read must preserve an already-current index", bytes, java.nio.file.Files.readAllBytes(index))
                val after = java.nio.file.Files.readAttributes(index, java.nio.file.attribute.BasicFileAttributes::class.java)
                assertEquals("Unchanged correlation queries must not rewrite the entire derived index", before.lastModifiedTime(), after.lastModifiedTime())
                if (before.fileKey() != null) assertEquals("Unchanged queries must not replace the index file", before.fileKey(), after.fileKey())
            }
        }
    }

    @Test fun preparedRedactedFactCanBeDeliveredAfterEvidenceStorageRecovers() {
        val root=temporary.newFolder()
        log(root).use { recorder ->
            File(recorder.storageDirectory,"traces/deferred").mkdirs()
            val blocker=File(recorder.storageDirectory,"traces/deferred/evidence")
            blocker.writeText("simulate unavailable evidence volume")
            val context=recorder.context("deferred","business",spanId="committed-span")
            context.registerSecrets("private-prepared-credential")
            val prepared=context.prepare("trace.finished",JSONObject().put("result","ok")
                .put("text","business private-prepared-credential"),"ok",eventId="committed-event",
                occurredAtUtc="2026-11-28T00:00:00Z")
            assertFalse(prepared.getJSONObject("dataRef").getBoolean("complete"))
            assertTrue(prepared.has("pendingData"))
            assertFalse(prepared.toString().contains("private-prepared-credential"))
            val committed=File(root,"committed-outbox.json")
            committed.writeText(prepared.toString())
            assertNull(recorder.publish(JSONObject(committed.readText())))
            assertTrue(blocker.delete())
            val event=recorder.publish(JSONObject(committed.readText()))!!
            assertFalse(event.has("pendingData"))
            assertEquals(prepared.getJSONObject("dataRef").getString("sha256"),event.getJSONObject("dataRef").getString("sha256"))
            assertEquals("2026-11-28T00:00:00Z",event.getString("atUtc"))
            assertEquals("business [redacted]",JSONObject(recorder.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)).getString("text"))
            log(root).use { reopened ->
                assertNotNull(reopened.publish(JSONObject(committed.readText())))
                assertEquals(1,reopened.readTrace("deferred").length())
                assertFalse(reopened.status().getBoolean("complete"))
            }
        }
    }
}

object DiagnosticCrashFixture {
    @JvmStatic fun main(args:Array<String>) {
        val log=DiagnosticLog(File(args.single()),"crash-fixture")
        val context=log.context("crashed","fixture")
        context.event("trace.started",JSONObject().put("profile","system").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
        context.openTextCapture("unfinished").append("received\n")
        Runtime.getRuntime().halt(23)
    }
}
