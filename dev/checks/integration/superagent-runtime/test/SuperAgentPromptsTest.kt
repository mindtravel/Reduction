package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DefaultChange
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptOverride
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimePromptResources
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimePrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.autoMergeThreshold
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInBase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.composePrompt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.composeSkill
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.policySection
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.promptParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.transcriptEntry
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.*

class SuperAgentPromptsTest {
    @get:org.junit.Rule val folder = TemporaryFolder()
    @Test fun defaultsAndPreviewReadActualStateWithoutCreatingVersions(): Unit = store().use { db ->
        val prompts = prompts(db); val before = snapshot(db)
        assertEquals(0L, prompts.current().revision); assertEquals(defaultPrompts(), prompts.version(0).config)
        assertEquals(listOf(0L), prompts.history().revisions.map { it.revision }); assertNull(prompts.history().nextOffset)
        trace("read-defaults", "PP01" to "Read", proof = prompts.current().toJson())
        val preview = prompts.preview(defaultPrompts())
        assertEquals(prompts.compose(defaultPrompts(), SessionRole.orchestrator), preview.orchestrator)
        assertEquals(prompts.compose(defaultPrompts(), SessionRole.worker), preview.worker)
        assertEquals(before, snapshot(db))
        trace("preview", "PP02" to "Validated", "PP04" to "Previewed", proof = JSONObject().put("unchanged", before == snapshot(db))
            .put("parts", JSONObject(preview.toValue()).getJSONObject("parts")))
    }
    @Test fun savesVersionZeroAndHistorySurviveReopeningAndRestoreAsNewRevision() {
        val file = folder.newFile("restart.sqlite")
        val edited = defaultPrompts().copy(scope = "Finish what was asked.", delivery = "", skills = linkedMapOf("release" to "Tag releases on Fridays."))
        Store(JdbcSqliteDatabase(file)).use { db ->
            val prompts = prompts(db); val saved = prompts.save(edited, 0, "panel")
            assertEquals(1L, saved.revision); assertEquals(defaultPrompts(), prompts.version(0).config)
            assertNull(db.get("settings-revision"))
        }
        Store(JdbcSqliteDatabase(file)).use { db ->
            val prompts = prompts(db); assertEquals(edited, prompts.current().config)
            val reopened = prompts.current()
            trace("reopened", "PP02" to "Validated", "PP05" to "Saved", "PP07" to "Read", proof = reopened.toJson().put("baseline", prompts.version(0).toJson()))
            val restored = prompts.save(prompts.version(0).config, 1, "tool")
            assertEquals(2L, restored.revision); assertEquals(1L, restored.previousRevision)
            assertEquals(defaultPrompts(), restored.config)
            assertEquals(1L, prompts.history(0, 1).nextOffset); assertNull(prompts.history(2, 1).nextOffset)
            assertEquals(listOf("scope", "delivery", "skill/release"), prompts.history(1, 1).revisions.single().changed)
        }
    }
    @Test fun aStaleSaveCannotOverwriteTheCurrentVersion(): Unit = store().use { db ->
        val prompts = prompts(db); prompts.save(defaultPrompts().copy(scope = "First"), 0, "panel")
        val before = snapshot(db)
        val failure = assertThrows(PromptConflict::class.java) { prompts.save(defaultPrompts().copy(scope = "Stale"), 0, "tool") }
        assertEquals(before, snapshot(db)); assertEquals("First", prompts.current().config.scope)
        trace("conflict", "PP02" to "Validated", "PP06" to "Rejected", proof = JSONObject().put("error", failure.message)
            .put("unchanged", before == snapshot(db)).put("current", prompts.current().revision))
    }
    @Test fun concurrentSavesWithOneBaseProduceOneWinner(): Unit = store().use { db ->
        val prompts = prompts(db); val start = CountDownLatch(1); val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf("A", "B").map { text -> pool.submit<Boolean> { start.await(); try {
                prompts.save(defaultPrompts().copy(scope = text), 0, "panel"); true
            } catch (_: PromptConflict) { false } } }
            start.countDown(); assertEquals(1, results.count { it.get(5, TimeUnit.SECONDS) })
            assertEquals(1L, prompts.current().revision); assertEquals(listOf(1L, 0L), prompts.history().revisions.map { it.revision })
        } finally { pool.shutdownNow(); assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS)) }
    }
    @Test fun rejectsInvalidShapeSkillPartAndMissingTemplatePlaceholdersBeforeWriting(): Unit = store().use { db ->
        val prompts = prompts(db); val before = snapshot(db)
        val bad = listOf(defaultPrompts().toValue() + mapOf("shared" to "x"), mapOf("communication" to "", "scope" to ""),
            defaultPrompts().toValue() + mapOf("skills" to "{}"), defaultPrompts().copy(skills = mapOf("Bad Name" to "x")),
            defaultPrompts().copy(skills = mapOf("github" to "x")), defaultPrompts().copy(skills = mapOf("feishu" to "x")),
            edited("runtime/nothing", "x"), edited("runtime/shared", " \n\uFEFF "), edited("runtime/environment", "No variables"), edited("runtime/policy", "{version} {mode}"))
        for (value in bad) assertThrows(Exception::class.java) { prompts.save(value, 0, "panel") }
        assertThrows(Exception::class.java) { prompts.validate(PolicyJson.stringify(defaultPrompts().toValue())) }
        assertEquals(before, snapshot(db)); assertEquals(0L, prompts.current().revision)
        trace("invalid", "PP03" to "Rejected", proof = JSONObject().put("unchanged", before == snapshot(db)).put("rejections", bad.size + 1))
    }
    @Test fun utf16SerializedLengthIncludesOverridesAndAcceptsTheExactBoundary(): Unit = store().use { db ->
        val config = PromptConfig("🔬", "", "", linkedMapOf())
        val length = PolicyJson.stringify(config.toValue()).length
        assertEquals(config, prompts(db, length).validate(config))
        val error = assertThrows(UserError::class.java) { prompts(db, length - 1).validate(config) }
        assertEquals("promptTooLong", error.code)
        assertThrows(UserError::class.java) { prompts(db, 5000).validate(edited("runtime/shared", "x".repeat(5000))) }
        assertEquals(0L, prompts(db).current().revision)
    }
    @Test fun everyRoleKeepsItsFixedOrderAndPlacesEnvironmentAndPolicyLast(): Unit = store().use { db ->
        val config = PromptConfig("Say little.", "", "Attach screenshots.", linkedMapOf())
        for (role in SessionRole.entries) {
            val parts = promptParts(config, role, "env")
            val expected = listOf("runtime/shared", "runtime/" + role.name, "communication", "delivery", "runtime/subscriptions", "runtime/replies",
                if (role == SessionRole.orchestrator) "runtime/dispatch" else "runtime/work") +
                (if (role == SessionRole.orchestrator) listOf("runtime/admission") else emptyList()) + listOf("runtime/handoff", "runtime/environment")
            assertEquals(expected, parts.map { it.name })
            assertTrue(composePrompt(config, role).endsWith(builtInParts().getValue("runtime/handoff/" + role.name).text))
        }
        val preview = prompts(db).preview(config)
        assertTrue(preview.worker.endsWith(ENV_LINE))
        assertTrue(preview.orchestrator.endsWith(ENV_LINE + "\n\n" + policySection(db.settings(), config).text))
        assertEquals("runtime/policy", preview.parts.getValue(SessionRole.orchestrator).last().name)
        assertEquals("runtime/environment", preview.parts.getValue(SessionRole.worker).last().name)
        assertTrue(RuntimePrompts(db, { 100000 }, { null }, { false }).compose(config, SessionRole.worker).contains("waiting for setup"))
    }
    @Test fun overriddenGeneratedTemplatesFillOnceAndKeepUnknownPlaceholders(): Unit = store().use { db ->
        val value = defaultPrompts().copy(overrides = linkedMapOf(
            "runtime/environment" to PromptOverride("{constructor} {toString}\n{variables}"),
            "runtime/policy" to PromptOverride("POLICY {version} {mode}\n{rules}"),
            "runtime/policy/none" to PromptOverride("EMPTY {version} {mode}")))
        val config = prompts(db).validate(value)
        val settings = SuperAgentSettings(policy = PolicyConfig(rules = listOf(Rule("x", "X\n name", true, "Keep {mode} and $&\n written."))))
        assertTrue(policySection(settings, config).text.endsWith("- X name (x): Keep {mode} and $& written."))
        assertEquals("runtime/policy/none", policySection(settings.copy(policy = PolicyConfig(rules = emptyList())), config).key)
        assertTrue(prompts(db).compose(config, SessionRole.worker).endsWith("{constructor} {toString}\n" + ENV_LINE))
    }
    @Test fun overrideBaselinesSurviveEditsAndRebasingAppearsInHistory(): Unit = store().use { db ->
        val prompts = prompts(db)
        val first = prompts.save(edited("runtime/shared", "Ours.", "earlier"), 0, "panel")
        val second = prompts.save(edited("runtime/shared", "Ours, edited."), first.revision, "tool")
        assertEquals("earlier", second.config.overrides!!.getValue("runtime/shared").base)
        val base = builtInBase(builtInParts().getValue("runtime/shared").text)
        val rebased = prompts.save(edited("runtime/shared", "Ours, edited.", base), second.revision, "panel")
        assertEquals(listOf("runtime/shared"), prompts.history(0, 1).revisions.single().changed)
        assertEquals(builtInParts().getValue("runtime/shared").text, db.get(RuntimePrompts.BUILT_IN + base))
        assertTrue(prompts.defaultChanged(rebased.config).isEmpty())
        assertNull(prompts.validate(edited("runtime/shared", builtInParts().getValue("runtime/shared").text)).overrides)
    }
    @Test fun changedAndRetiredDefaultsKeepTeamTextUntilExplicitlyUpdated(): Unit = store().use { db ->
        val prompts = prompts(db); val older = "## replies\nEarlier built-in text."; val base = builtInBase(older)
        db.set(RuntimePrompts.BUILT_IN + base, older)
        val value = defaultPrompts().copy(overrides = linkedMapOf("runtime/replies" to PromptOverride("Our replies.", base), "runtime/work" to PromptOverride("Our work.", "unknown")))
        val saved = prompts.save(value, 0, "panel")
        assertEquals(listOf(DefaultChange("runtime/replies", base, older), DefaultChange("runtime/work", "unknown")), prompts.defaultChanged(saved.config))
        assertTrue(prompts.compose(saved.config, SessionRole.worker).contains("Our replies."))
        val retired = edited("runtime/retired", "Old", "old-base")
        assertThrows(UserError::class.java) { prompts.validate(retired) }
        raw(db, RuntimePrompts.VERSION + "2", PromptVersion(2, 1, CLOCK, "panel", retired).toValue()); raw(db, RuntimePrompts.REVISION, 2)
        assertEquals(listOf(DefaultChange("runtime/retired", "old-base", removed = true)), prompts.defaultChanged(retired))
        assertEquals(defaultPrompts(), prompts.validate(retired))
    }
    @Test fun prototypeNamesAreNotPartsAndProtoOverrideIsDroppedLikeZod(): Unit = store().use { db ->
        val prompts = prompts(db)
        for (name in listOf("constructor", "toString")) assertThrows(UserError::class.java) { prompts.validate(edited(name, "x")) }
        assertEquals(defaultPrompts(), prompts.validate(defaultPrompts().toValue() + mapOf("overrides" to mapOf("__proto__" to mapOf("text" to "x")))))
    }
    @Test fun legacyHistoryRemainsExplicitInsteadOfInventingAFieldDiff(): Unit = store().use { db ->
        val prompts = prompts(db)
        raw(db, RuntimePrompts.VERSION + "0", PromptVersion(0, null, "", "defaults", defaultPrompts()).toValue())
        val legacy = mapOf("config" to mapOf("orchestrator" to "Earlier prompt format"))
        raw(db, RuntimePrompts.VERSION + "1", PromptVersion(1, 0, CLOCK, "panel", defaultPrompts().copy(scope = "Imported scope"), legacy).toValue())
        raw(db, RuntimePrompts.REVISION, 1)
        prompts.save(defaultPrompts(), 1, "tool")
        assertEquals(listOf("legacy"), prompts.history(0, 1).revisions.single().changed)
        val first = prompts.history(1, 1).revisions.single()
        assertEquals(listOf("legacy"), first.changed); assertEquals(legacy, first.version.legacy)
        assertEquals(legacy, prompts.version(1).legacy)
    }
    @Test fun skillsFollowUpstreamRegistrationOrderAndUseOverrides(): Unit = store().use { db ->
        val config = defaultPrompts().copy(skills = linkedMapOf("release" to "Tag releases.", "notes" to "Keep notes."), overrides = mapOf("skill/github" to PromptOverride("Our GitHub skill.")))
        assertEquals(listOf("feishu", "github", "release", "notes"), prompts(db).skills(config).map { it.first })
        assertEquals("Our GitHub skill.", prompts(db).skills(config)[1].second)
        val without = RuntimePrompts(db, { 100000 }, ::variables, { false })
        assertEquals(listOf("github", "release", "notes"), without.skills(config).map { it.first })
        assertTrue(composeSkill(defaultPrompts(), "github").contains("## CLI usage")); assertEquals("", composeSkill(config, "missing"))
    }
    @Test fun failedSqliteSaveRollsBackBaselineVersionPointerAndBuiltInText(): Unit = store().use { db ->
        val prompts = prompts(db); val before = snapshot(db)
        db.sql { it.execute("CREATE TRIGGER refuse_prompt_snapshot BEFORE INSERT ON kv WHEN NEW.key='prompt-version:1' BEGIN SELECT RAISE(ABORT,'reject prompt snapshot'); END") }
        val error = assertThrows(Exception::class.java) { prompts.save(edited("runtime/shared", "Override"), 0, "panel") }
        assertEquals(before, snapshot(db)); assertEquals(0L, prompts.current().revision)
        assertTrue(db.keys(RuntimePrompts.BUILT_IN).isEmpty()); assertTrue(db.keys(RuntimePrompts.VERSION).isEmpty())
        trace("rollback", "PP02" to "Validated", "PP08" to "Rejected", proof = JSONObject().put("unchanged", before == snapshot(db)).put("error", error.message))
    }
    @Test fun packagedResourcesMatchTheVerifiedArchiveAndNormalizeExactly() {
        val loader = javaClass.classLoader
        val manifest = JSONObject(loader.getResourceAsStream(RuntimePromptResources.ROOT + "provenance.json")!!.use { String(it.readBytes(), Charsets.UTF_8) })
        assertEquals("8c32a9dc5d72c033816c6a8110b37f40cf94fba4", manifest.getString("commit"))
        val files = manifest.getJSONArray("files"); var verified = 0
        for (index in 0 until files.length()) {
            val file = files.getJSONObject(index); if (!file.getBoolean("resource")) continue
            val bytes = loader.getResourceAsStream(RuntimePromptResources.ROOT + file.getString("path"))!!.use { it.readBytes() }
            assertEquals(file.getLong("bytes"), bytes.size.toLong()); assertEquals(file.getString("sha256"), digest(bytes)); verified++
        }
        assertEquals(18, verified)
        val resources = RuntimePromptResources { path -> when {
            path.endsWith("crlf.md") -> "One.\r\nTwo. \r\n \t\r\n\r\nThree.\r\n"
            path.endsWith("blank.md") -> " \n\t\uFEFF"
            path.endsWith("SKILL.md") -> "No frontmatter"
            else -> null
        } }
        assertEquals("One. Two.\nThree.", resources.promptFile("crlf"))
        assertTrue(assertThrows(Exception::class.java) { resources.promptFile("blank") }.message!!.contains("Empty packaged file"))
        assertTrue(assertThrows(Exception::class.java) { resources.promptFile("absent") }.message!!.contains("Missing packaged file"))
        assertTrue(assertThrows(Exception::class.java) { resources.skill("github") }.message!!.contains("Invalid packaged skill"))
    }
    @Test fun transcriptProjectionPreservesContentButOmitsReasoningAndNonMessages() {
        val message = JSONObject().put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "answer"))
            .put(JSONObject().put("type", "reasoning").put("text", "private")))
        val event = JSONObject().put("type", "assistant/message").put("data", JSONObject().put("message", message))
        val projected = transcriptEntry(event)!!
        assertEquals(1, projected.getJSONObject("message").getJSONArray("content").length())
        assertEquals(2, message.getJSONArray("content").length()); assertFalse(projected.toString().contains("private"))
        assertNull(transcriptEntry(JSONObject().put("type", "assistant/usage")))
        assertEquals("it changes fewer than 30 lines (additions plus deletions);", autoMergeThreshold(30))
    }
    @Test fun prototypeComparisonSnapshotComesFromRealSavedVersions(): Unit = store().use { db ->
        db.saveSettings(SuperAgentSettings())
        val prompts = prompts(db)
        val config = defaultPrompts().copy(communication = "Say little.", scope = "", delivery = "Attach screenshots.",
            skills = linkedMapOf("release" to "Tag releases.", "notes" to "Keep originals."), overrides = linkedMapOf(
                "runtime/shared" to PromptOverride("Shared override."), "runtime/environment" to PromptOverride("ENV\n{variables}\n{constructor}"),
                "runtime/policy" to PromptOverride("POLICY {version} {mode}\n{rules}"), "skill/github" to PromptOverride("GitHub override.")))
        val preview = prompts.preview(config); val first = prompts.save(config, 0, "panel")
        val second = prompts.save(first.config.copy(scope = "Updated scope"), 1, "tool")
        val restored = prompts.save(prompts.version(0).config, 2, "panel")
        val output = linkedMapOf<String, Any?>("settings" to db.settings().toValue(), "variables" to variables().map { mapOf("key" to it.key, "value" to it.value,
            "description" to mapOf("zh" to it.description.zh, "en" to it.description.en), "owner" to it.owner) },
            "input" to config.toValue(), "defaults" to defaultPrompts().toValue(), "builtIns" to builtInParts().mapValues { it.value.toValue() },
            "preview" to preview.toValue(), "first" to first.toValue(), "second" to second.toValue(), "restored" to restored.toValue(),
            "history" to prompts.history().toValue(), "skills" to prompts.skills(first.config).map { listOf(it.first, it.second) },
            "defaultChanged" to prompts.defaultChanged(first.config).map { it.toValue() }, "encodedConfig" to PolicyJson.stringify(first.config.toValue()),
            "utf16Length" to PolicyJson.stringify(first.config.toValue()).length)
        System.getProperty("promptsEvidence")?.let { path -> File(path).mkdirs(); File(path, "prototype-kotlin.json").writeText(PolicyJson.stringify(output)) }
        assertEquals(3L, prompts.current().revision); assertEquals(defaultPrompts(), prompts.current().config)
    }

    private fun store() = Store(JdbcSqliteDatabase(folder.newFile()))
    private fun prompts(db: Store, limit: Int = 100000) = RuntimePrompts(db, { limit }, ::variables, { true }, { CLOCK })
    private fun edited(part: String, text: String, base: String? = null) = defaultPrompts().copy(overrides = linkedMapOf(part to PromptOverride(text, base)))
    private fun snapshot(db: Store) = db.readSql { sql -> sql.query("SELECT key,value FROM kv ORDER BY key").map { it.text(0) to it.text(1) } }
    private fun raw(db: Store, key: String, value: Any?) { db.sql { it.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, PolicyJson.stringify(value)) } }
    private fun trace(name: String, vararg edges: Pair<String, String>, proof: JSONObject) {
        System.getProperty("promptsEvidence")?.let { path -> File(path).mkdirs(); File(path, name + ".json").writeText(JSONObject().put("scenario", name)
            .put("trace", JSONArray(edges.map { (event, state) -> JSONObject().put("event", event).put("state", state).put("proof", proof) })).toString(2)) }
    }
    companion object {
        const val CLOCK = "2026-12-01T00:00:00.000Z"
        const val ENV_LINE = "- DSH_SUPERAGENT_GITHUB_REPOSITORY = \"acme/widgets\": The repository."
        fun variables() = listOf(PromptVariable("DSH_SUPERAGENT_GITHUB_REPOSITORY", "acme/widgets", Localized("仓库", "The repository"), "github"))
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
