package com.mindtravel.reduction.logging.audit



import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class PersonalLogTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private var clock = 1_700_000_000_000L

    private fun log(directory: File = temporary.newFolder("personal-log")) =
        PersonalLog(directory) { clock++ }

    private fun entries(log: PersonalLog, session: String): JSONArray =
        JSONObject(log.entries(session)).getJSONArray("entries")

    @Test
    fun sameClockAndKindKeepDistinctJournalAudio() {
        val log = PersonalLog(Files.createTempDirectory("same-clock").toFile()) { 42L }
        val first = log.audio("one","turn",byteArrayOf(1))!!
        val next = log.audio("one","turn",byteArrayOf(2))!!
        assertTrue(first != next)
        assertEquals(1,first.readBytes().single().toInt())
        assertEquals(2,next.readBytes().single().toInt())
        assertEquals(2,entries(log,"one").length())
    }

    @Test
    fun overlappingOperationsKeepTheirInitiatingSessionsEvenAtTheSameClockTime() {
        val log = PersonalLog(temporary.newFolder()) { 42L }
        log.begin("first")
        log.traceOperation("app.saveCard", { "saved" }) {
            log.begin("second")
            log.traceOperation("app.saveCard", { "rejected" }) { false }
            true
        }
        val first = entries(log, "first")
        val second = entries(log, "second")
        assertEquals(2, first.length())
        assertEquals(2, second.length())
        for (pair in listOf(first, second)) {
            assertEquals("started", pair.getJSONObject(0).getString("phase"))
            assertEquals("finished", pair.getJSONObject(1).getString("phase"))
            assertEquals(pair.getJSONObject(0).getString("operationId"), pair.getJSONObject(1).getString("operationId"))
        }
        assertEquals("saved", first.getJSONObject(1).getString("result"))
        assertEquals("rejected", second.getJSONObject(1).getString("result"))
        assertFalse(first.getJSONObject(0).getString("operationId") == second.getJSONObject(0).getString("operationId"))
    }

    @Test
    fun oneExchangeKeepsItsAudioMessagesActionsAndCodexSessionInOrder() {
        val log = log()
        log.begin("voice-1")
        log.message("voice-1", "user", "u1", "明天提醒我开会")
        val audio = log.audio("voice-1", "turn", byteArrayOf(1, 2, 3, 4), "明天提醒我开会")
        assertNotNull(audio)
        log.action("card.read", "计划", "voice-1")
        log.worker("develop", job = "job-1", session = "voice-1", result = "完成")
        log.message("voice-1", "assistant", "a1", "好的，已经记下")
        log.message("voice-2", "user", "u2", "另一段对话")

        val first = entries(log, "voice-1")
        assertEquals(5, first.length())
        assertEquals(
            listOf("message", "audio", "action", "worker", "message"),
            (0 until first.length()).map { first.getJSONObject(it).getString("type") }
        )
        val kept = first.getJSONObject(1)
        assertEquals("turn", kept.getString("kind"))
        assertEquals(4, kept.getInt("bytes"))
        assertEquals("明天提醒我开会", kept.getString("transcript"))
        assertEquals("audio/voice-1/" + kept.getString("file").substringAfterLast('/'), kept.getString("file"))
        val file = File(temporary.root, "personal-log").resolve(kept.getString("file"))
        assertTrue("audio is on disk: ${file.path}", file.isFile)
        assertEquals(listOf<Byte>(1, 2, 3, 4), file.readBytes().toList())

        val second = entries(log, "voice-2")
        assertEquals(1, second.length())
        assertEquals("另一段对话", second.getJSONObject(0).getString("text"))

        val sessions = JSONObject(log.sessions()).getJSONArray("sessions")
        val byId = (0 until sessions.length()).associate { sessions.getJSONObject(it).getString("id") to sessions.getJSONObject(it).getInt("count") }
        assertEquals(mapOf("voice-1" to 5, "voice-2" to 1), byId)
    }

    @Test
    fun everyKindOfUserStartedAudioIsKept() {
        val log = log()
        log.audio("talk-1", "talk", byteArrayOf(7), "按住说话")
        log.audio("turn-1", "turn", byteArrayOf(8), "唤醒后说话")
        log.audio("dictate-1", "dictate", byteArrayOf(9), "口述")
        assertEquals(3, JSONObject(log.sessions()).getJSONArray("sessions").length())
        assertEquals("talk", entries(log, "talk-1").getJSONObject(0).getString("kind"))
        assertEquals("turn", entries(log, "turn-1").getJSONObject(0).getString("kind"))
        assertEquals("dictate", entries(log, "dictate-1").getJSONObject(0).getString("kind"))
    }

    @Test
    fun nothingEmptyIsKeptAndTheDefaultSessionIsNamed() {
        val log = log()
        assertNull(log.audio("s", "turn", ByteArray(0), "nothing"))
        log.message("", "user", "u", "   ")
        log.action("")
        assertEquals(0, entries(log, PersonalLog.APP_SESSION).length())
        assertEquals(PersonalLog.APP_SESSION, log.session())
        log.message("", "user", "u", "没有指定会话")
        assertEquals(1, entries(log, PersonalLog.APP_SESSION).length())
    }

    @Test
    fun reopenedLedgerContainsOutcomeAndFiltersCredentialHeaders() {
        val dir = temporary.newFolder("reopen")
        log(dir).apply {
            action("tool.succeeded", "zhihu", "turn-a")
            message("turn-a", "user", "line-a", "Cookie: a=secret-one; b=secret-two\nZHIHU_COOKIE=secret-three")
            action("chat.failed", "", "turn-b")
        }
        val reopened = log(dir)
        val stored = File(dir, "journal.jsonl").readText()
        assertFalse(stored.contains("secret-"))
        assertEquals("line-a", entries(reopened, "turn-a").getJSONObject(1).getString("line"))
        assertEquals("chat.failed", entries(reopened, "turn-b").getJSONObject(0).getString("name"))
    }

    @Test
    fun everyCredentialVariableIsRedactedWhileOrdinaryLinesStay() {
        val log = log()
        val credentials = listOf(
            "ZHIHU_COOKIE=abc",
            "SOME_OTHER_COOKIE=abc",
            "COOKIE=abc",
            "DEEPSEEK_API_KEY=sk-x",
            "API_KEY=x",
            "PASSWORD=x",
            "ACCESS_TOKEN=x"
        )
        credentials.forEachIndexed { index, line ->
            log.message("redact", "user", "credential-$index", line)
        }
        log.message("redact", "user", "ordinary-cookies", "COOKIES_ENABLED true")
        log.message("redact", "user", "ordinary-path", "path=/tmp/a")

        val kept = entries(log, "redact")
        credentials.forEachIndexed { index, _ ->
            assertEquals("[redacted credential]", kept.getJSONObject(index).getString("text"))
        }
        assertEquals("COOKIES_ENABLED true", kept.getJSONObject(credentials.size).getString("text"))
        assertEquals("path=/tmp/a", kept.getJSONObject(credentials.size + 1).getString("text"))
    }

    @Test
    fun keysAndTokensNeverEnterTheLog() {
        val log = log()
        log.message("s", "user", "u", "key sk-abc123 and Bearer topsecret")
        log.action("pc.exec", "curl -H 'Authorization: Bearer topsecret'")
        val text = log.entries("s")
        assertFalse(text.contains("sk-abc123"))
        assertFalse(text.contains("topsecret"))
        assertTrue(text.contains("sk-***"))
    }

    @Test
    fun theLogSurvivesANewInstanceAndStaysPrivate() {
        val directory = temporary.newFolder("personal-log")
        log(directory).apply {
            begin("s")
            message("s", "user", "u", "持久")
            audio("s", "talk", byteArrayOf(1, 2), "持久")
        }
        val again = log(directory)
        assertEquals(2, entries(again, "s").length())

        assumeTrue("POSIX permissions are available", Files.getFileStore(directory.toPath()).supportsFileAttributeView("posix"))
        val journal = File(directory, "journal.jsonl")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(journal.toPath())))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.toPath())))
        val audio = File(directory, JSONObject(again.entries("s")).getJSONArray("entries").getJSONObject(1).getString("file"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(audio.toPath())))
    }
}
