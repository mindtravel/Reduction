package com.mindtravel.reduction.card.tools

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.model.chat.ChatImage

interface CardFileAccess {
    fun tool(settings: WorkspaceDirectoryGrants, commit: CardCommit? = null): ChatTool
    fun preview(name: String, source: String, page: Int, author: Boolean): Pair<ChatImage, Int>
    fun exportToClipboard(settings: WorkspaceDirectoryGrants, card: String, format: String, commit: CardCommit?): Pair<String, Boolean>
}
