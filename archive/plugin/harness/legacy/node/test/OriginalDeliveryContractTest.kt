package com.mindtravel.reduction.plugin.harness.legacy.node

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Kind
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.MemberType
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.OriginalDeliveryContract.Source
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OriginalDeliveryContractTest {
    @Test fun originalArchiveTableRetainsTheEightEntriesAndTheirWorkbookChecks() {
        val brief = """
            # 加密货币数据供应商调研
            ## 06 ZIP 交付结构与验收标准
            交付一个 ZIP 文件，内容应可离线阅读、复核及二次使用。

            | 文件/目录 | 内容要求 |
            | --- | --- |
            | 01_综合调研报告.md | 结论先行。 |
            | 02_供应商及套餐对比.xlsx | 供应商主表、组合成本及证据索引。 |
            | 03_市场覆盖矩阵.xlsx | CEX、订单簿 DEX、AMM DEX、链上指标分别成表。 |
            | 04_闲鱼在售商品.xlsx | 逐商品记录。 |
            | 05_样例与接入/ | 请求和原始响应。 |
            | 06_证据材料/ | 证据索引。 |
            | 07_采购推荐.md | 预算和来源。 |
            | README.md | 文件清单。 |

            ### 验收清单
            - ZIP 内文件完整、表格可筛选、相互引用一致。
        """.trimIndent()
        val contract = OriginalDeliveryContract.extract("按附件调研，成果归入量化调研。", listOf(Source("crypto_data_platform.md", brief)))
        val archive = contract.requirements.single()
        assertEquals("artifact-1", archive.id)
        assertEquals(Kind.ZIP, archive.kind)
        assertNull(archive.path)
        assertEquals(
            listOf("01_综合调研报告.md", "02_供应商及套餐对比.xlsx", "03_市场覆盖矩阵.xlsx", "04_闲鱼在售商品.xlsx",
                "05_样例与接入/", "06_证据材料/", "07_采购推荐.md", "README.md"),
            archive.entries.map { it.path }
        )
        assertEquals(
            listOf(MemberType.FILE, MemberType.XLSX, MemberType.XLSX, MemberType.XLSX, MemberType.DIRECTORY,
                MemberType.DIRECTORY, MemberType.FILE, MemberType.FILE),
            archive.entries.map { it.type }
        )
        assertEquals(3, archive.entries.count { it.filterable })
        assertEquals(listOf("CEX", "订单簿 DEX", "AMM DEX", "链上指标"),archive.entries[2].sheets.map { it.name })
        assertTrue(archive.entries.filterIndexed { index, _ -> index != 2 }.all { it.sheets.isEmpty() })
        assertEquals("crypto_data_platform.md", archive.entries[1].location?.source)
        assertEquals(8, archive.entries[1].location?.line)
        assertEquals(contract.requirements, OriginalDeliveryContract.fromJson(contract.toJson()).requirements)
    }

    @Test fun structuredDeclarationsSupplementTheOriginalAndFreezeExactSheetsAndHeaders() {
        val authored = JSONObject("""
            {"version":1,"requirements":[
              {"id":"reports","kind":"zip","path":"delivery.zip","entries":[
                {"path":"proof/","type":"directory"},
                {"path":"vendors.xlsx","type":"xlsx","filterable":true,"headers":["供应商"],
                  "sheets":[{"name":"覆盖","headers":["交易所","粒度"],"filterable":true}]}
              ]},
              {"id":"overview","kind":"file","path":"overview.md"}
            ]}
        """.trimIndent())
        val contract = OriginalDeliveryContract.extract("请交付 delivery.zip，包含 README.md", listOf(Source("brief.md", "交付 original.csv")), authored)
        val originalCsv = contract.requirements.single { it.path == "original.csv" }
        val plan = listOf(slot("zip", "delivery.zip", "reports"), slot("file", "overview.md", "overview"),
            slot("file","original.csv",originalCsv.id))
        contract.requirePlanCoverage(plan)
        val inherited = requireNotNull(contract.plannedRequirement(plan[0]))
        assertTrue(inherited.entries.any { it.path == "README.md" })
        val workbook = inherited.entries.single { it.type == MemberType.XLSX }
        assertTrue(workbook.filterable)
        assertEquals(listOf("供应商"), workbook.headers)
        val sheet = workbook.sheets.single()
        assertEquals("覆盖", sheet.name)
        assertEquals(listOf("交易所", "粒度"), sheet.headers)
        assertTrue(sheet.filterable)
        assertEquals(contract.requirements, OriginalDeliveryContract.fromJson(contract.toJson()).requirements)
    }

    @Test fun emptyStructuredDeclarationsCannotEraseOriginalMembersOrConditions() {
        val source = Source("instructions.md", """## ZIP 交付结构
            |交付 bundle.zip。
            || 文件/目录 | 内容 |
            || --- | --- |
            || summary.xlsx | 国内、海外分别成表。工作簿可筛选。 |
            || README.md | 使用说明。 |
        """.trimMargin())
        val empty = JSONObject().put("version",1).put("requirements",JSONArray())
        val original = OriginalDeliveryContract.extract("",listOf(source))
        assertEquals(original.requirements,OriginalDeliveryContract.extract("",listOf(source),empty).requirements)
        val narrowed = JSONObject("""{"version":1,"requirements":[{"id":"artifact-1","kind":"zip","path":"bundle.zip","entries":["README.md"]}]}""")
        val kept = OriginalDeliveryContract.extract("",listOf(source),narrowed).requirements.single()
        val workbook = kept.entries.single { it.path == "summary.xlsx" }
        assertTrue(workbook.filterable)
        assertEquals(listOf("国内","海外"),workbook.sheets.map { it.name })
        val item = narrowed.getJSONArray("requirements").getJSONObject(0)
        item.put("entries",JSONArray().put(JSONObject().put("path","summary.xlsx").put("filterable",false)))
        assertThrows(IllegalArgumentException::class.java) { OriginalDeliveryContract.extract("",listOf(source),narrowed) }
        item.put("entries",JSONArray()).put("path","renamed.zip")
        assertThrows(IllegalArgumentException::class.java) { OriginalDeliveryContract.extract("",listOf(source),narrowed) }
        // A sealed snapshot is decoded exactly, without interpreting the source again.
        assertTrue(OriginalDeliveryContract.fromJson(empty).requirements.isEmpty())
    }

    @Test fun optionalGroupingAndOrdinaryColumnListsDoNotImplyWorksheets() {
        val brief = """## 交付文件
            || 文件 | 内容 |
            || --- | --- |
            || data.xlsx | 库存、成本、地区和说明。可选：A、B 分别成表。 |
        """.trimMargin()
        assertTrue(OriginalDeliveryContract.extract("",listOf(Source("brief",brief))).requirements.single().sheets.isEmpty())
        val inline = OriginalDeliveryContract.extract("请交付 inventory.xlsx，采购、销售分别建工作表。", emptyList())
        assertEquals(listOf("采购","销售"),inline.requirements.single().sheets.map { it.name })
    }

    @Test fun plainRequestsRequireNamedFilesAndAllowNamingAnUnnamedZip() {
        val goal = "先研究附件。请交付一个 ZIP，包含 README.md 和 report.xlsx；另请输出 summary.md，参考 input.csv。"
        val contract = OriginalDeliveryContract.extract(goal, emptyList())
        val required = contract.requirements
        assertEquals(listOf(Kind.ZIP, Kind.FILE), required.map { it.kind })
        assertEquals(listOf("README.md", "report.xlsx"), required[0].entries.map { it.path })
        assertEquals("summary.md", required[1].path)
        val declared = listOf(slot("zip", "results.zip", required[0].id), slot("file", "summary.md", required[1].id))
        contract.requirePlanCoverage(declared)
        assertEquals("results.zip", contract.plannedRequirement(declared[0])!!.path)
        assertEquals(required[0].entries, contract.plannedRequirement(declared[0])!!.entries)
    }

    @Test fun optionalExamplesAndInputReferencesDoNotCreateRequirements() {
        val input = """
            ## 参考文件
            | 文件/目录 | 用途 |
            | --- | --- |
            | input.csv | 已有资料 |

            ## 交付物
            - required.md
            - optional.xlsx（可选）
            - candidate.zip（待定）

            ### 示例
            | 文件/目录 | 内容 |
            | --- | --- |
            | example.xlsx | 样例 |

            ## 输出后续（可选）
            交付 suggested.zip。
        """.trimIndent()
        val goal = "读取 source.xlsx；无需交付 debug.zip。若有权限，交付 extra.xlsx。请说明结论。"
        val contract = OriginalDeliveryContract.extract(goal, listOf(Source("brief.md", input)))
        assertEquals(listOf("required.md"), contract.requirements.map { it.path })
        val pureText = OriginalDeliveryContract.extract("请提交 input.csv 的评估意见，比较它和 history.xlsx。", emptyList())
        assertTrue(pureText.requirements.isEmpty())
        pureText.requirePlanCoverage(listOf(slot("text", "调查结论"), slot("file", "optional.md")))
    }

    @Test fun optionalInlineFileDoesNotSuppressAnExplicitlyRequiredFile() {
        val contract = OriginalDeliveryContract.extract("交付 report.md 和 debug.log（可选）。", emptyList())
        assertEquals(listOf("report.md"), contract.requirements.map { it.path })
    }

    @Test fun explicitlyNamedWorkbookFieldsAreCapturedFromTheDeliveryTable() {
        val brief = """
            ## 交付文件
            | 文件 | 内容 |
            | --- | --- |
            | analysis.xlsx | 工作表名：覆盖、成本。表头字段：交易所、粒度。表格可筛选。 |
        """.trimIndent()
        val output = OriginalDeliveryContract.extract("", listOf(Source("brief.md", brief))).requirements.single()
        assertEquals(MemberType.XLSX, output.type)
        assertEquals(listOf("覆盖", "成本"), output.sheets.map { it.name })
        assertEquals(listOf("交易所", "粒度"), output.headers)
        assertTrue(output.filterable)
    }

    @Test fun namedArchiveCanIntroduceItsManifestWithoutZipInTheHeading() {
        val brief = """
            ## 交付清单
            交付 reports.zip。
            | 文件/目录 | 内容 |
            | --- | --- |
            | first.xlsx | 工作簿应可筛选。 |
            | second.xlsx | 工作表名：待定。无需可筛选。 |
        """.trimIndent()
        val archive = OriginalDeliveryContract.extract("", listOf(Source("brief.md", brief))).requirements.single()
        assertEquals("reports.zip", archive.path)
        assertEquals(listOf("first.xlsx", "second.xlsx"), archive.entries.map { it.path })
        assertEquals(listOf(true, false), archive.entries.map { it.filterable })
        assertTrue(archive.entries[1].sheets.isEmpty())
    }

    @Test fun missingChangedOrDowngradedPlanCannotReplaceTheFrozenOutput() {
        val contract = OriginalDeliveryContract.extract("交付 delivery.zip；请输出 report.xlsx。", emptyList())
        val (zip, workbook) = contract.requirements
        val correctZip = slot("zip", "delivery.zip", zip.id)
        val correctWorkbook = slot("file", "report.xlsx", workbook.id)
        contract.requirePlanCoverage(listOf(correctZip, correctWorkbook, slot("file", "extra.md")))

        for (alternate in listOf(
            slot("card", "delivery.zip", zip.id),
            slot("text", "delivery.zip", zip.id),
            slot("file", "delivery.zip", zip.id),
            slot("zip", "renamed.zip", zip.id),
            slot("zip", "delivery.zip"),
            slot("zip", "delivery.zip", "unknown"),
            slot("zip", "delivery.zip", zip.id).put("entries", JSONArray()),
            slot("zip", "delivery.zip", zip.id).put("filterable", false)
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                contract.requirePlanCoverage(listOf(alternate, correctWorkbook))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            contract.requirePlanCoverage(listOf(correctZip, correctZip, correctWorkbook))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OriginalDeliveryContract.archiveEntries(JSONArray(listOf("../invalid.xlsx")))
        }
    }

    private fun slot(kind: String, subject: String, requirementId: String? = null): JSONObject =
        JSONObject().put("kind", kind).put("subject", subject).apply { requirementId?.let { put("requirementId", it) } }
}
