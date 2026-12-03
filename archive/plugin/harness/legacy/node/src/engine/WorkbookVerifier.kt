package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import org.json.JSONObject
import org.w3c.dom.Element
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

/** Reads only OPC relationships and spreadsheet parts; workbook formulas are never evaluated. */
internal object WorkbookVerifier {
    private const val spreadsheet = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val strictSpreadsheet = "http://purl.oclc.org/ooxml/spreadsheetml/main"
    private val cellAddress = Regex("([A-Z]+)([1-9][0-9]*)")
    private val xmlFactory get() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isExpandEntityReferences = false
    }

    private fun xml(archive: ArtifactArchive, path: String, expected: String): Element {
        val item = requireNotNull(archive.files[path]) { "缺少工作簿部件 $path" }
        require(item.size in 1..(16L * 1024 * 1024)) { "工作簿部件为空或过大：$path" }
        val root = try {
            archive.read(item) { xmlFactory.newDocumentBuilder().parse(it).documentElement }
        } catch (_: org.xml.sax.SAXException) {
            throw IllegalArgumentException("工作簿 XML 无效：$path")
        }
        require(root.localName == expected) { "工作簿部件类型无效：$path" }
        when (expected) {
            "Types" -> require(root.namespaceURI == "http://schemas.openxmlformats.org/package/2006/content-types") { "内容类型声明无效" }
            "Relationships" -> require(root.namespaceURI == "http://schemas.openxmlformats.org/package/2006/relationships") { "工作簿关系声明无效" }
            else -> require(root.namespaceURI in setOf(spreadsheet, strictSpreadsheet)) { "电子表格 XML 命名空间无效：$path" }
        }
        return root
    }

    private fun Element.elements(name: String): List<Element> {
        val nodes = getElementsByTagNameNS(namespaceURI, name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.relationshipId(): String {
        val id = (0 until attributes.length).map(attributes::item).singleOrNull {
            it.localName == "id" && it.namespaceURI?.endsWith("/relationships") == true
        }?.nodeValue
        return requireNotNull(id?.takeIf { it.isNotBlank() }) { "缺少工作簿关系 ID" }
    }

    private data class Relation(val type: String, val path: String)

    private fun relationships(archive: ArtifactArchive, part: String): Map<String, Relation> {
        val parent = part.substringBeforeLast('/', "")
        val relPath = listOf(parent, "_rels", part.substringAfterLast('/') + ".rels").filter(String::isNotEmpty).joinToString("/")
        val result = mutableMapOf<String, Relation>()
        for (rel in xml(archive, relPath, "Relationships").elements("Relationship")) {
            if (rel.getAttribute("TargetMode") == "External") continue
            val target = rel.getAttribute("Target")
            val uri = try { URI(target) } catch (_: java.net.URISyntaxException) { throw IllegalArgumentException("工作簿关系路径无效") }
            require(!uri.isAbsolute && uri.authority == null && uri.query == null && uri.fragment == null &&
                uri.path.isNotEmpty() && '\\' !in uri.path) { "工作簿内部关系路径无效" }
            val parts = mutableListOf<String>()
            if (!uri.path.startsWith('/') && parent.isNotEmpty()) parts += parent.split('/')
            for (segment in uri.path.split('/')) when (segment) {
                ".", "" -> Unit
                ".." -> { require(parts.isNotEmpty()) { "工作簿关系越界" }; parts.removeAt(parts.lastIndex) }
                else -> parts += segment
            }
            val id = rel.getAttribute("Id")
            require(id.isNotBlank() && result.put(id, Relation(rel.getAttribute("Type").substringAfterLast('/'), parts.joinToString("/"))) == null) {
                "工作簿关系 ID 缺失或重复"
            }
        }
        return result
    }

    private data class Cell(val column: Int, val row: Int)
    private fun cell(address: String): Cell {
        val parts = requireNotNull(cellAddress.matchEntire(address.replace("$", ""))) { "工作表单元格地址无效" }
        require(parts.groupValues[1].length <= 3) { "工作表列号无效" }
        val col = parts.groupValues[1].fold(0) { n, c -> n * 26 + (c - 'A') + 1 }
        val row = parts.groupValues[2].toIntOrNull()
        require(col <= 16384 && row != null && row in 1..1048576) { "工作表单元格地址越界" }
        return Cell(col, row)
    }

    private class Sheet(val name: String, val values: Map<Cell,String>, val filters: List<Pair<Cell,Cell>>) {
        fun meets(headers: Set<String>, filtered: Boolean): Boolean {
            if (!filtered) return headers.isEmpty() || values.entries.groupBy { it.key.row }.values.any { cells ->
                cells.map { it.value }.toSet().containsAll(headers)
            }
            return filters.any { (start, end) ->
                val head = values.filterKeys { it.row == start.row && it.column in start.column..end.column }.values
                head.isNotEmpty() && head.containsAll(headers) &&
                    values.keys.any { it.row > start.row && it.row <= end.row && it.column in start.column..end.column }
            }
        }
    }

    private fun sheet(archive: ArtifactArchive, part: String, name: String, strings: List<String>): Sheet {
        val root = xml(archive, part, "worksheet")
        val values = mutableMapOf<Cell,String>()
        var nextRow = 1
        for (row in root.elements("row")) {
            val rowIndex = row.getAttribute("r").ifEmpty { nextRow.toString() }.toIntOrNull()
            require(rowIndex != null && rowIndex in nextRow..1048576) { "工作表行号无效：$name" }
            nextRow = rowIndex + 1
            var nextColumn = 1
            for (c in row.elements("c")) {
                val address = c.getAttribute("r").takeIf { it.isNotEmpty() }?.let(::cell) ?: Cell(nextColumn,rowIndex)
                require(address.row == rowIndex && address.column in nextColumn..16384) { "工作表单元格顺序无效：$name" }
                nextColumn = address.column + 1
                val value = c.elements("v").firstOrNull()?.textContent.orEmpty()
                val text = when (c.getAttribute("t")) {
                    "s" -> requireNotNull(value.toIntOrNull()?.let { strings.getOrNull(it) }) { "共享文本索引无效：$name" }
                    "inlineStr" -> c.elements("t").joinToString("") { it.textContent }
                    else -> value.ifEmpty { c.elements("f").firstOrNull()?.textContent.orEmpty() }
                }.trim()
                if (text.isNotEmpty()) values[address] = text
            }
        }
        val filters = root.elements("autoFilter").toMutableList()
        val tables = root.elements("tablePart")
        if (tables.isNotEmpty()) {
            val relations = relationships(archive, part)
            for (table in tables) {
                val link = requireNotNull(relations[table.relationshipId()]?.takeIf { it.type == "table" }) { "表格关系无效：$name" }
                filters += xml(archive, link.path, "table").elements("autoFilter")
            }
        }
        val ranges = filters.map {
            val address = it.getAttribute("ref").split(':')
            require(address.size in 1..2) { "筛选范围无效：$name" }
            cell(address.first()) to cell(address.last())
        }
        return Sheet(name, values, ranges)
    }

    fun verify(archive: ArtifactArchive, rule: JSONObject): List<String> {
        val types = xml(archive, "[Content_Types].xml", "Types")
        val overrides = types.elements("Override").associate { it.getAttribute("PartName") to it.getAttribute("ContentType") }
        val defaults = types.elements("Default").associate { it.getAttribute("Extension") to it.getAttribute("ContentType") }
        fun contentType(path: String) = overrides["/$path"] ?: defaults[path.substringAfterLast('.')]
        val workbook = relationships(archive, "").values.singleOrNull { it.type == "officeDocument" }?.path
        require(workbook != null && contentType(workbook)?.endsWith("spreadsheetml.sheet.main+xml") == true) { "不是有效的 XLSX 工作簿" }
        val book = xml(archive, workbook, "workbook")
        val rel = relationships(archive, workbook)
        val strings = rel.values.singleOrNull { it.type == "sharedStrings" }?.let { part ->
            xml(archive,part.path,"sst").elements("si").map { it.elements("t").joinToString("") { t -> t.textContent } }
        }.orEmpty()
        val sheets = mutableMapOf<String, Sheet>()
        val sheetIds = hashSetOf<String>()
        val partPaths = hashSetOf<String>()
        val sheetNames = hashSetOf<String>()
        var visible = false
        for (entry in book.elements("sheet")) {
            val name = entry.getAttribute("name")
            val part = requireNotNull(rel[entry.relationshipId()]) { "工作表关系缺失：$name" }
            require(name.isNotBlank() && sheetNames.add(name.lowercase()) && partPaths.add(part.path) &&
                entry.getAttribute("sheetId").let { it.toLongOrNull() in 1L..4294967295L && sheetIds.add(it) }) { "工作表名称或标识无效：$name" }
            if (entry.getAttribute("state") !in setOf("hidden", "veryHidden")) visible = true
            require(contentType(part.path)?.endsWith("spreadsheetml.${part.type}+xml") == true) { "工作表内容类型无效：$name" }
            if (part.type == "chartsheet") { xml(archive, part.path, "chartsheet"); continue }
            require(part.type == "worksheet") { "工作表类型无效：$name" }
            sheets[name] = sheet(archive, part.path, name, strings)
        }
        require(visible && sheets.values.any { it.values.isNotEmpty() }) { "工作簿缺少可见工作表或数据" }
        val issues = mutableListOf<String>()
        val claimed = mutableSetOf<String>()
        fun check(criteria: JSONObject, name: String?) {
            val candidates = if (name == null) sheets.values else sheets[name]?.let(::listOf) ?:
                if (criteria.optBoolean("category")) sheets.values.filter {
                    OriginalDeliveryContract.categoryKey(it.name) == OriginalDeliveryContract.categoryKey(name)
                } else emptyList()
            if (candidates.isEmpty()) { issues += "缺少工作表 $name"; return }
            if (name != null && candidates.size != 1) { issues += "工作表 $name 对应多个名称，无法唯一核验"; return }
            if (name != null && !claimed.add(candidates.single().name)) { issues += "多项要求只对应同一张工作表：$name"; return }
            if (name != null && candidates.single().values.isEmpty()) { issues += "工作表 $name 为空"; return }
            val required = criteria.optJSONArray("headers")
            val headers = if (required == null) emptySet() else (0 until required.length()).map(required::getString).toSet()
            val label = if (name == null) "工作簿" else "工作表 $name"
            val filter = criteria.optBoolean("filterable")
            if (headers.isNotEmpty() && candidates.none { it.meets(headers, false) }) {
                val missing = headers - candidates.flatMap { it.values.values }.toSet()
                issues += "$label 缺少同一行的表头：" + missing.ifEmpty { headers }.joinToString("、")
            }
            if (filter && candidates.none { it.meets(headers, true) }) issues += "$label 缺少覆盖表头和数据的筛选范围"
        }
        check(rule, null)
        val expected = rule.optJSONArray("sheets")
        if (expected != null) for (i in 0 until expected.length()) {
            val criteria = expected.getJSONObject(i)
            check(criteria, criteria.getString("name"))
        }
        return issues
    }
}
