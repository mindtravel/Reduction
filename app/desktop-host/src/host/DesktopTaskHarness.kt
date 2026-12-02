package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.settings.storage.AssistantWorkspaceAccess
import com.mindtravel.reduction.core.tool.AssistantToolsBinding
import com.mindtravel.reduction.core.workflow.AssistantTaskHarness
import com.mindtravel.reduction.legacy.core.tools.ActivityTarget

internal typealias DesktopTaskHarness = AssistantTaskHarness<AssistantWorkspaceAccess, AssistantToolsBinding, AppSettings, ActivityTarget>
