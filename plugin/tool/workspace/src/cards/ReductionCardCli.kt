package com.mindtravel.reduction.plugin.tool.workspace.cards

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceCardCommand
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONObject

/** CLI arguments name business resources. Only the current node can supply the dispatcher. */
internal class ReductionCardCli(private val call: (JSONObject, com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?) -> ToolExecution) : WorkspaceCardCommand {
    private data class Source(val id: String, val path: String, val bodyRevision: String, val lifecycleRevision: String)
    private val observed = HashMap<String, Source>()

    override fun beginNode() = observed.clear()

    override fun execute(frame: JSONObject, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?): ToolExecution {
        require(frame.keySet().all { it == "argv" || it == "input" })
        val argv = frame.getJSONArray("argv")
        require(argv.length() in 3..5)
        val words = (0 until argv.length()).map { argv.get(it) as? String ?: error("CLI 参数必须为文本") }
        require(words[0] == "card")
        val action = words[1]
        val attachment = action == "attachment"
        if (attachment) require(words.size == 5 && words[2] == "delete" && words[3].isNotBlank() && words[4].isNotBlank()) {
            "需要 attachment delete、卡片名和附件 ID"
        }
        val target = if (attachment) words[3] else words[2]
        require(target.isNotBlank())
        val tail = if (attachment) words.drop(5) else words.drop(3)
        fun destination(): String {
            require(tail.size == 2 && tail[0] == "--to" && tail[1].isNotBlank()) { "需要 --to 和新的卡片全名" }
            return tail[1]
        }
        fun card(name: String, op: JSONObject) = call(JSONObject().put("card", name).put("do", op),diagnostic)
        fun read(): ToolExecution {
            val result = card(target, JSONObject().put("source", true))
            if (result.status == ToolExecution.Status.SUCCEEDED) {
                val row = JSONObject(result.text)
                val source = Source(row.getString("id"), row.getString("name"), row.getString("revision"), row.getString("lifecycleRevision"))
                observed.entries.removeIf { it.value.id == source.id }
                observed[source.id] = source
                observed[source.path] = source
            }
            return result
        }
        if (action !in setOf("create", "edit")) require(!frame.has("input"))
        when (action) {
            "read" -> { require(tail.isEmpty()); return read() }
            "attachment" -> {
                require(tail.isEmpty())
                if (!observed.containsKey(target)) {
                    val before = read()
                    if (before.status != ToolExecution.Status.SUCCEEDED) return before
                }
                val source = requireNotNull(observed[target])
                return card(source.id, JSONObject().put("action", "attachment.delete").put("id", words[4])
                    .put("revision", source.lifecycleRevision))
            }
            "restore" -> {
                val trash = if (target.trimStart().startsWith("{")) JSONObject(target).getString("trashId") else target
                val op = JSONObject().put("action", "card.restore").put("trashId", trash)
                if (tail.isNotEmpty()) op.put("to", destination())
                return call(JSONObject().put("do", op),diagnostic)
            }
            "create" -> {
                require(tail.isEmpty())
                return card(target, JSONObject().put("create", frame.getString("input")))
            }
            "move" -> destination()
            "delete", "edit" -> require(tail.isEmpty())
            else -> throw IllegalArgumentException("不支持的 reduction card 命令")
        }
        if (!observed.containsKey(target)) {
            val before = read()
            if (before.status != ToolExecution.Status.SUCCEEDED) return before
        }
        val source = requireNotNull(observed[target])
        val op = if (action == "edit") JSONObject().put("replace", frame.getString("input")).put("revision", source.bodyRevision)
            else JSONObject().put("action", "card.$action").put("from", source.path).put("revision", source.lifecycleRevision)
        if (action == "move") op.put("to", destination())
        val result = card(source.id, op)
        if (result.status == ToolExecution.Status.SUCCEEDED) observed.entries.removeIf { it.value.id == source.id }
        return result
    }
}
