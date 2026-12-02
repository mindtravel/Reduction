package com.mindtravel.reduction.app.desktophost.replay

import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import java.io.File
import org.json.JSONObject

/** Local-only lookup. Old tasks retain their native evidence even when their dispatch predates recording. */
fun main(args: Array<String>) {
    val number = args.singleOrNull()?.toIntOrNull()
    require(number != null && number > 0) { "Supply a positive task number" }
    val data = com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.platform.paths.dataDir
    val replay = File(data, "turn-replay")
    val index = File(replay, "tasks/$number").listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.lastModified() }
    val settings = com.mindtravel.reduction.app.desktophost.host.DesktopSettings.openExisting(
        com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.platform.paths.configDir, data)
    val secret = settings.load().apiKey
    val scrub = TurnReplay.Redactor(secret)
    var launcher = ""
    for (file in index) {
        val record = JSONObject(file.readText())
        val turn = java.util.UUID.fromString(record.getString("turn"))
        record.optString("launcher").takeIf { it.isNotEmpty() }?.let { launcher = it }
        File(replay, "turns/$turn.jsonl").forEachLine { println(it) }
    }
    if (index.isEmpty()) System.err.println("此任务没有已记录的 Assistant 轮次")
    if (launcher.isEmpty()) {
        val database = File(data, "harness.sqlite3")
        require(database.isFile) { "执行账本不存在" }
        val ledger = com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns(
            com.mindtravel.reduction.data.storage.RunLedgerDatabase(com.mindtravel.reduction.data.storage.JdbcLedger(database)),
            File(data, "agent-runs.json.events"))
        launcher = ledger.find(number)?.launcherId.orEmpty()
    }
    require(launcher.matches(Regex("(attempt|win)-[a-f0-9-]{36}"))) { "未找到 Windows 子任务执行记录" }
    val dir = File(data, "native-agent-runs/$launcher")
    for (name in listOf("prompt", "events", "final-reply.md", "exit")) {
        val file = File(dir, name)
        if (!file.isFile) { System.err.println("尚无 $name"); continue }
        fun emit(value: Any) = println(JSONObject().put("task", number).put("source", name).put("data", scrub.safe(value)))
        if (name == "events") file.forEachLine { emit(runCatching { JSONObject(it) }.getOrNull() ?: it) } else emit(file.readText())
    }
}
