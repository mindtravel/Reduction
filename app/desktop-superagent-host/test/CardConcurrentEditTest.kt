package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceProviders
import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceToolFactory
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceBusinessResources
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardToolProvider
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.runtime.tool.ToolMaterials
import com.mindtravel.reduction.runtime.tool.ToolProvider
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CardConcurrentEditTest {
    @get:Rule val temporary = TemporaryFolder()

    private val versionMessage = "卡片在你读过之后被改了"
    private val overwriteWarning = "不要用旧内容覆盖"

    private class Fixture(val root: File, grant: WorkspaceGrant = WorkspaceGrant(card = setOf("read", "edit", "deliver", "export"))) {
        val cards = CardRepository(PersonalStore(JdbcLedger(File(root, "personal.sqlite3"))), File(root, "cards"))
        val platform: CompanyPlatform = TestCompanyPlatform(root)
        val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = "personal"))
        }
        val sources = CardSources(File(root, "mounts.json").apply {
            parentFile.mkdirs()
            writeText(JSONObject().put("Work", root.path).toString())
        })
        val policy = WorkspaceCardPolicy(platform, "personal", root, { settings }, sources, emptyList(), { grant },
            roots = { listOf(root.toPath().toRealPath() to true) })
        val catalog: ToolCatalog
        val notifications = CopyOnWriteArrayList<String>()

        init {
            val work = File(root, "work").apply { mkdirs() }
            val state = File(root, "state").apply { mkdirs() }
            val objects = File(state, "materials").apply { mkdirs() }
            val binding = ToolBinding(
                project = "personal",
                workspace = WorkspaceAccess(root.canonicalPath, WorkspacePermission.WRITE, emptyList()),
                executionDirectory = work,
                stateDirectory = state,
                materials = ToolMaterials(objects, JSONObject()),
                signal = CancelSignal(),
                grants = { grant },
                checkActive = {},
                authorize = { _, _ -> },
                nestedExecutionId = { invocation, ordinal -> invocation.executionId + "/nested/" + ordinal },
                operationId = { invocation, _ -> invocation.executionId },
                freezeCard = { id, card -> ToolCardSnapshot(id, card.title, card.hash, card.cardId) }
            )
            val factory = DesktopWorkspaceToolFactory(platform) { context, tools ->
                val card = ManagedCardToolProvider(
                    tools,
                    { CardTool(cards, CardFiles(platform, cards, File(root, "exports")), settings, sources, PromptPack, libraryRoot = root) },
                    policy,
                    context::operationId,
                    context::delivered,
                    { _, _ -> },
                    {},
                    PromptPack,
                    // These cases are about stale versions: the edits are ones the user asked for.
                    userAsked = { true }
                )
                DesktopWorkspaceProviders(card, ToolProvider { emptyList() }, WorkspaceBusinessResources(emptyList())) {}
            }
            catalog = factory.create(binding)
            cards.onChange = { notifications.add(it) }
        }

        fun call(arguments: JSONObject): ToolExecution {
            val id = UUID.randomUUID().toString()
            return catalog.executeTool(ToolCall("call-$id", "card", arguments.toString()), "exec-$id", "request-$id").execution
        }

        fun cardCall(reference: String, op: JSONObject): ToolExecution =
            call(JSONObject().put("card", reference).put("do", op))

        fun editorSave(id: String, transform: (String) -> String) {
            val snapshot = JSONObject(cards.cardEditorSnapshot(id))
            val request = JSONObject().put("scope", snapshot.getString("scope"))
                .put("operationId", UUID.randomUUID().toString()).put("action", "save")
                .put("cardId", id).put("revision", snapshot.getString("revision"))
                .put("content", transform(snapshot.getString("content")))
            val receipt = JSONObject(cards.submitCardWrite(request.toString()))
            assertEquals("saved", receipt.getString("status"))
        }
    }

    private fun projectRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }

    private fun synthetic(assetId: String = "0".repeat(32)) =
        "<!doctype html><html><body>" +
            "<p><br></p>" +
            "<h1>现场卡片</h1>" +
            "<aside data-card-routine=\"\">例行说明</aside>" +
            "<p><span style=\"white-space-collapse: preserve;\">原有段落。用户要继续写。</span></p>" +
            "<p>另一段用来合入。</p>" +
            "<table data-chart=\"table\"><caption>事项表</caption><thead><tr><th>事项</th><th>内容</th></tr></thead>" +
            "<tbody><tr><td>甲</td><td>原值</td></tr></tbody></table>" +
            "<figure><img data-asset=\"a_$assetId\" alt=\"配图\"></figure>" +
            "</body></html>"

    private data class Read(
        val revision: String,
        val directoryRevision: String,
        val source: String,
        val paragraphRef: String,
        val firstRef: String,
        val lastRef: String,
        val tableRef: String,
        val cellRef: String,
        val cellText: String,
        val blocks: List<JSONObject>
    )

    private fun read(f: Fixture, id: String): Read {
        val sourceReply = f.cardCall(id, JSONObject().put("source", true))
        assertEquals(sourceReply.text, ToolExecution.Status.SUCCEEDED, sourceReply.status)
        val sourceJson = JSONObject(sourceReply.text)
        val directoryReply = f.cardCall(id, JSONObject().put("blocks", true))
        assertEquals(directoryReply.text, ToolExecution.Status.SUCCEEDED, directoryReply.status)
        val directory = JSONObject(directoryReply.text)
        val blocks = directory.getJSONArray("blocks").let { rows -> List(rows.length(), rows::getJSONObject) }
        val paragraph = blocks.first { it.getString("tag") == "p" && (it.optString("preview").contains("原有段落") || it.optString("target").contains("原有段落")) }
        val table = blocks.first { it.getString("tag") == "table" }
        val cellRow = table.getJSONArray("rows").getJSONArray(0)
        val cell = cellRow.getJSONObject(1)
        return Read(
            revision = sourceJson.getString("revision"),
            directoryRevision = directory.getString("revision"),
            source = sourceJson.getString("source"),
            paragraphRef = paragraph.getString("ref"),
            firstRef = blocks.first().getString("ref"),
            lastRef = blocks.last().getString("ref"),
            tableRef = table.getString("tableRef"),
            cellRef = cell.getString("cellRef"),
            cellText = cell.getString("text"),
            blocks = blocks
        )
    }

    private fun newCard(f: Fixture, name: String): String {
        val media = requireNotNull(f.cards.saveMedia(byteArrayOf(1, 2, 3), "png"))
        return f.cards.create(name, synthetic(media)).value
    }

    private fun userSave(f: Fixture, id: String, marker: String = "用户A"): String {
        f.editorSave(id) { content ->
            content.replace("原有段落。用户要继续写。", "原有段落。用户要继续写。$marker")
                .replace("<td>原值</td>", "<td>用户值$marker</td>")
        }
        return requireNotNull(f.cards.document(id))
    }

    private fun assertStaleRejected(name: String, result: ToolExecution, library: String,
                                    attachments: List<Pair<String, String>>, f: Fixture, id: String) {
        assertEquals("$name should be rejected: ${result.text}", ToolExecution.Status.FAILED, result.status)
        assertEquals("$name error code: ${result.text}", "version_conflict", result.errorCode)
        assertTrue("$name receipt should explain re-reading: ${result.text}",
            result.text.contains(versionMessage) && result.text.contains(overwriteWarning))
        assertEquals("$name changed the library", library, f.cards.document(id))
        assertEquals("$name changed the card's attachments", attachments,
            f.cards.listAttachments(id).map { it.id.value to it.filename })
    }

    private fun assertVersionRequired(name: String, result: ToolExecution, library: String, f: Fixture, id: String) {
        assertEquals("$name without revision should be rejected: ${result.text}", ToolExecution.Status.FAILED, result.status)
        assertEquals("$name missing revision code: ${result.text}", "invalid_arguments", result.errorCode)
        assertTrue("$name receipt should ask for the read revision: ${result.text}",
            result.text.contains("revision") && result.text.contains("重新读取"))
        assertEquals("$name changed the library", library, f.cards.document(id))
    }

    private data class Case(
        val name: String,
        val setup: (Fixture, String) -> Unit = { _, _ -> },
        val concurrent: (Fixture, String) -> String = { f, id ->
            f.editorSave(id) { content ->
                content.replace("原有段落。用户要继续写。", "原有段落。用户要继续写。用户A")
                    .replace("<td>原值</td>", "<td>用户值用户A</td>")
            }
            requireNotNull(f.cards.document(id))
        },
        val fresh: Boolean = true,
        val body: (Fixture, String, Read) -> JSONObject,
        val verify: (Fixture, String) -> Unit = { _, _ -> }
    )

    @Test fun everyBodyWriteRejectsAStaleVersionAndTellTheModelToReread() {
        val root = temporary.newFolder("version-matrix")
        val f = Fixture(root)
        val deck = File(root, "deck.html").apply {
            writeText("<!doctype html><html><body>\n<script>\nconst slides=[{\"draw\":\"node('一',1,2)\"},{\"draw\":\"node('二',1,2)\"}];\n</script>\n" +
                "<script type=\"application/json\" id=\"card-pages\">{\"drawings\":[\"<svg><text data-slot='0'>一</text></svg>\",\"<svg><text data-slot='0'>二</text></svg>\"]}</script>\n</body></html>")
        }
        File(root, "import.md").writeText("# 任务导入\n\n任务导入段落。")
        val photo = File(root, "photo.png").apply { writeBytes(byteArrayOf(9, 8, 7)) }

        val cases = listOf(
            Case("replace", body = { _, _, r ->
                JSONObject().put("replace", r.source.replace("原有段落。用户要继续写。", "任务旧段落。")).put("revision", r.revision)
            }),
            Case("ref-text", body = { _, _, r ->
                JSONObject().put("ref", r.paragraphRef).put("text", "任务旧段落。").put("revision", r.revision)
            }),
            Case("private", body = { _, _, r ->
                JSONObject().put("ref", r.paragraphRef).put("private", true).put("revision", r.revision)
            }),
            Case("block-move", body = { _, _, r ->
                JSONObject().put("action", "block.move").put("ref", r.lastRef)
                    .put("at", JSONObject().put("before", r.firstRef)).put("revision", r.revision)
            }),
            Case("note-ref", body = { _, _, r ->
                JSONObject().put("ref", r.paragraphRef).put("note", "原有段落。").put("revision", r.revision)
            }),
            Case("note", body = { _, _, r -> JSONObject().put("note", "原有段落。").put("revision", r.revision) }),
            Case("date", body = { _, _, r -> JSONObject().put("date", "原有段落。").put("revision", r.revision) }),
            Case("comment", body = { _, _, r ->
                JSONObject().put("comment", "任务批注").put("quote", "原有段落。").put("revision", r.revision)
            }),
            Case("components", body = { _, _, r ->
                JSONObject().put("components", JSONArray().put(JSONObject().put("type", "text").put("text", "任务新段"))).put("revision", r.revision)
            }),
            Case("text-append", body = { _, _, r -> JSONObject().put("text", "任务追加段落").put("revision", r.revision) }),
            Case("target-text",
                concurrent = { f, id ->
                    f.editorSave(id) { it.replace("<td>原值</td>", "<td>用户值其他处</td>") }
                    requireNotNull(f.cards.document(id))
                },
                body = { _, _, r ->
                    JSONObject().put("target", "原有段落。用户要继续写。").put("text", "任务改写段落").put("revision", r.revision)
                }),
            Case("row", body = { _, _, r ->
                JSONObject().put("row", "甲").put("table", "事项表").put("column", "内容").put("text", "任务旧值").put("revision", r.revision)
            }),
            Case("rows", body = { _, _, r ->
                JSONObject().put("rows", JSONArray().put(JSONArray().put("新事物").put("1")))
                    .put("columns", JSONArray().put("事项").put("内容")).put("caption", "新表").put("revision", r.revision)
            }),
            Case("timeline", body = { _, _, r ->
                JSONObject().put("timeline", JSONArray().put(JSONArray().put("今天").put("任务"))).put("revision", r.revision)
            }),
            Case("media", body = { f, id, r ->
                JSONObject().put("media", f.cards.listAttachments(id).first().id.value).put("caption", "任务图").put("revision", r.revision)
            }),
            Case("media-import", body = { _, _, r ->
                JSONObject().put("media", photo.absolutePath).put("caption", "任务导入图").put("revision", r.revision)
            }, verify = { f, id ->
                val attachments = f.cards.listAttachments(id)
                assertTrue("media import did not save the attachment: $attachments",
                    attachments.any { it.filename == photo.name })
                val imported = attachments.single { it.filename == photo.name }
                assertTrue("media import did not place the picture in the card: ${f.cards.document(id)}",
                    f.cards.document(id).orEmpty().contains("a_${imported.id.value}"))
            }),
            Case("svg", body = { _, _, r ->
                JSONObject().put("svg", "<svg viewBox='0 0 10 10'><rect width='10' height='10'></rect></svg>").put("revision", r.revision)
            }),
            Case("quote", body = { _, _, r ->
                JSONObject().put("quote", "任务引文").put("source", "https://example.org/report").put("revision", r.revision)
            }),
            Case("url", body = { _, _, r ->
                JSONObject().put("url", "https://example.org/report").put("text", "任务链接").put("revision", r.revision)
            }),
            Case("import-markdown", body = { _, _, r ->
                JSONObject().put("importMarkdown", "import.md").put("source", "Work").put("revision", r.revision)
            }),
            Case("attach-slides", body = { _, _, r -> JSONObject().put("attach", deck.absolutePath).put("revision", r.revision) }),
            Case("table-cell", body = { _, _, r ->
                JSONObject().put("action", "table.cell.replace").put("tableRef", r.tableRef).put("cellRef", r.cellRef)
                    .put("old", r.cellText).put("text", "任务值").put("revision", r.directoryRevision)
            }),
            Case("table-batch", body = { _, _, r ->
                JSONObject().put("action", "table.cells.replace").put("tableRef", r.tableRef)
                    .put("changes", JSONArray().put(JSONObject().put("cellRef", r.cellRef).put("old", r.cellText).put("text", "任务值")))
                    .put("revision", r.directoryRevision)
            }),
            Case("table-merge", fresh = false, body = { _, _, r ->
                JSONObject().put("action", "table.merge").put("tableRef", r.tableRef).put("revision", r.directoryRevision)
                    .put("selection", JSONObject().put("start", JSONObject().put("row", 1).put("column", 1))
                        .put("end", JSONObject().put("row", 1).put("column", 2)))
            }),
            Case("table-unmerge", fresh = false, body = { _, _, r ->
                JSONObject().put("action", "table.unmerge").put("tableRef", r.tableRef).put("revision", r.directoryRevision)
                    .put("selection", JSONObject().put("start", JSONObject().put("row", 1).put("column", 1))
                        .put("end", JSONObject().put("row", 1).put("column", 1)))
            }),
        )

        val accepted = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (case in cases) {
            val id = newCard(f, "QA/${case.name}")
            case.setup(f, id)
            val old = read(f, id)
            val oldAttachments = f.cards.listAttachments(id).map { it.id.value to it.filename }
            val userContent = case.concurrent(f, id)
            val staleOp = case.body(f, id, old)
            try { assertStaleRejected(case.name, f.cardCall(id, staleOp), userContent, oldAttachments, f, id) }
            catch (failure: AssertionError) { failures += failure.message.orEmpty(); continue }
            if (case.fresh) {
                val current = read(f, id)
                val freshOp = case.body(f, id, current)
                val freshResult = f.cardCall(id, freshOp)
                try {
                    assertEquals("${case.name} fresh retry failed: ${freshResult.text}", ToolExecution.Status.SUCCEEDED, freshResult.status)
                    case.verify(f, id)
                }
                catch (failure: AssertionError) { failures += failure.message.orEmpty(); continue }
            }
            accepted += case.name
        }

        val missingRevisionCases = listOf(
            "note" to { _: Read -> JSONObject().put("note", "原有段落。") },
            "date" to { _: Read -> JSONObject().put("date", "原有段落。") },
            "comment" to { _: Read -> JSONObject().put("comment", "批注").put("quote", "原有段落。") },
            "components" to { _: Read -> JSONObject().put("components", JSONArray().put(JSONObject().put("type", "text").put("text", "新段"))) },
            "text-append" to { _: Read -> JSONObject().put("text", "新段") },
            "target-text" to { _: Read -> JSONObject().put("target", "原有段落。用户要继续写。").put("text", "改段") },
            "row" to { _: Read -> JSONObject().put("row", "甲").put("table", "事项表").put("column", "内容").put("text", "任务值") },
            "rows" to { _: Read -> JSONObject().put("rows", JSONArray().put(JSONArray().put("新").put("1"))) },
            "timeline" to { _: Read -> JSONObject().put("timeline", JSONArray().put(JSONArray().put("今天").put("任务"))) },
            "svg" to { _: Read -> JSONObject().put("svg", "<svg viewBox='0 0 1 1'><rect width='1' height='1'></rect></svg>") },
            "quote" to { _: Read -> JSONObject().put("quote", "引文").put("source", "https://example.org/a") },
            "url" to { _: Read -> JSONObject().put("url", "https://example.org/a").put("text", "链接") },
            "import-markdown" to { _: Read -> JSONObject().put("importMarkdown", "import.md").put("source", "Work") },
            "attach-slides" to { _: Read -> JSONObject().put("attach", deck.absolutePath) },
            "table-cell" to { r: Read ->
                JSONObject().put("action", "table.cell.replace").put("tableRef", r.tableRef).put("cellRef", r.cellRef)
                    .put("old", r.cellText).put("text", "任务值")
            },
            "replace" to { r: Read -> JSONObject().put("replace", r.source) }
        )
        for ((name, op) in missingRevisionCases) {
            val id = newCard(f, "QA/missing-$name")
            val currentRead = read(f, id)
            val userContent = userSave(f, id, "用户B")
            val result = f.cardCall(id, op(currentRead))
            try { assertVersionRequired(name, result, userContent, f, id) }
            catch (failure: AssertionError) { failures += failure.message.orEmpty() }
        }
        val mediaCard = newCard(f, "QA/missing-media")
        val mediaUser = userSave(f, mediaCard, "用户B")
        try { assertVersionRequired("media", f.cardCall(mediaCard, JSONObject().put("media", f.cards.listAttachments(mediaCard).single().id.value)), mediaUser, f, mediaCard) }
        catch (failure: AssertionError) { failures += failure.message.orEmpty() }
        if (failures.isNotEmpty()) throw AssertionError(failures.joinToString("\n"))

        // A ref from blocks is the version credential for pointer/mouse edits: no extra revision is needed.
        for ((name, op) in listOf(
            "ref-text" to { r: Read -> JSONObject().put("ref", r.paragraphRef).put("text", "当前版本改写") },
            "private" to { r: Read -> JSONObject().put("ref", r.paragraphRef).put("private", true) },
            "note-ref" to { r: Read -> JSONObject().put("ref", r.paragraphRef).put("note", "原有段落。") }
        )) {
            val id = newCard(f, "QA/ref-credential-$name")
            val currentRead = read(f, id)
            val result = f.cardCall(id, op(currentRead))
            assertEquals("$name with current ref credential failed: ${result.text}", ToolExecution.Status.SUCCEEDED, result.status)
        }
        val project = projectRoot()
        val evidence = File(project, "app/desktop-superagent-host/build/reports/card-concurrent-edit").apply { mkdirs() }
        val trace = JSONArray()
            .put(JSONArray().put(JSONObject().put("event", "TW01").put("state", "Saved")))
            .put(JSONArray().put(JSONObject().put("event", "TW04").put("state", "Saved")))
            .put(JSONArray().put(JSONObject().put("event", "TW02").put("state", "Stale"))
                .put(JSONObject().put("event", "TW03").put("state", "Ready")))
        val traceFile = File(evidence, "version-trace.json").apply { writeText(trace.toString(2)) }
        val checker = File(project, "dev/checks/app/desktop-superagent-host/card-version-contract.mjs")
        val process = ProcessBuilder("node", checker.absolutePath, traceFile.absolutePath)
            .redirectErrorStream(true).redirectOutput(File(evidence, "version-check.log")).start()
        assertTrue("Card version state machine check timed out", process.waitFor(60, TimeUnit.SECONDS))
        assertEquals(File(evidence, "version-check.log").readText(), 0, process.exitValue())
        println("PASS stale version rejected for: $accepted, missing revision cases and current ref credentials")
    }

    @Test fun browserEditingAndRealCardToolDoNotSilentlyLoseText() {
        val root = temporary.newFolder("browser-concurrent")
        val f = Fixture(root)
        val mainId = newCard(f, "QA/并发编辑")
        val cellId = newCard(f, "QA/并发单元格")
        val mergeId = newCard(f, "QA/分段合入")
        val lock = Any()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.executor = executor
        fun jsonResponse(exchange: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        try {
            server.createContext("/") { exchange ->
                try {
                    val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                    if (exchange.requestURI.path == "/tool") {
                        val args = JSONObject(body)
                        val result = synchronized(lock) {
                            f.notifications.clear()
                            val execution = f.call(args)
                            JSONObject().put("status", execution.status.name)
                                .put("errorCode", execution.errorCode ?: JSONObject.NULL)
                                .put("text", execution.text)
                                .put("notifications", JSONArray(f.notifications.map { JSONObject(it) }))
                        }
                        jsonResponse(exchange, 200, result.toString())
                        return@createContext
                    }
                    val request = JSONObject(body)
                    val method = request.getString("method")
                    val args = request.optJSONArray("args") ?: JSONArray()
                    val value = synchronized(lock) {
                        when (method) {
                            "listCards" -> f.cards.directoryJson()
                            "readCard" -> f.cards.read(args.getString(0)).orEmpty()
                            "cardPurpose" -> f.cards.purpose(args.getString(0))
                            "resolveCardLink" -> f.cards.resolveLink(args.getString(0))
                            "cardWriteScope" -> f.cards.cardWriteScope()
                            "cardEditorSnapshot" -> f.cards.cardEditorSnapshot(args.getString(0))
                            "submitCardWrite" -> f.cards.submitCardWrite(args.getString(0))
                            "undoCard" -> f.cards.undoCard(args.getString(0))
                            "cardComponents" -> CardComponentBridge.prepare(args.getString(0))
                            else -> throw IllegalArgumentException("Unexpected bridge method: $method")
                        }
                    }
                    jsonResponse(exchange, 200, value)
                } catch (error: Throwable) {
                    jsonResponse(exchange, 500, error.toString())
                } finally { exchange.close() }
            }
            server.start()
            val host = "http://127.0.0.1:" + server.address.port
            val project = projectRoot()
            val script = File(project, "dev/checks/app/desktop-superagent-host/card-concurrent-edit.mjs")
            val evidence = File(project, "app/desktop-superagent-host/build/reports/card-concurrent-edit").apply { mkdirs() }
            val observed = File(evidence, "browser-observed.json")
            val process = ProcessBuilder("node", script.absolutePath, host, mainId, cellId, mergeId, observed.absolutePath)
                .redirectErrorStream(true).redirectOutput(File(evidence, "node.log")).start()
            try {
                assertTrue("Node browser reproduction timed out", process.waitFor(120, TimeUnit.SECONDS))
                val log = File(evidence, "node.log").readText()
                assertEquals(log, 0, process.exitValue())
                val report = JSONObject(observed.readText())
                assertEquals(report.toString(2), "passed", report.getString("status"))
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            server.stop(0)
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }
}
