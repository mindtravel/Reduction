package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/**
 * The phone's branch cannot dispatch or stop work. This records that the question needs the
 * computer: once they reconnect, the main line is woken on it (see [SyncedTurns.BRANCH_TODO]).
 */
internal class LeaveForMainLine(private val leave: () -> Unit) : ChatTool {
    override val spec = ToolSpec(NAME, "电脑暂时连不上。需要派工、停任务或看电脑上的文件时调用：连上后由电脑去做。", emptyList())

    override fun execute(argumentsJson: String): String {
        leave()
        return "已记下，连上电脑后由电脑去做。"
    }

    companion object { const val NAME = "leave_for_computer" }
}
