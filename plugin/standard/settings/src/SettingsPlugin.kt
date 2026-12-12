package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin

/** The backend contribution of the settings standard component. */
class SettingsPlugin : StandardPlugin {
    override val id = "settings"
    override val capabilities = setOf("settings", "library-settings")
}
