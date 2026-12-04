package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRunMonitor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentScope
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentStateSpec
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow

import com.mindtravel.reduction.runtime.api.workflow.StaffExecutionReceipt
import com.mindtravel.reduction.runtime.api.tasks.DispatchEvent
import com.mindtravel.reduction.runtime.api.tasks.DispatchPhase
import com.mindtravel.reduction.runtime.api.tasks.WorkflowEvent
import com.mindtravel.reduction.runtime.api.tasks.WorkflowState
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentHarness
import com.mindtravel.reduction.plugin.harness.legacy.core.SshStaffExecutor
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class AgentHarnessTest {
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun executorsReceiveOnlyBoundWorkspaceOverrides() {
        val project = AgentDirectory("/projects/reduction", true, projectId = "reduction")
        val protected = AgentDirectory("/projects/reduction/review", false)
        val personal = AgentDirectory("/projects/personal", false, projectId = "personal")
        val grants = listOf(personal, protected, project)
        fun selected(root: String, rules: List<AgentDirectory> = grants) =
            com.mindtravel.reduction.runtime.permissions.workspaceDirectories(root, rules)
        assertEquals(listOf(project, protected), selected(project.path))
        assertEquals(listOf(personal), selected(personal.path))
        assertTrue(selected("~/reduction-agents/scratch").isEmpty())
        assertTrue(runCatching { selected(project.path, grants + personal.copy(path = project.path + "/private")) }.isFailure)
    }

    @Test fun artifactCompletionNeedsHostReceiptForEveryDeclaredFile() {
        val launcher = FakeLauncher()
        fun add(name: String) = runs.add(name, "notes", "/notes", name,
            outputs = listOf("result/evidence.txt"), phase = DispatchPhase.Observed)
        val first = add("first")
        assertFalse(first.write)
        launcher.status("STATE done 0\n${eventFrames(textEvent)}\n")
        poll(launcher)
        assertEquals(AgentRuns.FAILED, first.outcome)
        assertTrue(first.result.contains("未收到"))
        val second = add("second")
        val hash = "a".repeat(64)
        launcher.status("STATE done 0\n${eventFrames(textEvent)}\nARTIFACT $hash result/evidence.txt\n")
        poll(launcher)
        assertEquals(AgentRuns.REVIEW, second.outcome)
        assertEquals("SHA-256 $hash", second.evidenceRefs["artifact/result/evidence.txt"])
    }

    private fun repositoryFile(relative: String): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { it.resolve(relative) }.firstOrNull(File::isFile)
            ?: error("Missing repository file: $relative")

    @Test
    fun readReportCanRecoverFromEarlierCommandFailureWithoutAWriteReceipt() {
        fun cmd(id: Int, status: String, code: Int) = """{"type":"item.completed","item":{"type":"command_execution","id":"$id","command":"check","status":"$status","exit_code":$code}}"""
        val failure = cmd(1,"failed",1)
        val success = cmd(2,"completed",0)
        val report = """{"type":"item.completed","item":{"type":"agent_message","text":"盘点报告"}}"""
        val events = "STATE done 0\n${eventFrames(failure, success, report)}"
        val launcher = FakeLauncher()
        runs.add("r1","research","/tmp/research","盘点", phase = DispatchPhase.Observed)
        launcher.status(events)
        poll(launcher)
        assertEquals(AgentRuns.REVIEW,runs.find(1)!!.outcome)
        assertTrue(runs.find(1)!!.result.startsWith("盘点报告"))
        assertTrue(StaffExecutionReceipt.parse(events).diagnostics.contains(failure))
        val limitedRead = StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(success, failure, report)}")
        assertTrue(limitedRead.succeededFor(false))
        assertFalse(limitedRead.succeededFor(true))
        assertFalse(StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(failure, report)}").succeededFor(false))
        assertFalse(StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(report, failure, success)}").succeeded)
        runs.add("r2","research","/tmp/research","修改",write=true, phase = DispatchPhase.Observed)
        poll(launcher)
        assertEquals(AgentRuns.FAILED,runs.find(2)!!.outcome)
    }

    @Test
    fun publishedDiagramsMatchRuntimeRules() {
        val doc = repositoryFile("docs/overview/interaction-states-simple.html").readText()
        val diagrams = doc.substringAfter("<!-- agent-state-spec -->").substringBefore("<!-- /agent-state-spec -->").trim()
        assertEquals(AgentStateSpec.diagrams(), diagrams)
        for (event in WorkflowEvent.entries) for (state in WorkflowState.entries) {
            if (state in event.sources) assertEquals(event.target,event.apply(state))
            else assertTrue(runCatching { event.apply(state) }.isFailure)
        }
        for (event in DispatchEvent.entries) for (phase in DispatchPhase.entries) {
            if (phase in event.sources) assertEquals(event.target,event.apply(phase))
            else assertTrue(runCatching { event.apply(phase) }.isFailure)
        }
    }

    @Test
    fun reopeningFailedWorkflowDoesNotInferAClaimFromOldErrorText() {
        val file = File(FakeLauncher().dir, "workflow.json")
        val original = """{"plans":{"p":{"title":"audit","nodes":[{"id":"n","title":"audit","task":"read","kind":"work","deps":[],"status":"失败","runNumber":7,"attempts":1,"result":"","evidence":"","error":"重启时中断","updatedAt":1}],"createdAt":1,"updatedAt":1}}}"""
        file.writeText(original)

        val restored = AgentWorkflow(file).plan("p")!!.nodes.getValue("n")
        assertEquals(AgentWorkflow.FAILED, restored.status)
        assertEquals(7, restored.runNumber)
        assertEquals("重启时中断", restored.error)
        assertEquals(original, file.readText())
    }

    @Test
    fun restartPreservesClaimAndOnlyNotSentAttemptsAreReleased() {
        val launcher = FakeLauncher()
        val file = File(launcher.dir, "workflow.json")
        val workflow = AgentWorkflow(file)
        val spec = """[{"id":"n1","task":"audit"},{"id":"n2","task":"next","deps":["n1"]}]"""
        assertTrue(workflow.define("test","audit",spec).ok)
        assertTrue(workflow.start("test","n1",1).ok)
        val run = runs.add("first","research","/home/u/agents/research","audit",
            workflowId="test",nodeId="n1",phase=DispatchPhase.Sending)
        val restored = AgentWorkflow(file)
        assertEquals(AgentWorkflow.RUNNING, restored.plan("test")!!.nodes["n1"]!!.status)
        launcher.status("STATE unknown")
        poll(launcher, workflow = restored)
        assertTrue(restored.ready("test").isEmpty())
        runs.dispatchPhase(run, DispatchEvent.NeverStarted,"sandbox unavailable")
        runs.end(run,AgentRuns.FAILED,"sandbox unavailable")
        restored.finishByRun(run.number,false,"sandbox unavailable")
        poll(launcher, workflow = restored)
        assertEquals(listOf("n1"),restored.ready("test").map { it.id })
        assertEquals("",restored.plan("test")!!.nodes["n1"]!!.result)
        restored.dispatchAvailability("test","n1",0,"environment offline")
        assertEquals(AgentWorkflow.WAIT_ENV,AgentWorkflow(file).plan("test")!!.nodes["n1"]!!.status)
        poll(launcher, workflow = restored)
        assertTrue(restored.start("test","n1",2).ok)
        poll(launcher, workflow = restored)
        assertEquals(2,restored.plan("test")!!.nodes["n1"]!!.runNumber)
        assertFalse(launcher.launchRequested())
        assertEquals(0,restored.plan("test")!!.done())
    }

    @Test
    fun nativeCommandRequiresSuccessfulTerminalEventForEvidence() {
        val start = """{"type":"item.started","item":{"type":"command_execution","id":"item_5","command":"cmp a b"}}"""
        val done = """{"type":"item.completed","item":{"type":"command_execution","id":"item_5","command":"cmp a b","status":"completed","exit_code":0,"aggregated_output":""}}"""
        val reply = """{"type":"item.completed","item":{"type":"agent_message","text":"compared"}}"""
        val result = StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(start, done, reply)}")
        assertTrue(result.succeeded)
        assertEquals(done, result.toolEvidence["tool/item_5"])
        assertEquals("compared", result.said)
        assertFalse(StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(start)}").succeeded)
        val failed = done.replace("exit_code\":0", "exit_code\":1")
        assertFalse(StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(start, failed)}").succeeded)
    }

    @Test
    fun completedReportAndPicturesSurviveRestart() {
        val file = File(Files.createTempDirectory("agent-delivery").toFile(), "runs.json")
        val ledger = testAgentRuns(file)
        val run = ledger.add("t1", "notes", "/home/u/agents/notes", "查图", phase = DispatchPhase.Observed)
        val images = listOf(ChatImage("chart.png", "image/png", "QUJD"))
        ledger.end(run, AgentRuns.REVIEW, "结果", report = "完整报告", images = images)
        val restored = testAgentRuns(file)
        assertEquals("完整报告", restored.find(1)?.deliveryReport)
        assertEquals(images, restored.find(1)?.deliveryImages)
    }

    @Test
    fun terminalReportRetainsTimeoutAndVerbatimStderr() {
        val raw = "curl: first line\n=====RESULT FILE=====\nWindows socket error"
        val encoded = java.util.Base64.getEncoder().encodeToString(raw.toByteArray())
        val launcher = FakeLauncher()
        runs.add("expired", "notes", "/data/notes", "超时测试", write = true, phase = DispatchPhase.Observed)
        launcher.status("STATE done 124\nSTDERR64 $encoded")
        poll(launcher)
        assertEquals(AgentRuns.TIMED_OUT, runs.find(1)?.outcome)
        assertTrue(requireNotNull(runs.find(1)?.deliveryReport).contains(raw))
    }

    @Test
    fun reservedButUnsentIntentIsRecoveredWithoutStartingAStaff() {
        val l = FakeLauncher()
        val r = runs.add("attempt-0", "notes", "/notes", "write", write = true)
        poll(l)
        assertEquals(AgentRuns.FAILED, r.outcome)
        assertEquals("not_sent", r.phase)
        assertFalse(l.launchRequested())
    }

    @Test
    fun persistedLedgerAcceptanceRepairsAnInterruptedWorkflowProjection() {
        val dir = Files.createTempDirectory("review-projection").toFile()
        val ledgerFile = File(dir, "runs")
        val flowFile = File(dir, "flow")
        val ledger = testAgentRuns(ledgerFile)
        val wf = AgentWorkflow(flowFile)
        assertTrue(wf.define("p", "plan", """[{"id":"a","title":"A","task":"first"},{"id":"b","title":"B","task":"second","deps":["a"]}]""").ok)
        val r = ledger.add("id", "notes", "/notes", "first", workflowId = "p", nodeId = "a", phase = DispatchPhase.Observed)
        wf.start("p", "a", r.number)
        r.evidenceRefs = mapOf("reply/1" to "checked")
        ledger.end(r, AgentRuns.REVIEW)
        wf.finishByRun(r.number, true, "checked")
        val proof = """[{"item":1,"verdict":"PASS","reason":"checked","ref":"reply/1"}]"""
        assertTrue(ledger.accept(r.number, proof))
        assertTrue(wf.ready("p").isEmpty())
        val restored = AgentWorkflow(flowFile)
        poll(FakeLauncher(), testAgentRuns(ledgerFile), restored)
        assertEquals(listOf("b"), restored.ready("p").map { it.id })
        assertEquals(proof, restored.plan("p")!!.nodes.getValue("a").evidence)
    }

    @Test
    fun aLostStopResponseIsResolvedOnlyByTheHostsConfirmation() {
        val l = FakeLauncher()
        val r = runs.add("id", "notes", "/notes", "stop", phase = DispatchPhase.Observed)
        l.status("STATE unknown")
        poll(l)
        assertFalse(r.finished)
        l.status("STATE cancelled")
        poll(l)
        assertEquals(AgentRuns.STOPPED, r.outcome)
    }

    private fun poll(launcher: FakeLauncher, ledger: AgentRuns = runs, workflow: AgentWorkflow = AgentWorkflow()) {
        AgentRunMonitor({ SshStaffExecutor(LocalShell(), PcProfile("host", 22, "user")) { launcher.script } },
            { error("Unexpected workspace script") }, ledger, workflow).poll(com.mindtravel.reduction.runtime.config.AppSettings())
    }

    private fun harness(script: String) =
        AgentHarness(SshStaffExecutor(LocalShell(), PcProfile("host", 22, "user")) { script })

    private fun eventFrames(vararg events: String): String =
        StaffExecutionReceipt.eventFrames(events.joinToString("\n").toByteArray(), terminal = true).trimEnd('\n')

    /** Runs the status and stop protocol against pre-existing fixture records. */
    private inner class FakeLauncher {
        val dir: File = fixtures.newFolder()
        val script = """
            d='${dir.absolutePath}'
            case "${'$'}1" in
              start) touch "${'$'}d/launch-requested"; exit 2 ;;
              status) cat "${'$'}d/status" ;;
              stop) echo "${'$'}3" > "${'$'}d/stopped"; echo STOPPED ;;
            esac
        """.trimIndent() + "\n"

        fun status(text: String) = File(dir, "status").writeText(text)
        fun launchRequested(): Boolean = File(dir, "launch-requested").isFile
        fun stopped(): String = File(dir, "stopped").takeIf { it.isFile }?.readText()?.trim().orEmpty()
    }

    /** One registry for the whole test, as in the app: it outlives each tool. */
    private val runs = testAgentRuns()

    private val textEvent = """{"type":"text","part":{"type":"text","text":"做完了。"}}"""
    private val toolEvent =
        """{"type":"tool","part":{"type":"tool","tool":"bash","callID":"c1","state":{"status":"completed","input":{"command":"ls -la"}}}}"""

    @Test
    fun abortedToolReturnsTheEntireEventEvenWithZeroProcessExit() {
        val event = """{"type":"tool_use","part":{"type":"tool","tool":"bash","callID":"call1","state":{"status":"error","input":{},"error":"Tool execution aborted","metadata":{"interrupted":true}}}}"""
        val result = StaffExecutionReceipt.parse("STATE done 0\n${eventFrames(event)}\n")
        assertEquals(listOf(event), result.errors)
        assertFalse(result.succeeded)
    }

    @Test
    fun legacyStatusAndStopKeepTheRecordedArguments() {
        val received = fixtures.newFile("legacy-control-arguments")
        val script = """
            printf '%s\n' "${'$'}@" >> ${AgentHarness.quote(received.absolutePath)}
            case "${'$'}1" in
              status) printf 'STATE done 0\n' ;;
              stop) printf 'ALREADY_ENDED\n' ;;
              *) exit 2 ;;
            esac
        """.trimIndent()
        val run = harness(script)
        val folder = "/home/someone/My 'Project'"
        val attempt = "recorded-attempt"

        assertTrue(run.progress(folder, attempt).terminationConfirmed)
        assertFalse(run.stop(folder, attempt))
        assertEquals(listOf("status", folder, attempt, "stop", folder, attempt), received.readLines())
    }

    @Test
    fun packagedShellReadsLegacyReceiptsAndRejectsLaunch() {
        val script = requireNotNull(javaClass.getResourceAsStream("/harness/run-agent.sh")).bufferedReader().use { it.readText() }
        val home = fixtures.newFolder("legacy-shell")
        val workspace = File(home, "workspace").apply { check(mkdir()) }
        val attempt = "historical-attempt"
        val record = File(home, ".local/share/reduction-agents/workspace/runs/$attempt")
        val result = File(record, "result").apply { check(mkdirs()) }
        File(record, "exit").writeText("0\n")
        File(record, "events.jsonl").writeText("$textEvent\n")
        File(record, "outputs").writeText("result/proof.txt\n")
        File(result, "result.md").writeText("historic receipt")
        val proof = "retained evidence".toByteArray()
        File(result, "proof.txt").writeBytes(proof)
        val hash = MessageDigest.getInstance("SHA-256").digest(proof).joinToString("") { "%02x".format(it) }

        val executor = SshStaffExecutor(LocalShell(home), PcProfile("fixture", 22, "user")) { script }
        val progress = executor.progress(workspace.canonicalPath, attempt)
        assertTrue(progress.terminationConfirmed)
        assertEquals("historic receipt", progress.resultFile)
        assertEquals(listOf(textEvent), progress.sourceEvents)
        assertEquals(hash, progress.artifacts["result/proof.txt"])
        assertFalse(executor.stop(workspace.canonicalPath, attempt))
        assertFalse(File(record, "stop-confirmed").exists())

        val entriesBefore = home.walkTopDown().map { it.relativeTo(home).path }.toSet()
        val process = ProcessBuilder("sh", "-s", "--", "start", "plan", workspace.canonicalPath, "retired")
            .redirectErrorStream(true).apply { environment()["HOME"] = home.canonicalPath }.start()
        try {
            process.outputStream.use { it.write(script.toByteArray()) }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(2, process.exitValue())
            assertTrue(process.inputStream.bufferedReader().use { it.readText() }.contains("只支持 status、stop 或 changes"))
            assertEquals(entriesBefore, home.walkTopDown().map { it.relativeTo(home).path }.toSet())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun progressIsReadFromTheEvents() {
        val progress = StaffExecutionReceipt.parse("STATE running\n${eventFrames(toolEvent, textEvent)}\n")
        assertEquals(StaffExecutionReceipt.State.RUNNING, progress.state)
        assertEquals(listOf("bash: ls -la（completed）"), progress.steps)
        assertEquals("做完了。", progress.said)
    }

    @Test
    fun aModelErrorIsReportedNotSwallowed() {
        val error = """{"type":"error","error":{"name":"APIError","data":{"message":"Insufficient Balance (request_id: x)","statusCode":402}}}"""
        val progress = StaffExecutionReceipt.parse("STATE done 1\n${eventFrames(error)}\n")
        assertFalse(progress.succeeded)
        assertEquals(listOf(error), progress.errors)
    }

    @Test
    fun interruptionAndFailureDetailsSurviveRestart() {
        val launcher = FakeLauncher()
        val file = File(launcher.dir, "runs.json")
        val ledger = testAgentRuns(file)
        ledger.add("t1", "research", "/home/u/agents/research", "probe", phase = DispatchPhase.Observed)
        launcher.status("STATE unknown")
        poll(launcher, ledger)
        assertEquals(1, ledger.unfinished().size)
        launcher.status("STATE interrupted\nharness：执行器已退出")
        poll(launcher, ledger)
        assertEquals(AgentRuns.LOST, ledger.find(1)?.outcome)
        val recovered = testAgentRuns(file)
        val interrupted = requireNotNull(recovered.find(1))
        assertEquals(AgentRuns.LOST, interrupted.outcome)
        assertTrue(interrupted.result.contains("执行器已退出"))
    }

    @Test
    fun writeTaskWithOnlyAPlanCannotPassDeliveryCheck() {
        val launcher = FakeLauncher()
        runs.add("t1", "notes", "/home/u/agents/notes", "改界面", write = true, phase = DispatchPhase.Observed)
        launcher.status("STATE done 0\n${eventFrames(textEvent)}")
        poll(launcher)
        assertTrue(requireNotNull(runs.find(1)?.deliveryReport).contains("缺少 DONE 回执"))
        assertEquals(AgentRuns.FAILED, runs.find(1)?.outcome)
        runs.add("t2", "notes", "/home/u/agents/notes", "改界面", write = true, phase = DispatchPhase.Observed)
        launcher.status("STATE done 0\nMOUNT_WARNING 目录 /notes 缺少 writable\n=====RESULT FILE=====\nDONE\n测试命令及输出")
        poll(launcher)
        val report = requireNotNull(runs.find(2)?.deliveryReport)
        assertTrue(report.contains("测试命令及输出"))
        assertTrue(report.contains("目录 /notes 缺少 writable"))
        assertEquals(AgentRuns.REVIEW, runs.find(2)?.outcome)
        assertFalse(runs.accept(2, ""))
        assertFalse(runs.accept(2, """[{"item":1,"ref":"missing","verdict":"PASS","reason":"断言"}]"""))
        runs.find(2)!!.evidenceRefs = mapOf("tool/check" to "测试输出")
        val selfReview = """[{"item":1,"ref":"tool/check","verdict":"PASS","reason":"核对测试输出"}]"""
        assertFalse(runs.accept(2, selfReview))
        val independent = runs.add("verify3", "notes", "/home/u/agents/notes", "查验", reviewOf = 2)
        independent.reviewVerdict = "PASS"
        runs.end(independent, AgentRuns.REVIEW)
        val evidence = """[{"item":1,"ref":"tool/check","reviewer":3,"verifyRef":"tool/readback","verdict":"PASS","reason":"核验测试输出"}]"""
        assertFalse(runs.accept(2, evidence))
        independent.evidenceRefs = mapOf("tool/readback" to "实际读回")
        assertTrue(runs.accept(2, evidence))
        assertEquals(AgentRuns.DONE, runs.find(2)?.outcome)
    }

    @Test
    fun runNumbersAndRecordsSurviveARestart() {
        val file = File(Files.createTempDirectory("runs").toFile(), "runs.json")
        val first = testAgentRuns(file)
        first.add("t1", "research", "/a/research", "查甲\n第二行")
        first.end(first.add("t2", "notes", "/a/notes", "查乙", write = true), AgentRuns.DONE, "乙的结果")

        val again = testAgentRuns(file)
        assertEquals(listOf(1), again.unfinished().map { it.number })
        assertEquals("查甲", again.find(1)!!.title)
        assertEquals("查甲\n第二行", again.find(1)!!.task)
        assertEquals(listOf("/a/notes", "完成", "乙的结果"), again.find(2)!!.let { listOf(it.folder, it.outcome, it.result) })
        assertEquals(3, again.add("t3", "research", "/a/research", "查丙").number)
    }

    @Test
    fun theFirstEndingRecordedIsTheOneThatStays() {
        val runs = testAgentRuns()
        val run = runs.add("t1", "research", "/a/research", "查甲")
        runs.end(run, AgentRuns.DONE, "结果")
        runs.end(run, AgentRuns.LOST, "别的")
        assertEquals(listOf("完成", "结果"), listOf(run.outcome, run.result))
    }

    @Test
    fun picturesLeftBesideTheResultComeBackAsPicturesAndTheWordsAreAsBefore() {
        val plain = "STATE done 0\n${eventFrames(textEvent)}\n\n=====RESULT FILE=====\n结果文件"
        val before = StaffExecutionReceipt.parse(plain)
        val after = StaffExecutionReceipt.parse(
            plain + "\n=====IMAGE chart.png image/png=====\nQUJD\nREVG\n=====IMAGE SKIPPED huge.png=====\n" +
                "\n=====IMAGE photo.jpg image/jpeg=====\nR0hJ"
        )
        // What came back in words is untouched by the pictures after it.
        assertEquals(listOf(before.said, before.resultFile, before.content), listOf(after.said, after.resultFile, after.content))
        assertEquals("结果文件", after.resultFile)
        assertTrue(before.images.isEmpty() && before.skippedImages.isEmpty())
        assertEquals(
            listOf(ChatImage("chart.png", "image/png", "QUJDREVG"), ChatImage("photo.jpg", "image/jpeg", "R0hJ")),
            after.images
        )
        assertEquals(listOf("huge.png"), after.skippedImages)
    }

    @Test
    fun pollingPreservesTheFinishedRunsPicturesAndReport() {
        val runs = testAgentRuns()
        val launcher = FakeLauncher()
        launcher.status("STATE running\n")
        runs.add("fixture", "notes", "/notes", "画一张图", phase = DispatchPhase.Observed)
        launcher.status("STATE done 0\n${eventFrames(textEvent)}\n\n=====IMAGE chart.png image/png=====\nQUJD")
        poll(launcher, runs)
        val finished = requireNotNull(runs.find(1))
        assertEquals(listOf(ChatImage("chart.png", "image/png", "QUJD")), finished.deliveryImages)
        val report = requireNotNull(finished.deliveryReport)
        assertTrue(report, report.startsWith("【待验收】任务 1\n做完了。") && report.contains("附图 1 张") && report.contains("chart.png"))
        // The record keeps the words; the picture is not stored in it.
        assertFalse(runs.find(1)!!.result.contains("QUJD"))
    }

    @Test
    fun picturesFromThePageAreReadAndWhatIsNotAPictureIsLeftOut() {
        val read = ChatImage.listFromJson(
            """[{"name":"照片","mediaType":"image/jpeg","base64":"QUJD"},{"name":"x","mediaType":"text/html","base64":"QUJD"},
               {"mediaType":"image/png","base64":"REVG"},{"name":"空","mediaType":"image/png","base64":""}]"""
        )
        assertEquals(listOf(ChatImage("照片", "image/jpeg", "QUJD"), ChatImage("图片 3", "image/png", "REVG")), read)
        assertTrue(ChatImage.listFromJson("不是 JSON").isEmpty())
        val many = "[" + (1..9).joinToString(",") { """{"name":"p$it","mediaType":"image/png","base64":"QUJD"}""" } + "]"
        assertEquals(ChatImage.MAX_PER_MESSAGE, ChatImage.listFromJson(many).size)
    }

    @Test
    fun aMessageWithPicturesIsSentAsTextAndPicturesAndOneWithoutIsSentAsBefore() {
        val plain = ChatMessage(Role.USER, "看看").toJson()
        assertEquals("看看", plain.get("content"))
        val parts = ChatMessage(Role.USER, "看看", images = listOf(ChatImage("a.png", "image/png", "QUJD"))).toJson().getJSONArray("content")
        assertEquals(2, parts.length())
        assertEquals("看看", parts.getJSONObject(0).getString("text"))
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals("data:image/png;base64,QUJD", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }

    @Test
    fun declaredRegionsAreComparedByFileAndTheWholeRecordSurvivesARestart() {
        val file = File(Files.createTempDirectory("conflicts").toFile(), "runs.json")
        val runs = testAgentRuns(file)
        val running = runs.add("t1", "project", "/a/project", "改界面", write = true, scope = listOf("app/a.kt:10-20"))
        assertTrue(AgentScope.overlaps(listOf("app/a.kt:30-40"), listOf("app/a.kt:10-20")))
        assertFalse(AgentScope.overlaps(listOf("app/b.kt:30-40"), listOf("app/a.kt:10-20")))
        assertEquals(listOf("src"), AgentScope.shared(listOf("src"), listOf("child.kt:2"), "/repo", "/repo/src"))
        assertEquals(listOf("src/A.kt"), AgentScope.shared(listOf("src/A.kt"), listOf("../SRC/a.kt"), "C:/repo", "c:/Repo/work"))
        assertTrue(AgentScope.shared(listOf("src"), listOf("sibling.kt"), "/repo", "/repo/src-other").isEmpty())
        runs.recordConflict("/a/project", listOf("app/a.kt:30-40"), running, "改设置\n约束：只改设置")
        val again = testAgentRuns(file)
        assertEquals(listOf("app/a.kt:10-20"), again.find(1)!!.scope)
        val conflict = again.conflictRecords().single()
        assertEquals(listOf("app/a.kt:30-40", "改设置\n约束：只改设置"), listOf(conflict.declared, conflict.task))
    }
}
