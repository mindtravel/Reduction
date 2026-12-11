package com.mindtravel.reduction.runtime.config

/** The one settings double; a test sets [settings] to change what the next load returns. */
open class TestSettingsGateway(@Volatile var settings: AppSettings = AppSettings()) : SettingsGateway {
    override fun load() = settings
}
