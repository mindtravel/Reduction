package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry

/**
 * Routes one chat turn to the conversation engine owned by the current harness instance. The
 * harness is read on every run, so a rebuilt harness is picked up and a closed one is never used.
 */
internal class HarnessChatEngine(
    private val selected: () -> DesktopTaskHarness?,
    private val fallback: ChatEngine
) : ChatEngine {
    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) =
        (selected()?.conversation() ?: fallback).run(request, tools, callbacks)
}
