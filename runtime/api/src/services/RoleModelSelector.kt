package com.mindtravel.reduction.runtime.api.services

import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import org.json.JSONObject

/** The installed providers resolve and describe models using the supplied role configuration. */
interface RoleModelSelector {
    fun select(current: RoleModelProfile, provider: String, model: String, reasoningEffort: String? = null): RoleModelProfile
    fun catalog(roles: Map<String, RoleModelProfile>, provider: String? = null): JSONObject
}
