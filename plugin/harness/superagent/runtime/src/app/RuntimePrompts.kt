/* Port of pinned SuperAgent app/{prompts,context,skill-files,versions}.ts. MIT; see resources/superagent/upstream/LICENSE. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.JS_SPACE
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.jsTrim
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant

private fun objectValue(value: Any?, label: String): NativeData {
    val raw = when (value) { is JSONObject -> PolicyJson.fromJson(value); else -> value }
    require(raw is Map<*, *> && raw.keys.all { it is String }) { label + " must be an object" }
    @Suppress("UNCHECKED_CAST") return raw as NativeData
}
private fun NativeData.strict(vararg fields: String) { require(keys.all { it in fields }) { "Unknown prompt field" } }
private fun NativeData.text(field: String): String = get(field) as? String ?: error("Prompt field " + field + " must be a string")
private fun jsonValue(value: NativeData) = JSONObject(PolicyJson.stringify(value))

data class PromptOverride(val text: String, val base: String? = null) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("text" to text).also { if (base != null) it["base"] = base }
}
data class PromptConfig(val communication: String, val scope: String, val delivery: String,
                        val skills: Map<String, String>, val overrides: Map<String, PromptOverride>? = null) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("communication" to communication, "scope" to scope, "delivery" to delivery,
        "skills" to skills).also { if (overrides != null) it["overrides"] = overrides.mapValues { entry -> entry.value.toValue() } }
    fun toJson() = jsonValue(toValue())
    companion object {
        fun fromValue(value: Any?): PromptConfig {
            val raw = objectValue(if (value is PromptConfig) value.toValue() else value, "Prompt config")
            raw.strict("communication", "scope", "delivery", "skills", "overrides")
            val skills = objectValue(raw["skills"], "Prompt skills").mapValues { (name, content) ->
                require(Regex("^[a-z][a-z0-9-]*$").matches(name)) { "Invalid skill name" }
                require(name != "github" && name != "feishu") { "This name belongs to a built-in skill" }
                content as? String ?: error("Skill text must be a string")
            }
            val overrides = if (!raw.containsKey("overrides")) null else objectValue(raw["overrides"], "Prompt overrides")
                .filterKeys { it != "__proto__" }.mapValues { (_, entry) ->
                    val item = objectValue(entry, "Prompt override"); item.strict("text", "base")
                    PromptOverride(item.text("text"), if (item.containsKey("base")) item.text("base") else null)
                }
            return PromptConfig(raw.text("communication"), raw.text("scope"), raw.text("delivery"), skills, overrides)
        }
    }
}
data class PromptVersion(val revision: Long, val previousRevision: Long?, val savedAt: String, val source: String,
                         val config: PromptConfig, val legacy: NativeData? = null) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("revision" to revision, "previousRevision" to previousRevision,
        "savedAt" to savedAt, "source" to source, "config" to config.toValue()).also { if (legacy != null) it["legacy"] = legacy }
    fun toJson() = jsonValue(toValue())
    companion object {
        fun fromValue(value: Any?): PromptVersion {
            val raw = objectValue(value, "Prompt version")
            return PromptVersion((raw["revision"] as Number).toLong(), (raw["previousRevision"] as? Number)?.toLong(), raw.text("savedAt"), raw.text("source"),
                PromptConfig.fromValue(raw["config"]), raw["legacy"]?.let { objectValue(it, "Legacy prompt config") })
        }
    }
}
data class PromptVariable(val key: String, val value: String, val description: Localized, val owner: String)
data class BuiltInPromptPart(val roles: List<SessionRole>, val text: String, val placeholders: List<String> = emptyList()) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("roles" to roles.map { it.name }, "text" to text)
        .also { if (placeholders.isNotEmpty()) it["placeholders"] = placeholders }
}
data class BundledPromptSkill(val name: String, val description: String, val content: String, val path: String)
data class PromptPolicySection(val key: String, val text: String)
data class PromptPart(val name: String, val kind: String, val text: String, val key: String? = null, val heading: String? = null) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("name" to name, "kind" to kind).also {
        if (key != null) it["key"] = key; if (heading != null) it["heading"] = heading; it["text"] = text
    }
}
data class DefaultChange(val part: String, val base: String? = null, val previous: String? = null, val removed: Boolean = false) {
    fun toValue(): NativeData = linkedMapOf<String, Any?>("part" to part).also {
        if (base != null) it["base"] = base; if (previous != null) it["previous"] = previous; if (removed) it["removed"] = true
    }
    fun toJson() = jsonValue(toValue())
}
data class PromptPreview(val orchestrator: String, val worker: String, val parts: Map<SessionRole, List<PromptPart>>,
                         val skills: Map<String, String>, val scope: String) {
    fun toValue(): NativeData = linkedMapOf("orchestrator" to orchestrator, "worker" to worker,
        "parts" to parts.entries.associateTo(linkedMapOf()) { it.key.name to it.value.map(PromptPart::toValue) }, "skills" to skills, "scope" to scope)
    fun toJson() = jsonValue(toValue())
}
data class PromptRevisionSummary(val version: PromptVersion, val changed: List<String>) {
    val revision get() = version.revision
    fun toValue(): NativeData = LinkedHashMap(version.toValue()).apply { remove("config"); put("changed", changed) }
    fun toJson() = jsonValue(toValue())
}
data class PromptHistory(val revisions: List<PromptRevisionSummary>, val nextOffset: Long?) {
    fun toValue(): NativeData = linkedMapOf("revisions" to revisions.map(PromptRevisionSummary::toValue), "next_offset" to nextOffset)
    fun toJson() = jsonValue(toValue())
}
class PromptConflict(message: String) : IllegalStateException(message)

/** Required packaged defaults, with the upstream paragraph and skill-frontmatter parsing. */
class RuntimePromptResources(private val read: (String) -> String?) {
    private fun packaged(path: String): String {
        val text = read(path)?.replace("\r\n", "\n") ?: error("Missing packaged file: " + path)
        check(jsTrim(text).isNotEmpty()) { "Empty packaged file: " + path }
        return text
    }
    /** Reduction's own text for a prompt file when it has one; otherwise the archived upstream text. */
    fun promptFile(name: String): String {
        val own = read(REDUCTION_ROOT + "prompts/" + name + ".md")?.replace("\r\n", "\n")?.takeIf { jsTrim(it).isNotEmpty() }
        val text = jsTrim(own ?: packaged(ROOT + "prompts/" + name + ".md"))
        return text.split(Regex("\n(?:[ \t]*\n)+")).joinToString("\n") { paragraph -> paragraph.split('\n').joinToString(" ") { jsTrim(it) } }
    }
    fun skill(name: String): BundledPromptSkill {
        val path = ROOT + "skills/dsh-superagent-" + name + "/SKILL.md"
        val match = Regex("^---\nname: ([^\n]+)\ndescription: ([^\n]+)\n---\n\n([\\s\\S]*)$").matchEntire(packaged(path))
            ?: error("Invalid packaged skill: " + path)
        return BundledPromptSkill(match.groupValues[1], match.groupValues[2], match.groupValues[3], path)
    }
    private val defaults by lazy { PromptConfig(promptFile("team/communication"), promptFile("team/scope"), promptFile("team/delivery"), linkedMapOf()) }
    fun defaultPrompts() = defaults.copy(skills = linkedMapOf())
    private val parts by lazy {
        val both = listOf(SessionRole.orchestrator, SessionRole.worker); val main = listOf(SessionRole.orchestrator); val worker = listOf(SessionRole.worker)
        val cli = promptFile("cli"); val handoff = promptFile("handoff")
        linkedMapOf(
            "runtime/shared" to BuiltInPromptPart(both, promptFile("shared")), "runtime/orchestrator" to BuiltInPromptPart(main, promptFile("orchestrator")),
            "runtime/worker" to BuiltInPromptPart(worker, promptFile("worker")), "runtime/subscriptions" to BuiltInPromptPart(both, "## subscriptions\n" + promptFile("subscriptions")),
            "runtime/replies" to BuiltInPromptPart(both, "## replies\n" + promptFile("replies")), "runtime/dispatch" to BuiltInPromptPart(main, "## dispatch\n" + promptFile("dispatch")),
            "runtime/work" to BuiltInPromptPart(worker, "## work\n" + promptFile("work")), "runtime/admission" to BuiltInPromptPart(main, promptFile("admission")),
            "runtime/handoff/orchestrator" to BuiltInPromptPart(main, handoff + "\n" + promptFile("handoff-orchestrator")),
            "runtime/handoff/worker" to BuiltInPromptPart(worker, handoff + "\n" + promptFile("handoff-worker")),
            "runtime/environment" to BuiltInPromptPart(both, ENVIRONMENT_HEADING + "\n{variables}", listOf("{variables}")),
            "runtime/policy" to BuiltInPromptPart(main, POLICY_HEAD + " The enabled rules, by name and id:\n{rules}", listOf("{version}", "{mode}", "{rules}")),
            "runtime/policy/none" to BuiltInPromptPart(main, POLICY_HEAD + " No rule is enabled: a proactive candidate can only be ignored.", listOf("{version}", "{mode}")),
            "skill/feishu" to BuiltInPromptPart(both, skill("feishu").content + "\n\n## CLI usage\n" + cli),
            "skill/github" to BuiltInPromptPart(both, skill("github").content + "\n\n## CLI usage\n" + cli))
    }
    fun builtInParts(): Map<String, BuiltInPromptPart> = parts
    companion object {
        /** The pinned upstream prompts, kept byte-identical as the archive and the fallback. */
        const val ROOT = "superagent/upstream/"
        /** Reduction's general-purpose prompts, which take the place of the upstream ones file for file. */
        const val REDUCTION_ROOT = "superagent/reduction/"
        val bundled = RuntimePromptResources { path -> RuntimePromptResources::class.java.classLoader.getResourceAsStream(path)?.use { String(it.readBytes(), Charsets.UTF_8) } }
    }
}
private const val ENVIRONMENT_HEADING = "Execution environment (from this installation's settings; it takes precedence over any repository or account named elsewhere in these instructions; an empty value means that part is not configured here). The prepare command of a ticket directory reads the same variables:"
private const val POLICY_HEAD = "## Policy\nPolicy version {version}; accept mode {mode}. The accept mode and the rules decide proactive candidates only: an explicit request is routed as dispatch says, in any mode and whatever the rules."
private const val PREVIEW_SCOPE = "Team sections, skills, and overrides of built-in parts, which follow their built-in text until overridden. Workers additionally inherit the host prompt and repository AGENTS.md. Prompt text changes what the agents are told, not what dsh-superagent allows: tool permissions, the gate and account wrappers stay."
const val SUPERAGENT_SKILL_PREFIX = "dsh-superagent-"
val TEAM_PROMPT_SECTIONS = listOf("communication", "scope", "delivery")
fun promptFile(name: String) = RuntimePromptResources.bundled.promptFile(name)
fun defaultPrompts() = RuntimePromptResources.bundled.defaultPrompts()
fun builtInParts() = RuntimePromptResources.bundled.builtInParts()
fun builtInPart(part: String) = builtInParts()[part]
fun builtInBase(text: String) = key("prompt-built-in", text)
private fun builtIn(config: PromptConfig, part: String, parts: Map<String, BuiltInPromptPart>) = config.overrides?.get(part)?.text ?: parts.getValue(part).text
private fun fill(template: String, values: Map<String, String>) = Regex("\\{(\\w+)\\}").replace(template) { match -> values[match.groupValues[1]] ?: match.value }
fun environmentLines(variables: List<PromptVariable>) = variables.joinToString("\n") { "- " + it.key + " = " + PolicyJson.stringify(it.value) + ": " + it.description.en + "." }
fun environmentSection(config: PromptConfig, variables: List<PromptVariable>?, parts: Map<String, BuiltInPromptPart> = builtInParts()): String =
    if (variables == null) "Execution environment: dsh-superagent is waiting for setup; the management panel names what is missing."
    else fill(builtIn(config, "runtime/environment", parts), mapOf("variables" to environmentLines(variables)))
fun policySection(settings: SuperAgentSettings, config: PromptConfig = defaultPrompts(), parts: Map<String, BuiltInPromptPart> = builtInParts()): PromptPolicySection {
    fun line(text: String) = text.replace(Regex(JS_SPACE + "*\n" + JS_SPACE + "*"), " ")
    val rules = settings.policy.rules.filter { it.enabled }.map { "- " + line(it.name) + " (" + it.id + "): " + line(it.instruction) }
    val part = if (rules.isEmpty()) "runtime/policy/none" else "runtime/policy"
    return PromptPolicySection(part, fill(builtIn(config, part, parts), mapOf("version" to policyVersion(settings), "mode" to settings.eval.mode, "rules" to rules.joinToString("\n"))))
}
fun promptParts(config: PromptConfig, role: SessionRole, environment: String? = null, policy: PromptPolicySection? = null,
                parts: Map<String, BuiltInPromptPart> = builtInParts()): List<PromptPart> {
    fun fixed(name: String, part: String = name) = PromptPart(name, "fixed", builtIn(config, part, parts), key = part)
    val result = mutableListOf(fixed("runtime/shared"), fixed("runtime/" + role.name))
    for ((name, heading, text) in listOf(Triple("communication", "Communication", config.communication), Triple("scope", "Ticket scope", config.scope), Triple("delivery", "Delivery requirements", config.delivery)))
        result.add(PromptPart(name, "team", if (text.isEmpty()) "" else "## " + heading + "\n" + text, heading = "## " + heading))
    listOf("subscriptions", "replies", if (role == SessionRole.orchestrator) "dispatch" else "work").forEach { result.add(fixed("runtime/" + it)) }
    if (role == SessionRole.orchestrator) result.add(fixed("runtime/admission"))
    result.add(fixed("runtime/handoff", "runtime/handoff/" + role.name))
    if (!environment.isNullOrEmpty()) result.add(PromptPart("runtime/environment", "generated", environment, key = "runtime/environment"))
    if (role == SessionRole.orchestrator && policy != null) result.add(PromptPart("runtime/policy", "generated", policy.text, key = policy.key))
    return result.filter { it.text.isNotEmpty() }
}
fun composePrompt(config: PromptConfig, role: SessionRole, environment: String? = null, policy: PromptPolicySection? = null,
                  parts: Map<String, BuiltInPromptPart> = builtInParts()) = promptParts(config, role, environment, policy, parts).joinToString("\n\n") { it.text }
fun composeSkill(config: PromptConfig, name: String, parts: Map<String, BuiltInPromptPart> = builtInParts()) =
    if (name == "feishu" || name == "github") builtIn(config, "skill/" + name, parts) else config.skills[name] ?: ""
fun autoMergeThreshold(lines: Long) = "it changes fewer than " + lines + " lines (additions plus deletions);"
fun transcriptEntry(event: JSONObject): JSONObject? {
    val type = event.optString("type")
    if (type !in listOf("user/message", "tool/result", "assistant/message")) return null
    val data = event.getJSONObject("data"); val message = if (type == "user/message") data else data.getJSONObject("message")
    val blocks = message.getJSONArray("content")
    return JSONObject().put("type", type).put("message", JSONObject().put("role", message.get("role"))
        .put("content", JSONArray((0 until blocks.length()).map(blocks::getJSONObject).filter { it.optString("type") != "reasoning" })))
}

/** New-engine KV only. Session prompt-revision bookkeeping and notifications belong to the runtime host. */
class RuntimePrompts(private val store: Store, private val maxChars: () -> Int,
                     private val environment: () -> List<PromptVariable>?, private val feishu: () -> Boolean,
                     private val now: () -> String = { instantTime(Instant.now()) },
                     private val resources: RuntimePromptResources = RuntimePromptResources.bundled) {
    fun compose(config: PromptConfig, role: SessionRole, variables: List<PromptVariable>? = environment()): String {
        val parts = resources.builtInParts()
        return composePrompt(config, role, environmentSection(config, variables, parts), if (role == SessionRole.orchestrator) policySection(store.settings(), config, parts) else null, parts)
    }
    fun skills(config: PromptConfig): List<Pair<String, String>> = ((if (feishu()) listOf("feishu") else emptyList()) + "github" + config.skills.keys)
        .map { it to composeSkill(config, it, resources.builtInParts()) }
    fun current(): PromptVersion = revision().let { if (it == 0L) PromptVersion(0, null, "", "defaults", resources.defaultPrompts()) else version(it) }
    fun version(revision: Long): PromptVersion = stored(revision) ?: if (revision == 0L && revision() == 0L) current()
        else throw UserError("unknownPromptRevision", mapOf("revision" to revision.toString()))
    fun validate(value: Any?): PromptConfig {
        val config = PromptConfig.fromValue(value); val saved = current().config.overrides.orEmpty(); val kept = linkedMapOf<String, PromptOverride>()
        for ((name, override) in config.overrides.orEmpty()) {
            val part = resources.builtInParts()[name]
            if (part == null && name in saved) continue
            if (part == null) throw UserError("unknownPromptPart", mapOf("part" to name))
            if (jsTrim(override.text).isEmpty()) throw UserError("promptPartEmpty", mapOf("part" to name))
            val missing = part.placeholders.filter { !override.text.contains(it) }
            if (missing.isNotEmpty()) throw UserError("promptPlaceholders", mapOf("part" to name, "placeholders" to missing.joinToString(", ")))
            val base = override.base ?: saved[name]?.base ?: builtInBase(part.text)
            if (override.text != part.text) kept[name] = PromptOverride(override.text, base)
        }
        val result = config.copy(overrides = kept.takeIf { it.isNotEmpty() })
        val limit = maxChars()
        if (PolicyJson.stringify(result.toValue()).length > limit) throw UserError("promptTooLong", mapOf("limit" to limit.toString()))
        return result
    }
    fun defaultChanged(config: PromptConfig): List<DefaultChange> = config.overrides.orEmpty().mapNotNull { (name, override) ->
        val part = resources.builtInParts()[name]
        when { part == null -> DefaultChange(name, override.base, removed = true)
            override.base == null || override.base == builtInBase(part.text) -> null
            else -> DefaultChange(name, override.base, read(BUILT_IN + override.base) as? String) }
    }
    fun preview(value: Any?): PromptPreview {
        val config = validate(value); val parts = resources.builtInParts()
        val env = environmentSection(config, environment(), parts); val policy = policySection(store.settings(), config, parts)
        return PromptPreview(composePrompt(config, SessionRole.orchestrator, env, policy, parts), composePrompt(config, SessionRole.worker, env, parts = parts),
            linkedMapOf(SessionRole.orchestrator to promptParts(config, SessionRole.orchestrator, env, policy, parts),
                SessionRole.worker to promptParts(config, SessionRole.worker, env, parts = parts)), skills(config).toMap(linkedMapOf()), PREVIEW_SCOPE)
    }
    fun save(value: Any?, baseRevision: Long, source: String): PromptVersion {
        val config = validate(value)
        require(source in setOf("panel", "tool", "sync")) { "Unknown prompt save origin" }
        return store.atomic {
            val previous = current()
            if (previous.revision != baseRevision) throw PromptConflict("Prompt version changed to " + previous.revision + "; compare the latest version before saving")
            if (previous.revision == 0L && stored(0) == null) write(VERSION + "0", previous.toValue())
            for ((part, override) in config.overrides.orEmpty()) {
                val text = resources.builtInParts().getValue(part).text
                if (override.base == builtInBase(text) && read(BUILT_IN + override.base) == null) write(BUILT_IN + override.base, text)
            }
            val revision = revision() + 1
            val saved = PromptVersion(revision, previous.revision, now(), source, config)
            write(VERSION + revision, saved.toValue()); write(REVISION, revision)
            saved
        }
    }
    fun history(offset: Long = 0, limit: Int = 20): PromptHistory {
        require(offset >= 0 && limit >= 0) { "History offset and limit must not be negative" }
        val current = current(); val count = minOf(limit.toLong(), maxOf(0L, current.revision + 1 - offset)).toInt()
        val summaries = (0 until count).map { index ->
            val id = current.revision - offset - index
            val item = if (id == 0L && current.revision == 0L) current else version(id)
            val previous = item.previousRevision?.let(::stored)
            val changed = if (item.legacy != null || previous?.legacy != null) listOf("legacy") else if (previous == null) emptyList() else {
                val before = entries(previous.config); val after = entries(item.config)
                (before.keys + after.keys).distinct().filter { before[it] != after[it] }
            }
            PromptRevisionSummary(item, changed)
        }
        return PromptHistory(summaries, (offset + summaries.size).takeIf { it <= current.revision })
    }
    private fun entries(config: PromptConfig): Map<String, String> = linkedMapOf("communication" to config.communication, "scope" to config.scope, "delivery" to config.delivery).apply {
        config.skills.forEach { (name, text) -> put("skill/" + name, text) }
        config.overrides.orEmpty().forEach { (name, override) -> put(name, PolicyJson.stringify(override.toValue())) }
    }
    private fun revision() = (read(REVISION) as? Number)?.toLong() ?: 0L
    private fun stored(revision: Long) = read(VERSION + revision)?.let(PromptVersion::fromValue)
    private fun read(name: String): Any? = store.readSql { sql -> sql.query("SELECT value FROM kv WHERE key=?", name).singleOrNull()?.text(0)?.let(PolicyJson::parse) }
    private fun write(name: String, value: Any?) { store.sql { it.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", name, PolicyJson.stringify(value)) } }
    companion object { const val REVISION = "prompt-revision"; const val VERSION = "prompt-version:"; const val BUILT_IN = "prompt-built-in:" }
}
