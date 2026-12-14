package com.mindtravel.reduction.runtime.loading.tool

/**
 * One authorization unit. A provider registers the tools it offers at one risk level; the ticket
 * carries the group ids, never a second list of tool names. The members are the tool names the
 * provider handed in at registration, so adding or removing a tool only changes that provider.
 *
 * The id is derived from the provider and the read/write risk ([id]). A provider that offers both
 * reads and writes therefore has two groups. Harness groups add the role scope they are compiled
 * with, and each MCP server adds its own server scope.
 */
data class ToolGroup(
    val id: String,
    val provider: CapabilityProvider,
    val risk: CapabilityRisk,
    val members: Set<String>
) {
    init {
        require(id.isNotBlank()) { "工具组标识不能为空" }
        require(members.isNotEmpty()) { "工具组不能为空：$id" }
        require(members.none { it.isBlank() }) { "工具组成员名不能为空：$id" }
    }

    fun contains(tool: String): Boolean = tool in members

    companion object {
        /** The read/write half of a group id. An irreversible tool is still a write. */
        fun unit(risk: CapabilityRisk): String = when (risk) {
            CapabilityRisk.READ -> "read"
            CapabilityRisk.MUTATE, CapabilityRisk.IRREVERSIBLE -> "mutate"
        }

        /**
         * [scope] names the server for MCP and the role for a harness group. Ordinary providers
         * leave it null, so plugin/card/workspace groups are exactly `provider.read|mutate`.
         */
        fun id(provider: CapabilityProvider, risk: CapabilityRisk, scope: String? = null): String {
            require(scope == null || scope.isNotBlank()) { "工具组作用域不能为空" }
            if (provider == CapabilityProvider.MCP) {
                require(!scope.isNullOrBlank()) { "MCP 工具组必须指定服务器" }
            } else if (provider == CapabilityProvider.HARNESS) {
                require(!scope.isNullOrBlank()) { "harness 工具组必须指定角色" }
            } else if (provider == CapabilityProvider.PLUGIN && scope != null) {
                require(scope.isNotBlank() && risk == CapabilityRisk.READ) { "插件作用域仅限只读工具" }
            } else {
                require(scope == null) { "该工具组不支持作用域" }
            }
            val prefix = if (scope == null) provider.id else "${provider.id}.$scope"
            return "$prefix.${unit(risk)}"
        }

        /** The group one tool declares through its own metadata. */
        fun of(tool: ChatTool, scope: String? = null): ToolGroup = of(listOf(tool), scope)

        /** The group a provider registers for [tools]; every tool must agree on provider and risk. */
        fun of(tools: Collection<ChatTool>, scope: String? = null): ToolGroup {
            require(tools.isNotEmpty()) { "工具组不能为空" }
            val provider = tools.first().metadata.provider
            val risk = tools.first().metadata.risk
            val names = tools.map { tool ->
                require(tool.metadata.provider == provider) { "同一工具组的提供方必须一致" }
                require(tool.metadata.risk == risk) { "同一工具组的风险必须一致" }
                require(tool.spec.name.isNotBlank()) { "工具名不能为空" }
                tool.spec.name
            }
            require(names.distinct().size == names.size) { "同一工具组的工具名不能重复" }
            return ToolGroup(id(provider, risk, scope), provider, risk, names.toSet())
        }
    }
}

/** Where a provider hands its groups to the host. The host keeps them; authorization reads them. */
fun interface ToolGroupRegistrar {
    fun registerGroup(group: ToolGroup)
}

/** The groups registered for one catalog; a group id points at one membership set only. */
class ToolGroupCatalog : ToolGroupRegistrar {
    private val byId = linkedMapOf<String, ToolGroup>()

    override fun registerGroup(group: ToolGroup) {
        val previous = byId.putIfAbsent(group.id, group)
        require(previous == null || previous == group) { "重复的工具组：${group.id}" }
    }

    fun groups(): List<ToolGroup> = byId.values.toList()

    fun group(id: String): ToolGroup? = byId[id]
}
