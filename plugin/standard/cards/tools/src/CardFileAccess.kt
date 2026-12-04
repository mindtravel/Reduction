package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ChatImage
import java.io.File

interface CardFileAccess {
    fun tool(settings: WorkspaceDirectoryGrants, commit: CardCommit? = null): ChatTool
    fun preview(name: String, source: String, page: Int, author: Boolean): Pair<ChatImage, Int>
    fun exportedPage(file: File, page: Int): Pair<ChatImage, Int>
    fun exportToClipboard(settings: WorkspaceDirectoryGrants, card: String, format: String, commit: CardCommit?): Pair<String, Boolean>
}
