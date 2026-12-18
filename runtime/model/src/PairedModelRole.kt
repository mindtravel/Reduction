package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels

/** The conversation roles whose model choice is synced between paired devices. */
enum class PairedModelRole(val wire: String) {
    ASSISTANT("assistant"), ORCHESTRATOR("orchestrator");
    fun select(roles: RoleModels): RoleModelProfile = if (this == ASSISTANT) roles.assistant else roles.orchestrator
}
