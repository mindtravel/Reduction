package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Entry
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Kind
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Location
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.MemberType
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Requirement
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Source

/** Recognizes explicit deliverable declarations and leaves prose about format or evidence to the planner. */
internal object OriginalDeliveryText {
    private val heading = Regex("""^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
    private val deliveryHeading = Regex("""交付|成果文件|产出文件|输出文件|归档清单|deliverables?|(?:required|expected) outputs?""", RegexOption.IGNORE_CASE)
    private val zipWord = Regex("""(?i)(?<![a-z0-9])zip(?![a-z0-9])""")
    private val outlinePrefix = Regex("""^\s*(?:\d+[.)、]?\s+)?""")
    private val optional = Regex(
        """^(?:(?:请|本次)\s*)?(?:示例|样例[:：]|例如|比如|可选|备选|候选|可附|可另|可提供|可以交付|不必|无需|不要|不作为|不交付|不是必需|待定|待确认|未知是否|如有|若有|如果|视情况|暂不|examples?\b|samples?\s*[:：]|optional\b|if available\b|no need\b|do not\b|not required\b)""",
        RegexOption.IGNORE_CASE
    )
    private val optionalTag = Regex("""[（(](?:可选|备选|非必需|仅示例|待定|待确认|未知|optional|not required)[）)]""", RegexOption.IGNORE_CASE)
    private val optionalPrefix = Regex("""(?:可选|例如|比如|示例[:：]?|待定|optional|e\.g\.)\s*$""", RegexOption.IGNORE_CASE)
    private val actions = Regex(
        """(?:^|并|随后|最后|最终)(?:(?:请|本次|必须|需要|需|再|另)\s*)*(?:交付|提交|生成|输出|提供|导出|保存为|打包(?:为|成))|^(?:please\s+)?(?:deliver|submit|provide|produce|export)\s+""",
        RegexOption.IGNORE_CASE
    )
    private val zipObject = Regex("""^(?:(?:一个|一份|可离线打开的|a)\s*)*(?:zip)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val includes = Regex("""(?:内含|包含|包括|含有|成员[：:]|containing\b|with\b)""", RegexOption.IGNORE_CASE)
    private val reference = Regex("""参考|依据|根据|原件为|输入为|输入文件|来源为|基于|从中|例如|比如|示例[：:]|\b(?:using|based on|for example)\b""", RegexOption.IGNORE_CASE)
    private val sentences = Regex("""[。；;！？!?]+""")
    private val clauses = Regex("""[，,]+""")
    private val conditional = Regex("""^(?:如果|如有|若|视情况|条件允许|if available\b|if needed\b)""", RegexOption.IGNORE_CASE)
    private val listItem = Regex("""^\s*(?:[-+*]|\d+[.)])\s+(?:\[[ xX]\]\s*)?(.+)$""")
    private val fileName = Regex(
        """\x60([^\x60]+)\x60|“([^”]+)”|"([^"]+)"|(?<![\p{L}\p{N}_./\\:-])([\p{L}\p{N}_.()@#\\/-]+\.[a-zA-Z][a-zA-Z0-9]{0,9}|[\p{L}\p{N}_.()@#-]+/)(?![\p{L}\p{N}_.-])"""
    )
    private val pathSuffix = Regex("""(?:\.[a-zA-Z][a-zA-Z0-9]{0,9}|/)$""")
    private val pathCharacters = Regex("""[\p{L}\p{N}\p{M} ._/@#()+\\-]+""")
    private val tableSeparator = Regex("""^:?-{3,}:?$""")
    private val workbookFilter = Regex("""可筛选|\bfilterable\b""", RegexOption.IGNORE_CASE)
    private val archiveFilters = Regex("""(?:表格|工作簿|工作表)(?:均|都|须|应|必须)?可筛选""")
    private val uncertainFilter = Regex("""(?:不要求|未要求|无需|不必|是否|未知).{0,18}(?:可筛选|filterable)|(?:可筛选|filterable).{0,5}(?:待定|未知|可选)""",
        RegexOption.IGNORE_CASE)
    private val sheetNames = Regex("""(?:工作表(?:名称|名|命名)|sheet names?)\s*[：:]\s*([^。；;]+)""", RegexOption.IGNORE_CASE)
    private val headers = Regex("""(?:必需表头|表头(?:字段)?|required headers?)\s*[：:]\s*([^。；;]+)""", RegexOption.IGNORE_CASE)
    private val inputSuffix = Regex("""^(?:的|中的|里面的|作为输入|仅供参考|of\b|as input\b)""", RegexOption.IGNORE_CASE)
    private val fileColumns = setOf("文件/目录", "文件或目录", "文件名", "文件路径", "交付文件", "产物路径", "归档条目",
        "文件", "filename", "file", "path", "entry")
    private val explicitFileColumns = setOf("交付文件", "产物路径", "归档条目")

    private data class Archive(
        val location: Location,
        val path: String?,
        val entries: MutableList<Entry> = mutableListOf(),
        var filterable: Boolean = false
    )
    private data class Section(val level: Int, val delivery: Boolean, val excluded: Boolean, var archive: Archive?)
    private data class Table(val column: Int, val separator: Int)

    fun parse(source: Source): List<Requirement> {
        val result = mutableListOf<Requirement>()
        val sections = mutableListOf<Section>()
        val archives = mutableListOf<Archive>()
        val lines = source.text.lines()
        var fence: String? = null
        var table: Table? = null

        fun add(path: String, location: Location, archive: Archive?, detail: String) {
            val entry = namedEntry(path, location, detail)
            if (archive != null) archive.entries += entry
            else if (!path.endsWith('/')) result += output(path, emptyList(), location, detail)
        }

        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trimStart()
            val marker = trimmed.take(3).takeIf { it == "\u0060\u0060\u0060" || it == "~~~" }
            if (marker != null) {
                if (fence == null) fence = marker else if (fence == marker) fence = null
                table = null
                continue
            }
            if (fence != null || trimmed.startsWith('>')) continue
            val location = Location(source.path, index + 1)
            val title = heading.matchEntire(line)
            if (title != null) {
                table = null
                val level = title.groupValues[1].length
                while (sections.lastOrNull()?.let { it.level >= level } == true) sections.removeAt(sections.lastIndex)
                val caption = title.groupValues[2].replaceFirst(outlinePrefix, "")
                val excluded = sections.lastOrNull()?.excluded == true || caption == "样例" ||
                    isOptional(caption) || optionalTag.containsMatchIn(caption)
                val delivery = !excluded && deliveryHeading.containsMatchIn(caption)
                val archive = if (delivery && zipWord.containsMatchIn(caption)) {
                    Archive(location, names(caption).firstOrNull(::isZip)).also(archives::add)
                } else null
                sections += Section(level, delivery, excluded, archive)
                continue
            }
            if (sections.lastOrNull()?.excluded == true) continue

            val archive = sections.asReversed().firstNotNullOfOrNull(Section::archive)
            val delivery = sections.lastOrNull(Section::delivery)
            val cells = tableCells(line)
            if (cells.isNotEmpty()) {
                val current = table
                if (current != null) {
                    if (index != current.separator && current.column < cells.size &&
                        cells.none(::isOptional)) {
                        writtenPath(cells[current.column])?.let { add(it, location, archive,
                            cells.filterIndexed { column, _ -> column != current.column }.joinToString("；")) }
                    }
                } else {
                    val columns = if (delivery != null) fileColumns else explicitFileColumns
                    val column = cells.indexOfFirst { it.lowercase() in columns }
                    if (column >= 0 && tableCells(lines.getOrElse(index + 1) { "" }).let { next ->
                            next.size == cells.size && next.all(tableSeparator::matches)
                        }) table = Table(column, index + 1)
                }
                continue
            }
            table = null
            if (line.startsWith("    ") || line.startsWith('\t')) continue
            if (archive != null && names(trimmed).none(::isWorkbook) && filterRequired(trimmed, archiveFilters)) {
                archive.filterable = true
            }

            val item = listItem.matchEntire(line)?.groupValues?.get(1)
            if (item != null && delivery != null && !isOptional(item)) {
                val name = item.substringBefore(" — ").substringBefore(" - ").substringBefore('：').substringBefore(": ")
                val path = writtenPath(name)
                if (path != null) {
                    add(path, location, archive, item.removePrefix(name))
                    continue
                }
            }
            val declared = explicitOutputs(item ?: line, location)
            result += declared
            if (delivery != null && archive == null && declared.singleOrNull()?.kind == Kind.ZIP) {
                delivery.archive = Archive(location, declared.single().path).also(archives::add)
            }
        }
        for (archive in archives) {
            if (archive.path != null || archive.entries.isNotEmpty()) {
                val entries = archive.entries.distinctBy(Entry::path).map {
                    if (archive.filterable && it.type == MemberType.XLSX) it.copy(filterable = true) else it
                }
                result += output(archive.path, entries, archive.location)
            }
        }
        return result
    }

    private fun explicitOutputs(line: String, location: Location): List<Requirement> {
        val result = mutableListOf<Requirement>()
        val parts = line.split(sentences).filterNot { conditional.containsMatchIn(it.trim()) }.flatMap { it.split(clauses) }
        for (raw in parts) {
            val clause = raw.trim()
            if (isOptional(clause)) continue
            val includeOnly = includes.find(clause)?.takeIf { it.range.first == 0 }
            if (includeOnly != null && result.lastOrNull()?.kind == Kind.ZIP) {
                val archive = result.removeAt(result.lastIndex)
                result += archive.copy(entries = (archive.entries + members(clause.substring(includeOnly.range.last + 1), location))
                    .distinctBy(Entry::path))
                continue
            }
            val command = actions.find(clause) ?: continue
            val tail = clause.substring(command.range.last + 1).trim().let { text ->
                reference.find(text)?.let { text.substring(0, it.range.first) } ?: text
            }
            val inclusion = includes.find(tail)
            val target = inclusion?.let { tail.substring(0, it.range.first) } ?: tail
            val paths = names(target).filterNot { it.endsWith('/') }
            val entries = inclusion?.let { members(tail.substring(it.range.last + 1), location) }.orEmpty()
            for (path in paths) {
                result += output(path, if (isZip(path)) entries else emptyList(), location, tail)
            }
            if (paths.none(::isZip) && zipObject.containsMatchIn(target)) result += output(null, entries, location)
        }
        val workbook = result.singleOrNull()?.takeIf { isWorkbook(it.path) }
        if (workbook != null) {
            val detail = line.substringAfter(checkNotNull(workbook.path), "").trimStart('，', ',', '：', ':', ' ', '\u0060', '”', '"', '(', '（')
            val grouped = explicitSheets(detail)
            if (grouped.isNotEmpty()) result[0] = workbook.copy(
                sheets = OriginalDeliveryContract.mergeSheets(workbook.sheets + grouped))
        }
        return result
    }

    private fun members(text: String, location: Location): List<Entry> = names(text).map { namedEntry(it, location, text) }

    private fun names(text: String): List<String> = fileName.findAll(text).mapNotNull { match ->
        val before = text.substring(0, match.range.first)
        val after = text.substring(match.range.last + 1).trimStart()
        if (inputSuffix.containsMatchIn(after) || optionalPrefix.containsMatchIn(before) || optionalTag.find(after)?.range?.first == 0 ||
            optionalTag.findAll(before).lastOrNull()?.range?.last == before.trimEnd().lastIndex) null
        else match.groupValues.drop(1).firstOrNull(String::isNotEmpty)?.let(::writtenPath)
    }.distinct().toList()

    private fun writtenPath(text: String): String? {
        if (isOptional(text) || optionalTag.containsMatchIn(text)) return null
        val clean = text.trim().trim('*', '\u0060', '"', '“', '”').trim().replace('\\', '/')
        if (isOptional(clean) || !pathSuffix.containsMatchIn(clean) || !pathCharacters.matches(clean)) return null
        return runCatching { OriginalDeliveryContract.entry(clean).path }.getOrNull()
    }

    private fun isOptional(text: String): Boolean =
        optional.containsMatchIn(text.trim().trimStart('*', '\u0060')) || text in setOf("否", "未知", "No", "no")
    private fun tableCells(line: String): List<String> =
        line.trim().takeIf { it.startsWith('|') }?.trim('|')?.split('|')?.map(String::trim).orEmpty()
    private fun isZip(path: String): Boolean = path.endsWith(".zip", ignoreCase = true)
    private fun isWorkbook(path: String?) = path?.endsWith(".xlsx", ignoreCase = true) == true
    private fun filterRequired(text: String, rule: Regex = workbookFilter) = text.split(sentences).any { value ->
        val detail = value.trim().trimStart('-', '*', '+').trim()
        !isOptional(detail) && !optionalTag.containsMatchIn(detail) &&
            rule.containsMatchIn(detail) && !uncertainFilter.containsMatchIn(detail)
    }

    private fun namedEntry(path: String, location: Location, detail: String) =
        OriginalDeliveryContract.entry(path, location = location, filterable = isWorkbook(path) && filterRequired(detail),
            sheets = if (isWorkbook(path)) explicitSheets(detail) else emptyList(),
            headers = if (isWorkbook(path)) listAfter(headers, detail) else emptyList())

    private fun listAfter(marker: Regex, detail: String) = marker.find(detail)?.groupValues?.get(1)?.split('、', ',', '，')
        ?.map { it.trim().trim('*', '\u0060', '"', '“', '”').trim() }
        ?.filter { it.isNotEmpty() && !isOptional(it) && !optionalTag.containsMatchIn(it) }?.distinct()
        .orEmpty()

    private val separateSheets = Regex("""(?:分别|各自|各)(?:建成|建立|设置|制作|作为|成|建|设|列为|做成)(?:为)?(?:一个|一张|独立的?|单独的?)?(?:工作表|表)(?![格头述示])""")
    private val optionalGrouping = Regex("""可选|例如|比如|示例|不必|无需|不要|待定|不要求|可以|建议|视情况|是否""")

    private fun explicitSheets(detail: String): List<OriginalDeliveryContract.Sheet> {
        val names = listAfter(sheetNames, detail).map(OriginalDeliveryContract::namedSheet).toMutableList()
        for (sentence in detail.split(sentences)) {
            val marker = separateSheets.find(sentence) ?: continue
            val before = sentence.substring(0, marker.range.first)
            if (isOptional(sentence) || optionalTag.containsMatchIn(sentence) || optionalGrouping.containsMatchIn(before)) continue
            val group = before.substringAfterLast('：').substringAfterLast(':').trim().trimStart('(', '（').trimEnd('，', ',')
                .removePrefix("要求").removePrefix("请").trim().removePrefix("将").removePrefix("把").removePrefix("按").trim()
                .removeSuffix("应").removeSuffix("须").removeSuffix("需").removeSuffix("等").trim()
            val separator = if (group.any { it in "、，," }) Regex("""[、，,]|\s+(?:和|与|及|and)\s+""", RegexOption.IGNORE_CASE)
                else Regex("""以及|和|与|及|\s+and\s+""", RegexOption.IGNORE_CASE)
            val categories = group.split(separator).map { it.trim().trim('*','\u0060','"','“','”').trim() }
            if (categories.size >= 2 && categories.all { it.length in 1..31 && !isOptional(it) && !optionalTag.containsMatchIn(it) &&
                    it.none { c -> c.isISOControl() || c in "[]*/\\?:" } }) {
                names += categories.map { OriginalDeliveryContract.namedSheet(it).copy(category = true) }
            }
        }
        return OriginalDeliveryContract.mergeSheets(names)
    }

    private fun output(path: String?, entries: List<Entry>, location: Location, detail: String = ""): Requirement =
        OriginalDeliveryContract.requirement(if (path == null || isZip(path)) Kind.ZIP else Kind.FILE, path, entries, location,
            filterable = isWorkbook(path) && filterRequired(detail),
            sheets = if (isWorkbook(path)) explicitSheets(detail.substringAfter(path!!,detail)) else emptyList(),
            headers = if (isWorkbook(path)) listAfter(headers, detail) else emptyList())
}
