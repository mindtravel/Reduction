package com.mindtravel.reduction.checks.deliverybenchmarks

import org.json.JSONObject
import java.io.File

/** One case's evidence directory: what was sent, what happened, what came back, and the verdict. */
internal class BenchmarkRunDirectory(runsRoot: File, runId: String, val caseId: String) {
    val dir = File(File(runsRoot, runId), caseId).apply { mkdirs() }
    private val traceFile = File(dir, "trace.jsonl")

    fun request(value: JSONObject) = File(dir, "request.json").writeText(value.toString(2) + "\n")

    @Synchronized
    fun trace(value: JSONObject) {
        traceFile.appendText(value.toString() + "\n")
    }

    fun deliveryFile(name: String, text: String) {
        File(dir, "delivery").apply { mkdirs() }
        File(File(dir, "delivery"), name).writeText(text.ifBlank { "(empty)\n" })
    }

    fun verdict(markdown: String) = File(dir, "verdict.md").writeText(markdown)

    /** Workspace files that actually changed during the run, so the report itself is kept. */
    fun copyWorkspace(root: File, sinceMillis: Long) {
        if (!root.isDirectory) return
        val target = File(dir, "delivery/workspace").apply { mkdirs() }
        root.walkTopDown()
            .onEnter { it.name != ".git" }
            .filter { it.isFile && it.lastModified() >= sinceMillis && it.length() <= 8L * 1024 * 1024 }
            .take(200)
            .forEach { file ->
                val relative = file.relativeTo(root).path.replace(File.separatorChar, '/')
                val copy = File(target, relative).apply { parentFile.mkdirs() }
                runCatching { file.copyTo(copy, overwrite = true) }
            }
    }
}

internal object BenchmarkSummary {
    /** One line per run so iterations can be compared; the header is written once. */
    @Synchronized
    fun append(runsRoot: File, line: String) {
        val file = File(runsRoot, "summary.md")
        if (!file.isFile) {
            file.parentFile.mkdirs()
            file.writeText("| 时间 (UTC) | 提交 | 用例 | 交付 | 耗时 | 工单终态 | 模型调用 (assistant/orchestrator/worker) | 备注 |\n" +
                "| :-- | :-- | :-- | :-- | :-- | :-- | :-- | :-- |\n")
        }
        file.appendText(line.trimEnd() + "\n")
    }
}
