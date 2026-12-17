package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.PictureSummary
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SuperAgentPictureHistoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val info = SessionInfo("worker-pictures", "/isolated/workspace", "Screens", SessionRole.worker)

    private fun image(n: Int) = ChatImage("screen-$n.png", "image/png", "cGljLS$n")
    private fun storedMessage(id: String, role: String, content: String?, images: List<ChatImage> = emptyList()) =
        SessionMessage(id, JSONObject().put("role", role).put("content", content ?: JSONObject.NULL)
            .put("toolCalls", JSONArray()).put("toolCallId", JSONObject.NULL)
            .put("images", JSONArray(images.map { JSONObject().put("name", it.name).put("mediaType", it.mediaType).put("base64", it.base64) })),
            JSONObject().put("kind", "native-session").put("event", if (images.isNotEmpty()) "tool_picture_assembly" else "model_response"))

    private fun <T> get(stage: CompletionStage<T>): T = stage.toCompletableFuture().get(10, TimeUnit.SECONDS)

    private inner class Fixture(val root: File = folder.newFolder(),
                                val summaryFactory: ((SessionInfo) -> ModelSession?)? = null) : AutoCloseable {
        val inbox = SessionInbox(JdbcSqliteDatabase(File(root, "session.sqlite")))
        val control = Executors.newSingleThreadExecutor()
        val mainInputs = CopyOnWriteArrayList<ModelInput>()
        val summaryInputs = CopyOnWriteArrayList<ModelInput>()
        val summaryCalls = AtomicInteger()
        val observed = CopyOnWriteArrayList<String>()
        val diagnostics = CopyOnWriteArrayList<JSONObject>()
        val errors = ConcurrentLinkedQueue<Throwable>()
        val outputs = ConcurrentLinkedQueue<String>()
        var mainAction: (ModelInput, (ChatStreamEvent) -> Unit) -> Unit = { _, emit -> reply(emit) }
        var defaultSummary: (ModelInput, (ChatStreamEvent) -> Unit) -> Unit = { input, emit ->
            summaryInputs += input
            emit(ChatStreamEvent.Content("画面里有窗口"))
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }
        private fun summarySession() = object : ModelSession {
            override val binding = ModelBinding("fixture", "summary", "fixture")
            override fun negotiate(input: ModelInput): ModelPlan {
                summaryCalls.incrementAndGet()
                return ModelPlan(ToolEnforcement.NONE)
            }
            override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                input.cancellation.ensureActive()
                defaultSummary(input, emit)
            }
            override fun importContinuation(value: ModelContinuation) {}
            override fun exportContinuation(): ModelContinuation? = null
            override fun close() {}
        }
        val host = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = object : ModelSession {
                override val binding = ModelBinding("fixture", "main", "fixture")
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) { mainAction(input, emit) }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
            override fun pictureModel(info: SessionInfo): ModelSession? = summaryFactory?.invoke(info) ?: summarySession()
            override fun tools(info: SessionInfo, cancellation: CancelSignal) = object : HarnessTools {
                override fun declarations() = emptyList<com.mindtravel.reduction.runtime.api.model.ToolSpec>()
                override fun execute(call: ToolCall, executionId: String, requestId: String) =
                    HarnessToolResult("unused", true)
            }
            override fun systemPrompt(info: SessionInfo) = "Synthetic system prompt"
            override fun checkActive(info: SessionInfo) {}
            override fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
            override fun observe(info: SessionInfo, type: String, data: JSONObject) {
                observed += type
                diagnostics += JSONObject().put("type", type).put("data", data)
            }
            override fun modelRequest(info: SessionInfo, input: ModelInput) { mainInputs += input }
        }
        val sessions = NativeSessions(inbox, host, control)
        init {
            sessions.subscribe(object : NativeSessionListener {
                override fun error(sessionId: String, failure: Throwable) { errors += failure }
                override fun output(sessionId: String, text: String) { outputs += text }
            })
            get(sessions.ensure(info))
        }
        fun seedPictures(count: Int, from: Int = 0): List<ChatImage> = (from until from + count).map { n ->
            val picture = image(n)
            check(inbox.append(info.id, storedMessage("pic-$n", "user",
                "［程序补充，不是用户说的话］上面工具结果提到的画面，按顺序是：screen-$n.png", listOf(picture)), SessionBox.history))
            check(inbox.append(info.id, storedMessage("asst-$n", "assistant", "看到 $n"), SessionBox.history))
            picture
        }
        fun appendPicture(n: Int): ChatImage {
            val picture = image(n)
            check(inbox.append(info.id, storedMessage("pic-$n", "user",
                "［程序补充，不是用户说的话］上面工具结果提到的画面，按顺序是：screen-$n.png", listOf(picture)), SessionBox.history))
            return picture
        }
        fun seedSummary(picture: ChatImage, text: String) {
            inbox.saveState(info.id, PictureSummary.stateName(PictureSummary.pictureHash(picture)),
                JSONObject().put("summary", text).toString())
        }
        fun summaryOf(picture: ChatImage): String? = inbox.state(info.id,
            PictureSummary.stateName(PictureSummary.pictureHash(picture)))
        fun send(request: String, text: String = "继续") {
            get(sessions.prompt(info.id, request, text, DeliveryMode.Steer))
        }
        fun waitIdle() { get(sessions.whenIdle(info.id)) }
        fun awaitSummary(picture: ChatImage) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (summaryOf(picture) == null && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("summary not saved for ${picture.name}", summaryOf(picture) != null)
        }
        override fun close() {
            sessions.close(); control.shutdown(); control.awaitTermination(8, TimeUnit.SECONDS); inbox.close()
        }
    }

    private fun reply(emit: (ChatStreamEvent) -> Unit, text: String = "Done") {
        emit(ChatStreamEvent.Content(text)); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
    }

    @Test fun tenScreenshotsSendOnlyRecentImagesAndOlderOnesAsTextWithoutChangingStorage() {
        Fixture().use { f ->
            val pictures = f.seedPictures(10)
            pictures.forEachIndexed { index, picture -> f.seedSummary(picture, "画面$index") }
            val before = f.inbox.messages(info.id, SessionBox.history).map { it.message().toString() }
            f.send("r1", "继续操作")
            f.waitIdle()
            val input = f.mainInputs.last()
            val imagesSent = input.messages.sumOf { it.images.size }
            assertTrue("以图片形式出现的截图不超过 6 张，实际 $imagesSent", imagesSent in 1..6)
            val older = input.messages.filter { it.content?.endsWith("较早的画面（已省略图片）：画面0") == true }
            assertEquals(1, older.size)
            assertTrue("省略图片的消息不再带图", older.single().images.isEmpty())
            assertEquals("更早的画面按顺序都换成文字", 10 - imagesSent, input.messages.count { it.content?.contains("较早的画面（已省略图片）") == true })
            val after = f.inbox.messages(info.id, SessionBox.history).take(before.size).map { it.message().toString() }
            assertEquals("存储历史不变", before, after)
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun outgoingRequestPrefixIsByteStableBetweenPictureCuts() {
        Fixture().use { f ->
            val pictures = f.seedPictures(7)
            pictures.forEachIndexed { index, picture -> f.seedSummary(picture, "画面$index") }
            f.send("r1", "第一次")
            f.waitIdle()
            val requests = mutableListOf(f.mainInputs.last())
            for (n in 7..9) {
                f.appendPicture(n)
                f.seedSummary(image(n), "画面$n")
                f.send("r${n - 5}", "第${n - 5}次")
                f.waitIdle()
                requests += f.mainInputs.last()
            }
            for (index in 1 until requests.size) {
                val previous = requests[index - 1].messages.map { it.toJson().toString() }
                val next = requests[index].messages.map { it.toJson().toString() }
                assertTrue("request $index preserves the exact previous prefix", next.take(previous.size) == previous)
            }
            assertTrue(requests.all { input -> input.messages.sumOf { it.images.size } <= 6 })
            assertTrue("the prefix includes replaced text", requests.last().messages.any { it.content?.endsWith("较早的画面（已省略图片）：画面0") == true })
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun aSlowSummaryNeverDelaysTheTurnAndOnlyShowsAtTheNextCut() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val factory: (SessionInfo) -> ModelSession = {
            object : ModelSession {
                override val binding = ModelBinding("fixture", "slow-summary", "fixture")
                override fun negotiate(input: ModelInput): ModelPlan {
                    release.await(10, TimeUnit.SECONDS)
                    return ModelPlan(ToolEnforcement.NONE)
                }
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    input.cancellation.ensureActive()
                    val name = input.messages.flatMap { it.images }.single().name
                    emit(ChatStreamEvent.Content("概括-$name"))
                    emit(ChatStreamEvent.Finished("stop"))
                    emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
        }
        val fixture = Fixture(summaryFactory = { factory(it) })
        try {
            val pictures = fixture.seedPictures(7)
            fixture.send("r1", "不等概括")
            fixture.waitIdle()
            val first = fixture.mainInputs.last()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (fixture.outputs.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("这一轮不等待慢概括也能完成", fixture.outputs.toList() == listOf("Done"))
            assertTrue("没就绪时用占位行", first.messages.any { it.content?.endsWith("较早的画面（已省略图片）") == true })
            assertFalse("没就绪时不能出现概括", first.messages.any { it.content?.contains("概括-") == true })
            release.countDown()
            pictures.forEach(fixture::awaitSummary)
            fixture.appendPicture(7)
            fixture.send("r2", "下一次")
            fixture.waitIdle()
            val between = fixture.mainInputs.last()
            assertTrue("两次收回之间仍是占位行", between.messages.any { it.content?.endsWith("较早的画面（已省略图片）") == true })
            assertFalse("两次收回之间不换前缀", between.messages.any { it.content?.endsWith("较早的画面（已省略图片）：概括-screen-0.png") == true })
            fixture.appendPicture(8); fixture.appendPicture(9); fixture.appendPicture(10)
            fixture.send("r3", "再次收回")
            fixture.waitIdle()
            val cut = fixture.mainInputs.last()
            assertTrue("下一次收回时用上已就绪的概括",
                cut.messages.any { it.content?.endsWith("较早的画面（已省略图片）：概括-screen-0.png") == true })
            assertTrue(fixture.errors.isEmpty())
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    @Test fun aFailedSummaryIsOnlyADiagnosticAndLeavesThePlaceholder() {
        val factory: (SessionInfo) -> ModelSession = {
            object : ModelSession {
                override val binding = ModelBinding("fixture", "no-image", "fixture")
                override fun negotiate(input: ModelInput): ModelPlan =
                    throw ModelFailure(ModelFailureKind.UNSUPPORTED, "当前接入无法接收图片")
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = error("must not stream")
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
        }
        Fixture(summaryFactory = { factory(it) }).use { f ->
            f.seedPictures(7)
            f.send("r1", "继续")
            f.waitIdle()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ("picture.summary_failed" !in f.observed && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(f.observed.contains("picture.summary_failed"))
            assertTrue("失败不进入对话或错误", f.errors.isEmpty())
            val input = f.mainInputs.last()
            assertTrue(input.messages.any { it.content?.endsWith("较早的画面（已省略图片）") == true })
            assertTrue(f.diagnostics.none { it.toString().contains("must not stream") })
            assertTrue(f.outputs.toList() == listOf("Done"))
        }
    }

    @Test fun summariesSurviveRestartAndAreNotGeneratedAgain() {
        val root = folder.newFolder("pictures-restart")
        val firstCalls = AtomicInteger()
        val firstFactory: (SessionInfo) -> ModelSession = { sessionWithSummary(firstCalls) { "重启概括" } }
        val pictures = Fixture(root, summaryFactory = { firstFactory(it) }).use { f ->
            val list = f.seedPictures(2)
            f.send("r1", "生成概括")
            f.waitIdle()
            list.forEach(f::awaitSummary)
            list
        }
        assertTrue(firstCalls.get() >= 2)
        val secondCalls = AtomicInteger()
        Fixture(root, summaryFactory = { sessionWithSummary(secondCalls) { "不应再调用" } }).use { f ->
            f.send("r2", "重启后")
            f.waitIdle()
            Thread.sleep(400)
            assertEquals("重启后不重复生成", 0, secondCalls.get())
            pictures.forEach { picture ->
                assertTrue(f.summaryOf(picture)!!.contains("重启概括"))
            }
            assertEquals(2, f.mainInputs.last().messages.sumOf { it.images.size })
            assertTrue(f.errors.isEmpty())
        }
    }

    private fun sessionWithSummary(calls: AtomicInteger, answer: () -> String) = object : ModelSession {
        override val binding = ModelBinding("fixture", "counted-summary", "fixture")
        override fun negotiate(input: ModelInput): ModelPlan {
            calls.incrementAndGet()
            return ModelPlan(ToolEnforcement.NONE)
        }
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
            emit(ChatStreamEvent.Content(answer()))
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }
        override fun importContinuation(value: ModelContinuation) {}
        override fun exportContinuation(): ModelContinuation? = null
        override fun close() {}
    }

    @Test fun theSamePictureContentIsSummarizedOnlyOnce() {
        Fixture().use { f ->
            val image = image(0)
            for (name in listOf("one.png", "two.png")) {
                val copy = image.copy(name = name)
                check(f.inbox.append(info.id, storedMessage("dup-$name", "user", "画面", listOf(copy)), SessionBox.history))
            }
            f.send("r1", "继续")
            f.waitIdle()
            f.awaitSummary(image)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (f.summaryCalls.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            Thread.sleep(300)
            assertEquals("同一内容只概括一次", 1, f.summaryCalls.get())
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun theSummaryRequestHasNoToolsKeepsTheImageIsLimitedAndStaysOutOfTheConversation() {
        Fixture().use { f ->
            f.defaultSummary = { input, emit ->
                f.summaryInputs += input
                emit(ChatStreamEvent.Content("聊".repeat(200)))
                emit(ChatStreamEvent.Finished("stop"))
                emit(ChatStreamEvent.Done)
            }
            val picture = f.appendPicture(0)
            f.send("r1", "看看画面")
            f.waitIdle()
            f.awaitSummary(picture)
            val input = f.summaryInputs.single()
            assertTrue("概括请求不带工具", input.tools.isEmpty())
            assertEquals(ToolRequirement.NONE, input.requirement)
            assertEquals(listOf(picture.base64), input.messages.flatMap { it.images }.map { it.base64 })
            assertEquals(listOf("Done"), f.outputs.toList())
            val stored = JSONObject(f.summaryOf(picture)!!).getString("summary")
            assertEquals(120, stored.codePointCount(0, stored.length))
            assertTrue("概括不以工具调用或助手消息进入历史", f.inbox.messages(info.id, SessionBox.history)
                .none { it.message().optString("role") == "assistant" && it.message().optString("content").contains("聊聊") })
            assertTrue(f.errors.isEmpty())
        }
    }
}
