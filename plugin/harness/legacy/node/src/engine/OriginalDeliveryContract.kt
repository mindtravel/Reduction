package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import org.json.JSONArray
import org.json.JSONObject

/** Verifiable deliverables named by the original request, before the model proposes a plan. */
class OriginalDeliveryContract private constructor(val requirements: List<Requirement>) {
    data class Source(val path: String, val text: String)
    data class Location(val source: String, val line: Int) {
        init { require(source.isNotBlank() && line > 0) }

        internal fun toJson(): JSONObject = JSONObject().put("source", source).put("line", line)
    }

    enum class Kind(val wire: String) { FILE("file"), ZIP("zip") }
    enum class MemberType(val wire: String) { FILE("file"), XLSX("xlsx"), ZIP("zip"), DIRECTORY("directory") }

    @ConsistentCopyVisibility
    data class Sheet internal constructor(val name: String, val headers: List<String>, val filterable: Boolean, val category: Boolean = false) {
        fun toJson(): JSONObject = JSONObject().put("name", name).apply {
            if (headers.isNotEmpty()) put("headers", JSONArray(headers))
            if (filterable) put("filterable", true)
            if (category) put("category", true)
        }
    }

    @ConsistentCopyVisibility
    data class Entry internal constructor(
        val path: String,
        val type: MemberType,
        val location: Location?,
        val filterable: Boolean = false,
        val sheets: List<Sheet> = emptyList(),
        val headers: List<String> = emptyList()
    ) {
        fun toJson(): JSONObject = JSONObject().put("path", path).put("type", type.wire).apply {
            location?.let { put("location", it.toJson()) }
            if (filterable) put("filterable", true)
            if (sheets.isNotEmpty()) put("sheets", JSONArray(sheets.map(Sheet::toJson)))
            if (headers.isNotEmpty()) put("headers", JSONArray(headers))
        }
    }

    @ConsistentCopyVisibility
    data class Requirement internal constructor(
        val id: String,
        val kind: Kind,
        val path: String?,
        val entries: List<Entry>,
        val location: Location?,
        val filterable: Boolean = false,
        val sheets: List<Sheet> = emptyList(),
        val headers: List<String> = emptyList()
    ) {
        val type: MemberType get() = if (kind == Kind.ZIP) MemberType.ZIP else fileType(checkNotNull(path))

        fun toJson(): JSONObject = JSONObject().put("id", id).put("kind", kind.wire).apply {
            path?.let { put("path", it) }
            if (kind == Kind.ZIP) put("entries", JSONArray(entries.map(Entry::toJson)))
            location?.let { put("location", it.toJson()) }
            if (filterable) put("filterable", true)
            if (sheets.isNotEmpty()) put("sheets", JSONArray(sheets.map(Sheet::toJson)))
            if (headers.isNotEmpty()) put("headers", JSONArray(headers))
        }
    }

    fun toJson(): JSONObject = JSONObject().put("version", VERSION)
        .put("requirements", JSONArray(requirements.map(Requirement::toJson)))

    fun missingPlanOutputs(deliverables: Iterable<JSONObject>): List<String> {
        val planned = deliverables.mapNotNull(::plannedRequirement)
        val declared = planned.map(Requirement::id).filter(String::isNotEmpty)
        require(declared.distinct().size == declared.size) { "同一原始交付项只能由一个计划槽负责" }
        require(planned.map(Requirement::path).distinct().size == planned.size) { "不同交付项不能合用同一产物路径" }
        return requirements.filterNot { it.id in declared }.map { it.path ?: "ZIP" }
    }

    fun requirePlanCoverage(deliverables: Iterable<JSONObject>) {
        val missing = missingPlanOutputs(deliverables)
        require(missing.isEmpty()) { "计划未覆盖原始交付要求：${missing.joinToString("；")}" }
    }

    /** Bind one model-declared artifact to the exact host-frozen requirement. */
    fun plannedRequirement(deliverable: JSONObject): Requirement? {
        val kind = Kind.entries.singleOrNull { it.wire == deliverable.optString("kind") } ?: return null
        val subject = portablePath(deliverable.optionalString("subject")
            ?: throw IllegalArgumentException("计划须提供可定位的产物路径"))
        require(subject == subject.trim() && '\\' !in subject) { "计划须使用产物的规范相对路径" }
        require(setOf("entries", "filterable", "sheets", "headers").none(deliverable::has)) {
            "归档条目和工作簿校验由原始交付契约提供"
        }
        val id = deliverable.optionalString("requirementId") ?: return requirement(kind, subject, emptyList(), null)
        val required = requirements.singleOrNull { it.id == id }
            ?: throw IllegalArgumentException("计划引用了未登记的交付项：$id")
        require(kind == required.kind) { "计划降低了原始交付类型：$id" }
        require(required.path == null || subject == required.path) { "计划改写了原始交付路径：$id" }
        val planned = requirement(kind, subject, required.entries, required.location, required.filterable, required.sheets, required.headers)
        return planned.copy(id = id)
    }

    companion object {
        const val VERSION = 1

        fun extract(goal: String, sources: Iterable<Source>, structured: JSONObject? = null): OriginalDeliveryContract {
            val floor = mergeRequirements(
                OriginalDeliveryText.parse(Source("goal", goal)) + sources.flatMap(OriginalDeliveryText::parse)
            ).mapIndexed { index, required -> required.copy(id = generatedId(index)) }
            if (structured == null) return OriginalDeliveryContract(floor)
            val supplied = fromJson(structured)
            if (floor.isEmpty()) return supplied
            val result = floor.toMutableList()
            val matched = mutableSetOf<Int>()
            val declared = structured.getJSONArray("requirements")
            val explicitIds = supplied.requirements.indices.filter { declared.getJSONObject(it).has("id") }
                .map { supplied.requirements[it].id }.toSet()
            val soleOriginalZip = floor.indices.singleOrNull { floor[it].kind == Kind.ZIP }
            val soleSuppliedZip = supplied.requirements.count { it.kind == Kind.ZIP } == 1
            var nextId = 0
            for ((index, addition) in supplied.requirements.withIndex()) {
                val input = declared.getJSONObject(index)
                val byId = if (input.has("id")) floor.indexOfFirst { it.id == addition.id } else -1
                val byPath = floor.indexOfFirst { it.path == addition.path && it.kind == addition.kind }
                require(byId < 0 || byPath < 0 || byId == byPath) { "结构化交付项的编号和路径指向不同原始要求" }
                val target = when {
                    byId >= 0 -> byId
                    byPath >= 0 -> byPath
                    addition.kind == Kind.ZIP && soleSuppliedZip && soleOriginalZip != null &&
                        (floor[soleOriginalZip].path == null || addition.path == null) -> soleOriginalZip
                    else -> -1
                }
                if (target >= 0) {
                    val original = floor[target]
                    require(matched.add(target) && original.kind == addition.kind &&
                        (original.path == null || addition.path == null || original.path == addition.path)) {
                        "结构化清单与原始交付项冲突：${original.path ?: original.id}"
                    }
                    requireCompatibleFlags(original.toJson(), input)
                    val id = if (input.has("id")) addition.id else original.id
                    result[target] = original.copy(id = id, path = original.path ?: addition.path).merge(addition)
                } else {
                    require(addition.kind != Kind.ZIP || floor.indices.none { i -> floor[i].kind == Kind.ZIP &&
                        floor[i].path == null && i !in matched && floor[i].id !in explicitIds }) {
                        "有多个可能的 ZIP，请用原始交付项编号明确归属"
                    }
                    var id = addition.id
                    if (!input.has("id")) {
                        do { id = generatedId(nextId++) } while (id in explicitIds || result.any { it.id == id })
                    }
                    result += addition.copy(id = id)
                }
            }
            require(result.map { it.id }.distinct().size == result.size) { "合并后的交付项编号重复" }
            return OriginalDeliveryContract(result)
        }

        private fun requireCompatibleFlags(original: JSONObject, input: JSONObject) {
            require(!original.optBoolean("filterable") || !input.has("filterable") || input.getBoolean("filterable")) {
                "结构化清单不能撤销原题要求的筛选"
            }
            require(!original.has("name") || original.optBoolean("category") || !input.optBoolean("category")) {
                "结构化清单不能撤销原题明确指定的工作表名称"
            }
            for ((key, identity) in listOf("entries" to "path", "sheets" to "name")) {
                val before = original.optJSONArray(key) ?: continue
                val after = input.optJSONArray(key) ?: continue
                fun label(row: JSONObject) = row.getString(identity).trim().replace('\\','/')
                val existing = (0 until before.length()).map(before::getJSONObject).associateBy(::label)
                for (i in 0 until after.length()) {
                    val item = after.optJSONObject(i) ?: continue
                    val prior = existing[label(item)] ?: if (key == "sheets") existing.values.singleOrNull {
                        (it.optBoolean("category") || item.optBoolean("category")) && categoryKey(label(it)) == categoryKey(label(item))
                    } else null
                    prior?.let { requireCompatibleFlags(it,item) }
                }
            }
        }

        fun fromJson(json: JSONObject): OriginalDeliveryContract {
            require(json.keySet() == setOf("version", "requirements") && json.get("version") == VERSION) {
                "不支持此原始交付契约版本"
            }
            val requirements = json.getJSONArray("requirements")
            val decoded = (0 until requirements.length()).map { index ->
                val row = requirements.getJSONObject(index)
                require(row.keySet().all { it in setOf("id", "kind", "path", "entries", "location", "filterable", "sheets", "headers") })
                val kind = Kind.entries.singleOrNull { it.wire == row.getString("kind") }
                    ?: throw IllegalArgumentException("未知交付类型")
                val id = row.optionalString("id") ?: generatedId(index)
                require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,39}"))) { "无效的原始交付项编号" }
                requirement(kind, row.optionalString("path"), row.optionalEntries(), row.location(),
                    row.flag("filterable"), row.sheets(), row.headers()).copy(id = id)
            }
            require(decoded.map(Requirement::id).distinct().size == decoded.size) { "原始交付项编号重复" }
            val paths = decoded.mapNotNull(Requirement::path)
            require(paths.distinct().size == paths.size) { "原始交付路径重复" }
            return OriginalDeliveryContract(decoded)
        }

        private fun generatedId(index: Int) = "artifact-" + (index + 1)

        /** Decode the same member declarations used by planning and artifact verification. */
        fun archiveEntries(entries: JSONArray): List<Entry> = (0 until entries.length()).map { index ->
            when (val row = entries.get(index)) {
                is String -> entry(row)
                is JSONObject -> {
                    require(row.keySet().all { it in setOf("path", "type", "location", "filterable", "sheets", "headers") })
                    val type = row.optionalString("type")?.let { wire ->
                        MemberType.entries.singleOrNull { it.wire == wire }
                            ?: throw IllegalArgumentException("未知归档条目类型")
                    }
                    entry(row.getString("path"), type, row.location(), row.flag("filterable"), row.sheets(), row.headers())
                }
                else -> throw IllegalArgumentException("无效的归档条目")
            }
        }.also { require(it.map(Entry::path).distinct().size == it.size) { "归档条目重复" } }

        internal fun entry(
            rawPath: String,
            declared: MemberType? = null,
            location: Location? = null,
            filterable: Boolean = false,
            sheets: List<Sheet> = emptyList(),
            headers: List<String> = emptyList()
        ): Entry {
            val candidate = rawPath.trim().replace('\\', '/')
            val directory = declared == MemberType.DIRECTORY || candidate.endsWith('/')
            val path = portablePath(candidate.removeSuffix("/"))
            val inferred = if (directory) MemberType.DIRECTORY else fileType(path)
            require(declared == null || declared == inferred) { "归档条目类型与路径不符：$rawPath" }
            checkWorkbook(inferred, filterable, sheets, headers)
            return Entry(path + if (directory) "/" else "", inferred, location, filterable, sheets.toList(), headers.toList())
        }

        internal fun requirement(
            kind: Kind,
            path: String?,
            entries: List<Entry>,
            location: Location?,
            filterable: Boolean = false,
            sheets: List<Sheet> = emptyList(),
            headers: List<String> = emptyList()
        ): Requirement {
            val name = path?.let { portablePath(it.trim().replace('\\', '/')) }
            when (kind) {
                Kind.FILE -> require(name != null && !name.endsWith(".zip", ignoreCase = true) && entries.isEmpty()) {
                    "文件要有路径，ZIP 要声明为归档"
                }
                Kind.ZIP -> require(name == null || name.endsWith(".zip", ignoreCase = true)) { "归档名须以 .zip 结尾" }
            }
            val type = if (kind == Kind.ZIP) MemberType.ZIP else fileType(checkNotNull(name))
            checkWorkbook(type, filterable, sheets, headers)
            return Requirement("", kind, name, entries.toList(), location, filterable, sheets.toList(), headers.toList())
        }

        internal fun namedSheet(name: String) = Sheet(name.trim(), emptyList(), false).also {
            require(it.name.isNotEmpty() && it.name.none(Char::isISOControl)) { "无效的工作表名" }
        }

        private fun checkWorkbook(type: MemberType, filterable: Boolean, sheets: List<Sheet>, headers: List<String>) {
            require(type == MemberType.XLSX || !filterable && sheets.isEmpty() && headers.isEmpty()) { "仅 XLSX 支持工作表检查" }
            require(sheets.map(Sheet::name).distinct().size == sheets.size) { "工作表要求重复" }
        }

        private fun fileType(path: String) = when {
            path.endsWith(".xlsx", ignoreCase = true) -> MemberType.XLSX
            path.endsWith(".zip", ignoreCase = true) -> MemberType.ZIP
            else -> MemberType.FILE
        }

        private fun portablePath(path: String): String {
            require(path.isNotEmpty() && path.split('/').all { segment ->
                segment.isNotBlank() && !segment.endsWith('.') && !segment.endsWith(' ') &&
                    segment.none { it.isISOControl() || it in "<>:\"|?*" } &&
                    !windowsDevice.matches(segment.substringBefore('.'))
            }) { "无效的交付路径：$path" }
            return path
        }

        private val windowsDevice = Regex("(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])", RegexOption.IGNORE_CASE)

        private fun JSONObject.optionalString(key: String): String? = if (has(key))
            get(key) as? String ?: throw IllegalArgumentException("交付字段须为字符串：$key") else null
        private fun JSONObject.optionalEntries(): List<Entry> = if (has("entries")) archiveEntries(getJSONArray("entries")) else emptyList()
        private fun JSONObject.flag(key: String): Boolean = if (has(key))
            get(key) as? Boolean ?: throw IllegalArgumentException("交付字段须为布尔值：$key") else false
        private fun JSONObject.sheets(): List<Sheet> {
            val rows = if (has("sheets")) getJSONArray("sheets") else return emptyList()
            return (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                require(row.keySet().all { it in setOf("name", "headers", "filterable", "category") })
                namedSheet(row.getString("name")).copy(headers = row.headers(), filterable = row.flag("filterable"), category = row.flag("category"))
            }
        }
        private fun JSONObject.headers(): List<String> {
            val rows = if (has("headers")) getJSONArray("headers") else return emptyList()
            return (0 until rows.length()).map { rows.getString(it) }.also {
                require(it.all(String::isNotBlank) && it.distinct().size == it.size) { "工作表字段须具名且不重复" }
            }
        }
        private fun JSONObject.location(): Location? = if (has("location")) getJSONObject("location").let {
            require(it.keySet() == setOf("source", "line"))
            Location(it.getString("source"), it.get("line") as? Int ?: throw IllegalArgumentException("无效的原件行号"))
        } else null

        private fun mergeRequirements(requirements: List<Requirement>): List<Requirement> {
            val distinct = linkedMapOf<Pair<Kind, String?>, Requirement>()
            for (current in requirements) {
                val key = current.kind to current.path
                val existing = distinct[key]
                distinct[key] = if (existing == null) current else existing.merge(current)
            }
            val anonymous = distinct[Kind.ZIP to null]
            val named = distinct.values.singleOrNull { it.kind == Kind.ZIP && it.path != null }
            if (anonymous != null && named != null) {
                distinct.remove(Kind.ZIP to null)
                distinct[Kind.ZIP to named.path] = named.merge(anonymous)
            }
            return distinct.values.toList()
        }

        private fun Requirement.merge(other: Requirement): Requirement = copy(
            entries = (entries + other.entries).groupBy { it.path.removeSuffix("/") }.values.map { entries ->
                require(entries.all { it.type == entries.first().type }) { "同一归档路径的文件和目录要求冲突：${entries.first().path}" }
                entries.first().copy(filterable = entries.any(Entry::filterable),
                    sheets = mergeSheets(entries.flatMap(Entry::sheets)), headers = entries.flatMap(Entry::headers).distinct())
            },
            filterable = filterable || other.filterable,
            sheets = mergeSheets(sheets + other.sheets),
            headers = (headers + other.headers).distinct()
        )

        internal fun sheetKey(name: String) = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
            .filterNot { it.isWhitespace() }.lowercase()

        internal fun categoryKey(name: String) = sheetKey(name.replace(categoryQualifier, "")).filterNot { it in "-_‐‑–—" }

        private val categoryQualifier = Regex("""(?:以及|及|和|与)其[他它]|\band\s+other\b""", RegexOption.IGNORE_CASE)

        internal fun mergeSheets(sheets: List<Sheet>): List<Sheet> {
            val merged = mutableListOf<Sheet>()
            for (sheet in sheets) {
                val exact = merged.indexOfFirst { it.name == sheet.name }
                val index = if (exact >= 0) exact else {
                    val aliases = merged.indices.filter { i -> (merged[i].category || sheet.category) &&
                        categoryKey(merged[i].name) == categoryKey(sheet.name) }
                    require(aliases.size <= 1) { "工作表类别无法唯一绑定：${sheet.name}" }
                    aliases.singleOrNull()
                }
                if (index == null) merged += sheet else {
                    val prior = merged[index]
                    val identity = if (prior.category && !sheet.category) sheet else prior
                    merged[index] = identity.copy(headers = (prior.headers + sheet.headers).distinct(),
                        filterable = prior.filterable || sheet.filterable)
                }
            }
            return merged
        }
    }
}
