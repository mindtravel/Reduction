package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import com.mindtravel.reduction.runtime.api.workflow.AssistantTaskHarness
import com.mindtravel.reduction.runtime.chat.ChatEngine

/**
 * One running desktop's task harness. Everything that belongs to that instance is owned here or by
 * what it creates; a plugin is only the stateless factory that makes it.
 */
interface DesktopTaskHarness : AssistantTaskHarness<AssistantWorkspaceAccess, AssistantToolsBinding, AppSettings> {
    /** The engine that answers chat for this instance, or null to keep the host's normal engine. */
    fun conversation(): ChatEngine? = null
}
