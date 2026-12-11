package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.model.ToolSpec

/** One ordered set of capabilities. Registration order is the stable model declaration order. */
class CapabilityRegistry(capabilities: List<Capability>) {
    private val byName: Map<String, Capability>

    init {
        val ordered = LinkedHashMap<String, Capability>()
        for (capability in capabilities) {
            require(ordered.put(capability.name, capability) == null) { "重复的工具名：${capability.name}" }
        }
        byName = ordered
    }

    fun all(): List<Capability> = byName.values.toList()

    fun specs(): List<ToolSpec> = all().map { it.declaration }

    fun find(name: String): Capability? = byName[name]

    operator fun contains(name: String): Boolean = name in byName
}
