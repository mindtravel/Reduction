package com.mindtravel.reduction.runtime.api.workflow

data class TaskHarnessProvider<H : AutoCloseable>(val id: String, val label: String, val create: () -> H)

class TaskHarnessRegistry<H : AutoCloseable>(providers: List<TaskHarnessProvider<H>>) {
    val providers = providers.toList()
    private val byId = this.providers.associateBy { it.id }

    init {
        require(byId.size == this.providers.size) { "Duplicate task harness provider" }
        require(this.providers.all { it.id.isNotBlank() && it.label.isNotBlank() })
    }

    fun provider(id: String): TaskHarnessProvider<H> =
        requireNotNull(byId[id]) { "未知任务 Harness" }
}
