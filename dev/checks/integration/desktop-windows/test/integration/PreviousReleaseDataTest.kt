package com.mindtravel.reduction.checks.desktopwindows.integration

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.host.DesktopSettingsMigration
import com.mindtravel.reduction.app.desktophost.host.LibraryRecovery
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.SecretKeySpec

class PreviousReleaseDataTest {
    @get:Rule val temp = TemporaryFolder()

    private val plan = "<!doctype html>\n<html><body><h1>计划报告</h1><p>来自上一版的卡片正文。</p></body></html>"
    private val reading = "<!doctype html>\n<html><body><h2>阅读清单</h2><ul><li>旧书一</li></ul></body></html>"
    private val note = "<!doctype html>\n<html><body><p>没有附件的卡片</p></body></html>"

    @Test fun previousReleaseDataLoadsThroughDesktopStartupAndInstallerConversion() {
        val startup = temp.newFolder("startup")
        val data = File(startup, "data").apply { mkdirs() }
        val config = File(startup, "config").apply { mkdirs() }
        val tools = File(startup, "tools").apply { mkdirs() }
        val home = File(startup, "home").apply { mkdirs() }
        val rawKey = writeFixture(data, config)
        val before = snapshot(File(data, "personal.sqlite3"))
        assertFixtureWasWrittenByPreviousRelease(before, rawKey)

        val port = ServerSocket(0).use { it.localPort }
        val desktop = startDesktop(startup, data, config, tools, home, port)
        try {
            val bridge = Bridge(port)
            val cards = JSONArray(bridge.call("listCards"))
            val fixtureCards = (0 until cards.length()).map(cards::getJSONObject).filter { !it.getBoolean("locked") }
            assertEquals("fixture cards", setOf("项目/计划报告", "资料/阅读清单", "无附件笔记"),
                fixtureCards.map { it.getString("name") }.toSet())
            assertEquals(mapOf("项目/计划报告" to "项目计划说明", "资料/阅读清单" to "资料整理", "无附件笔记" to ""),
                fixtureCards.associate { it.getString("name") to it.getString("purpose") })
            val planned = fixtureCards.single { it.getString("name") == "项目/计划报告" }
            assertEquals(plan.length, planned.getInt("chars"))
            assertEquals(plan, bridge.call("readCard", planned.getString("id")))
            assertEquals(reading, bridge.call("readCard", fixtureCards.single { it.getString("name") == "资料/阅读清单" }.getString("id")))
            assertEquals(note, bridge.call("readCard", fixtureCards.single { it.getString("name") == "无附件笔记" }.getString("id")))

            val history = JSONArray(bridge.call("loadHistory"))
            assertEquals(4, history.length())
            val expectedMessages = listOf(
                Triple("user", "请看一下这份旧笔记", true),
                Triple("assistant", "旧笔记已经看过。", false),
                Triple("user", "另一条没有附件的消息", false),
                Triple("assistant", "好的，记下了。", false),
            )
            for (index in expectedMessages.indices) {
                val row = history.getJSONObject(index)
                val (role, content, attachment) = expectedMessages[index]
                assertEquals(role, row.getString("role"))
                assertEquals(content, row.getString("content"))
                assertFalse(row.has("pointer"))
                if (attachment) {
                    val refs = row.getJSONArray("attachments")
                    assertEquals(1, refs.length())
                    assertEquals("旧笔记.txt", refs.getJSONObject(0).getString("name"))
                    assertEquals("text/plain", refs.getJSONObject(0).getString("mime"))
                } else assertFalse(row.has("attachments"))
            }

            val settings = JSONObject(bridge.call("loadSettings"))
            assertSettings(settings)
            val appearance = JSONObject(bridge.call("loadAppearance"))
            assertEquals("zh", appearance.getJSONObject("language").getString("value"))
            assertEquals("classic", appearance.getJSONObject("skin").getString("value"))

            val memo = JSONObject(bridge.call("memoView"))
            val memoRows = listOf("today", "future", "undated").flatMap { key ->
                val rows = memo.getJSONArray(key)
                (0 until rows.length()).map { rows.getJSONObject(it) }
            }
            assertEquals(3, memoRows.size)
            val repeating = memoRows.single { it.getString("text") == "每天浇花" }
            assertEquals("每天", repeating.getString("repeat"))
            assertEquals("上午", repeating.getString("part"))
            assertFalse(repeating.getBoolean("done"))
            assertFalse(repeating.getString("due") == "empty")
            assertEquals("", memoRows.single { it.getString("text") == "提交周报" }.getString("repeat"))
            assertTrue(memoRows.single { it.getString("text") == "整理照片" }.getBoolean("empty"))

            val suggestions = JSONArray(bridge.call("cardSuggestions", planned.getString("id")))
            assertEquals(1, suggestions.length())
            val suggestion = suggestions.getJSONObject(0)
            assertEquals(planned.getString("id"), suggestion.getString("card"))
            assertEquals("来自上一版的卡片正文", suggestion.getString("quote"))
            assertEquals("旧", suggestion.getString("before"))
            assertEquals("新", suggestion.getString("after"))
            assertEquals("改成新的说法", suggestion.getString("note"))
            assertFalse(suggestion.getBoolean("resolved"))
        } finally {
            stop(desktop.process)
        }

        val after = snapshot(File(data, "personal.sqlite3"))
        assertOnlyOneTimeSettingsMigration(before, after)
        assertSettings(JSONObject(DesktopSettings.openExisting(config, data).loadForUi()))

        verifyInstallerConversion(rawKey)
    }

    private fun verifyInstallerConversion(rawKey: String) {
        val root = temp.newFolder("conversion")
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val journal = File(root, "journal").apply { mkdirs() }
        writeFixture(data, config, rawKey)
        val database = File(data, "personal.sqlite3")
        LibraryRecovery.main(arrayOf("prepare", database.path, journal.path, UUID.randomUUID().toString()))
        val legacy = File(config, "settings.json")
        val legacyBytes = legacy.readBytes()
        val keyFile = File(config, "settings-key.v1")
        val keyBytesBefore = keyFile.readBytes()
        val before = snapshot(database)
        DesktopSettingsMigration.convert(config.toPath(), data.toPath(), journal.toPath())
        assertArrayEquals(legacyBytes, legacy.readBytes())
        assertArrayEquals(keyBytesBefore, keyFile.readBytes())
        assertSettings(JSONObject(DesktopSettings.openExisting(config, data).loadForUi()))
        val after = snapshot(database)
        assertOnlyOneTimeSettingsMigration(before, after)
        DesktopSettingsMigration.convert(config.toPath(), data.toPath(), journal.toPath())
        assertEquals(after, snapshot(database))
        assertArrayEquals(keyBytesBefore, keyFile.readBytes())
    }

    private fun writeFixture(data: File, config: File, existingRawKey: String? = null): String {
        val database = File(data, "personal.sqlite3")
        database.writeBytes(resource("personal.sqlite3"))
        val storedKey = resource("settings-key.v1").toString(Charsets.UTF_8).trim()
        val rawKey = existingRawKey ?: storedKey.removePrefix("private:")
        assertEquals(storedKey, "private:$rawKey")
        val keyFile = File(config, "settings-key.v1")
        val account = DesktopRuntime.platform.account
        keyFile.writeText(account.settingsKeyPrefix + account.protectSettings(rawKey, false))
        File(config, "settings.json").writeBytes(resource("settings.json"))
        return rawKey
    }

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/previous-release/1.0.193/$name")) { "missing previous-release fixture $name" }.use { it.readBytes() }

    private fun assertFixtureWasWrittenByPreviousRelease(before: DbSnapshot, rawKey: String) {
        for ((key, body) in before.contentParts) {
            val fields = key.split('\u0000')
            if (fields[0] == "message" && fields[2] == "0") assertEquals("old message row", 3, JSONArray(body).length())
            if (fields[0] == "memo" && fields[2] == "0") {
                val row = JSONArray(body)
                if (row.getString(0) == "每天浇花") {
                    assertEquals(8, row.length())
                    assertEquals("DAILY", row.getString(7))
                } else assertEquals(7, row.length())
            }
        }
        val attachmentRows = before.tables.getValue("attachments")
        assertEquals(3, attachmentRows.count { it[0] == "card" })
        assertEquals(1, attachmentRows.count { it[0] == "message" })
        assertEquals(4, before.tables.getValue("originals").size)
        val cipher = SettingsCipher(SecretKeySpec(Base64.getDecoder().decode(rawKey), "AES"))
        val device = JSONObject(cipher.open(before.contentParts.getValue("device\u0000settings.device.v1\u00000")))
        assertTrue(device.has("calculatorEnabled"))
        val grants = device.getJSONArray("agentDirectories")
        assertEquals(2, grants.length())
        assertEquals(true, grants.getJSONObject(0).get("writable"))
        assertFalse(grants.getJSONObject(0).has("access"))
        assertEquals(false, grants.getJSONObject(1).get("writable"))
        val legacy = JSONObject(resourceText("settings.json"))
        assertEquals("历史助手", legacy.optString("assistantName"))
        assertTrue(legacy.has("calculatorEnabled"))
    }

    private fun resourceText(name: String) = resource(name).toString(Charsets.UTF_8)

    private fun assertSettings(settings: JSONObject) {
        assertEquals("历史助手", settings.getString("assistantName"))
        assertEquals("你好历史", settings.getString("wakePhrase"))
        assertEquals("stella", settings.getString("voice"))
        assertFalse(settings.getBoolean("autoSpeak"))
        assertEquals("fixture-api-key", settings.getString("apiKey"))
        assertEquals(2207, settings.getInt("pcPort"))
        assertFalse(settings.getBoolean("webSearchEnabled"))
        assertFalse(settings.getBoolean("bargeInEnabled"))
        assertTrue(settings.getBoolean("headsetMicEnabled"))
        val grants = settings.getJSONArray("agentDirectories")
        assertEquals(2, grants.length())
        val work = grants.getJSONObject(0)
        assertEquals("/home/fixture/work", work.getString("path"))
        assertEquals("write", work.getString("access"))
        assertTrue(work.getBoolean("protectGit"))
        assertEquals("fixture-work", work.getString("projectId"))
        val read = grants.getJSONObject(1)
        assertEquals("/home/fixture/read", read.getString("path"))
        assertEquals("read", read.getString("access"))
        assertTrue(read.getBoolean("protectGit"))
        assertEquals("fixture-read", read.getString("projectId"))
        val roles = settings.getJSONObject("roleModels")
        for ((role, model, key) in listOf(
            Triple("assistant", "history-assistant-model", "assistant-secret"),
            Triple("orchestrator", "history-orchestrator-model", "orchestrator-secret"),
            Triple("worker", "history-worker-model", "worker-secret"),
        )) {
            val profile = roles.getJSONObject(role)
            assertEquals("deepseek", profile.getString("plugin"))
            val api = profile.getJSONObject("deepseek")
            assertEquals("https://$role.fixture.invalid/v1", api.getString("baseUrl"))
            assertEquals(model, api.getString("model"))
            assertEquals(key, api.getString("key"))
        }
    }

    private fun assertOnlyOneTimeSettingsMigration(before: DbSnapshot, after: DbSnapshot) {
        val changed = (before.contentParts.keys + after.contentParts.keys).filter {
            before.contentParts[it] != after.contentParts[it]
        }
        assertEquals(setOf("device\u0000settings.device.v1\u00000"), changed.toSet())
        assertEquals(before.tables.filterKeys { it != "content_parts" }, after.tables.filterKeys { it != "content_parts" })
    }

    private data class DbSnapshot(val contentParts: Map<String, String>, val tables: Map<String, List<List<String?>>>)

    private fun snapshot(file: File): DbSnapshot {
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            fun rows(sql: String): List<List<String?>> = connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    val columns = result.metaData.columnCount
                    buildList {
                        while (result.next()) add((1..columns).map { result.getString(it) })
                    }
                }
            }
            val parts = rows("SELECT kind,id,part,body FROM content_parts ORDER BY kind,id,part").associate { row ->
                "${row[0]}\u0000${row[1]}\u0000${row[2]}" to row[3].orEmpty()
            }
            val tables = linkedMapOf(
                "content_parts" to rows("SELECT kind,id,part,body FROM content_parts ORDER BY kind,id,part"),
                "records" to rows("SELECT kind,id,deleted FROM records ORDER BY kind,id"),
                "card_names" to rows("SELECT id,title,folder,updated FROM card_names ORDER BY id"),
                "originals" to rows("SELECT hash,size FROM originals ORDER BY hash"),
                "original_parts" to rows("SELECT hash,part,encoded FROM original_parts ORDER BY hash,part"),
                "attachments" to rows("SELECT owner_kind,owner_id,id,filename,mime,hash,position FROM attachments ORDER BY owner_kind,owner_id,position"),
                "card_trash" to rows("SELECT trash_id,card_id,path,revision,deleted_at FROM card_trash ORDER BY trash_id"),
                "card_operations" to rows("SELECT operation_id,signature,receipt FROM card_operations ORDER BY operation_id"),
                "transfer_objects" to rows("SELECT scope,hash,next,verified FROM transfer_objects ORDER BY scope,hash"),
                "transfer_parts" to rows("SELECT scope,hash,part,encoded FROM transfer_parts ORDER BY scope,hash,part"),
                "personal_library" to rows("SELECT id FROM personal_library ORDER BY singleton"),
            )
            return DbSnapshot(parts, tables)
        }
    }

    private class Bridge(private val port: Int) {
        private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        fun call(method: String, vararg args: Any?): String {
            val body = JSONArray().apply { args.forEach { put(it) } }.toString()
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/bridge/$method"))
                .timeout(Duration.ofSeconds(30))
                .header("X-Reduction", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "bridge $method returned ${response.statusCode()}: ${response.body()}" }
            return JSONObject(response.body()).getString("result")
        }
    }

    private class RunningDesktop(val process: Process, private val logs: () -> String) {
        fun describe(): String = logs()
    }

    private fun startDesktop(root: File, data: File, config: File, tools: File, home: File, port: Int): RunningDesktop {
        val java = File(System.getProperty("java.home"), "bin/" + if (File.separatorChar == '\\') "java.exe" else "java")
        val classpath = System.getProperty("java.class.path")
        val sourceRoot = System.getenv("REDUCTION_ROOT") ?: error("REDUCTION_ROOT is required")
        val builder = ProcessBuilder(java.path, "-Dfile.encoding=UTF-8", "-Duser.home=${home.absolutePath}", "-cp", classpath,
            "com.mindtravel.reduction.app.desktophost.DesktopEntryKt", port.toString())
            .directory(File(sourceRoot)).redirectErrorStream(true)
        builder.environment().apply {
            put("REDUCTION_DATA_DIR", data.absolutePath)
            put("REDUCTION_CONFIG_DIR", config.absolutePath)
            put("REDUCTION_TOOLS_DIR", tools.absolutePath)
            put("REDUCTION_ROOT", sourceRoot)
            put("DEEPSEEK_API_KEY", "")
            remove("REDUCTION_CHANNEL")
            remove("REDUCTION_WINDOWS_PACKAGE_ID")
        }
        val process = builder.start()
        val logs = StringBuilder()
        val ready = CountDownLatch(1)
        val started = AtomicBoolean(false)
        Thread({
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    synchronized(logs) { logs.appendLine(line) }
                    if (line.startsWith("Reduction 已启动：")) {
                        started.set(true)
                        ready.countDown()
                    }
                }
            }
            ready.countDown()
        }, "prior-release-desktop-log").apply { isDaemon = true; start() }
        val text = { synchronized(logs) { logs.toString() } }
        if (!ready.await(90, TimeUnit.SECONDS)) {
            stop(process)
            error("desktop startup timed out:\n${text()}")
        }
        if (!started.get() || !process.isAlive) {
            stop(process)
            error("desktop exited before startup:\n${text()}")
        }
        return RunningDesktop(process, text)
    }

    private fun stop(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }
}
