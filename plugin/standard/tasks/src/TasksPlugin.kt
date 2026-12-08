package com.mindtravel.reduction.plugin.standard.tasks

import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin

/** The backend contribution of the tasks standard component. */
class TasksPlugin : StandardPlugin {
    override val id = "tasks"
    override val capabilities = setOf("tasks", "memo", "task-view")
}
