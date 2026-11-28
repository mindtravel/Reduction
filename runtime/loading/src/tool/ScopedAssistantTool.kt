package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.core.tool.ChatTool

/** A host-bound tool must recheck its scope before related reads or dispatches. */
interface ScopedAssistantTool : ChatTool {
    fun checkAccess()
}
