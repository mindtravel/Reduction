package com.mindtravel.reduction.plugin.harness.legacy.node

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.ArtifactVerifier
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArtifactVerifierTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun zip(parts: Map<String,ByteArray>) = ByteArrayOutputStream().use { out ->
        ZipOutputStream(out).use { zip ->
            parts.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        out.toByteArray()
    }

    private fun workbook(filter: Boolean = true, field: String = "Name", names: List<String> = listOf("Providers")): ByteArray {
        val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val pkg = "http://schemas.openxmlformats.org/package/2006/"
        val filterXml = if (filter) """<autoFilter ref="A1:A2"/>""" else ""
        val overrides = names.indices.joinToString("") { """<Override PartName="/xl/worksheets/s$it.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" }
        val sheets = names.mapIndexed { i, name -> """<sheet name="$name" sheetId="${i+1}" r:id="s$i"/>""" }.joinToString("")
        val links = names.indices.joinToString("") { """<Relationship Id="s$it" Type="$rel/worksheet" Target="worksheets/s$it.xml"/>""" }
        val parts = mutableMapOf(
            "[Content_Types].xml" to """<Types xmlns="${pkg}content-types"><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>$overrides</Types>""",
            "_rels/.rels" to """<Relationships xmlns="${pkg}relationships"><Relationship Id="r1" Type="$rel/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<workbook xmlns="$ns" xmlns:r="$rel"><sheets>$sheets</sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="${pkg}relationships">$links</Relationships>"""
        )
        for (i in names.indices) parts["xl/worksheets/s$i.xml"] =
            """<worksheet xmlns="$ns"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>$field</t></is></c></row><row r="2"><c r="A2"><v>7</v></c></row></sheetData>$filterXml</worksheet>"""
        return zip(parts.mapValues { it.value.toByteArray() })
    }

    private fun book(name: String) = JSONObject().put("path",name).put("type","xlsx").put("sheets",
        JSONArray().put(JSONObject().put("name","Providers").put("headers",JSONArray().put("Name")).put("filterable",true)))

    private val rule get() = JSONObject().put("kind","zip").put("entries",JSONArray()
        .put(book("comparison.xlsx")).put(book("coverage.xlsx")).put(book("offers.xlsx"))
        .put(JSONObject().put("type","directory").put("path","evidence/"))
        .put(JSONObject().put("type","file").put("path","README.md")))

    @Test fun validatesNamedWorkbooksAndRealArchiveContents() {
        val xlsx = workbook()
        val bytes = zip(mapOf("comparison.xlsx" to xlsx,"coverage.xlsx" to xlsx,"offers.xlsx" to xlsx,
            "evidence/sample.csv" to "id\n7".toByteArray(),"README.md" to "summary".toByteArray()))
        val file = temporary.newFile().apply { writeBytes(bytes) }
        val result = ArtifactVerifier.verify(file,"report.zip",rule)
        assertEquals(emptyList<String>(),result.missing)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },result.revision)
        assertEquals(bytes.size.toLong(),result.size)
        assertEquals(setOf("comparison.xlsx","coverage.xlsx","offers.xlsx","README.md"),result.memberRevisions.keys)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(xlsx).joinToString("") { "%02x".format(it) },
            result.memberRevisions["offers.xlsx"])
    }

    @Test fun identifiesEveryMissingOrUnusableRequirement() {
        val file = temporary.newFile()
        file.writeBytes(zip(mapOf("comparison.xlsx" to workbook(false),"coverage.xlsx" to workbook(field="Unrelated"),
            "offers.xlsx" to "a report about a workbook".toByteArray(),"evidence/" to byteArrayOf())))
        val missing = ArtifactVerifier.verify(file,"report.zip",rule).missing
        assertTrue(missing.toString(),missing.any { "comparison.xlsx" in it && "筛选" in it })
        assertTrue(missing.toString(),missing.any { "coverage.xlsx" in it && "Name" in it })
        assertTrue(missing.toString(),missing.any { "offers.xlsx" in it })
        assertTrue(missing.toString(),missing.any { "evidence/" in it })
        assertTrue(missing.toString(),missing.any { "README.md" in it })
    }

    @Test fun standaloneWorkbookReadsSheetsAndRequiresOnlyExplicitFilters() {
        val file = temporary.newFile().apply { writeBytes(workbook(false)) }
        val rule = JSONObject().put("kind","file")
        assertTrue(ArtifactVerifier.verify(file,"table.xlsx",rule).missing.isEmpty())
        rule.put("sheets", JSONArray().put(JSONObject().put("name","Absent")))
        assertTrue(ArtifactVerifier.verify(file,"table.xlsx",rule).missing.single().contains("Absent"))
        rule.put("sheets", JSONArray().put(JSONObject().put("name","Pro viders")))
        assertTrue(ArtifactVerifier.verify(file,"table.xlsx",rule).missing.single().contains("Pro viders"))
    }

    @Test fun aFilterableWorkbookStillNeedsEveryExplicitCategorySheet() {
        val brief = """## ZIP 交付结构
            |交付一个 ZIP 文件。
            || 文件 | 内容 |
            || --- | --- |
            || 03_市场覆盖矩阵.xlsx | CEX、订单簿 DEX、AMM DEX、链上指标分别成表。 |
            |- ZIP 内表格可筛选。
        """.trimMargin()
        val contract = OriginalDeliveryContract.extract("",listOf(OriginalDeliveryContract.Source("brief",brief)),
            JSONObject().put("version",1).put("requirements",JSONArray()))
        val required = contract.requirements.single().toJson()
        val archive = temporary.newFile()
        val names = listOf("cex","订单簿DEX","ＡＭＭ及其他　ｄｅｘ","链上指标")
        fun checkSheets(actual: List<String>): List<String> {
            archive.writeBytes(zip(mapOf("03_市场覆盖矩阵.xlsx" to workbook(names=actual))))
            return ArtifactVerifier.verify(archive,"research.zip",required).missing
        }
        assertTrue(checkSheets(names).isEmpty())
        val missing = checkSheets(names - "订单簿DEX")
        assertEquals(1,missing.size)
        assertTrue(missing.single().contains("缺少工作表 订单簿 DEX"))
    }
}
