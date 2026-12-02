package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import com.mindtravel.reduction.runtime.api.workflow.AssistantTaskHarness
import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget

internal typealias DesktopTaskHarness = AssistantTaskHarness<AssistantWorkspaceAccess, AssistantToolsBinding, AppSettings, ActivityTarget>
