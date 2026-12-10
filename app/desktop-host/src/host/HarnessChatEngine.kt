package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry

/**
 * Routes one chat turn to the selected harness plugin's conversation engine. The plugin is read
 * on every run so switching harnesses changes the answer path without rebuilding chat.
 */
internal class HarnessChatEngine(
    private val selected: () -> DesktopHarnessPlugin?,
    private val fallback: ChatEngine
) : ChatEngine {
    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) =
        (selected()?.conversation() ?: fallback).run(request, tools, callbacks)
}
