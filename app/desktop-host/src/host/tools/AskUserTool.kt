package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

internal class AskUserTool(private val ask: (String, List<String>) -> Unit) : ChatTool {
    override val spec = ToolSpec("ask_user", "仅当 Assistant 需要用户回答一个明确问题时调用，然后结束本轮。普通汇报使用对话气泡。", listOf(
        ToolParam("question", "像当面问同事一样：点明是哪份文档、哪个功能或哪件事，用一两句短句说明卡在哪里、想请对方选什么。不要念执行单号、复核号、日志、退出码或验收术语。自己能查的先查。只有授权范围会改变决定时才提，并说清会读写什么。例如：公开展示这页时，要遮住截图里的内部编号吗？"),
        ToolParam("choices", "每行一个短按钮，写点了以后会发生什么，例如「遮住编号」「保留编号」。不要把整段解释放进按钮，也不要替用户声称已有权限。自由短答题省略。", required = false)
    ))
    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        val question = args.getString("question").trim()
        require(question.isNotEmpty())
        val choices = args.optString("choices").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        require(choices.size <= 8)
        ask(question, choices)
        return "问题已登记，请结束本轮并等待用户回答。"
    }
}
