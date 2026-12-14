package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.permissions.TicketGrant

/** Why one tool is refused. The value is part of the evidence, not just a message. */
enum class ToolDenial {
    /** The tool's group is not in the registry; a grant can never make an unregistered group work. */
    UNKNOWN_GROUP,
    /** The named tool is not registered as a member of this group. */
    TOOL_NOT_IN_GROUP,
    /** The workspace denies this tool; this wins over any group the ticket carries. */
    WORKSPACE_DENIED,
    /** The workspace allows it, but the ticket grants neither the group nor an old capability name. */
    GROUP_NOT_GRANTED
}

sealed interface ToolDecision {
    val allowed: Boolean

    data object Allowed : ToolDecision {
        override val allowed: Boolean get() = true
    }

    data class Denied(
        val reason: ToolDenial,
        val tool: String,
        val group: String,
        val detail: String
    ) : ToolDecision {
        override val allowed: Boolean get() = false
    }
}

/**
 * The one place that answers whether a ticket may call one tool. It is a pure function: the
 * ticket, the tool's group and the registered group ids are passed in, and nothing reads a
 * process-wide policy. The workspace's deny list is checked first so it always beats a granted
 * group. Card effects are not folded in here; they remain a separate decision until the card
 * migration moves them to groups.
 */
object ToolAuthorization {
    fun decide(
        grant: TicketGrant,
        group: ToolGroup,
        tool: String,
        knownGroups: Set<String>
    ): ToolDecision {
        if (group.id !in knownGroups) return ToolDecision.Denied(
            ToolDenial.UNKNOWN_GROUP, tool, group.id, "工具组 ${group.id} 未注册")
        if (!group.contains(tool)) return ToolDecision.Denied(
            ToolDenial.TOOL_NOT_IN_GROUP, tool, group.id, "$tool 不是工具组 ${group.id} 的成员")
        if (!grant.workspace.permitsTool(tool)) return ToolDecision.Denied(
            ToolDenial.WORKSPACE_DENIED, tool, group.id, "工作区禁用了 $tool")
        if (grant.permitsGroup(group.id) || grant.permitsCapability(tool)) return ToolDecision.Allowed
        return ToolDecision.Denied(
            ToolDenial.GROUP_NOT_GRANTED, tool, group.id, "工单未授予工具组 ${group.id}")
    }
}
