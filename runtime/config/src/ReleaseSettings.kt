package com.mindtravel.reduction.runtime.config

/** The shipped settings template: the one source of every default. */
internal object ReleaseSettings {
    val template: String by lazy {
        requireNotNull(javaClass.getResourceAsStream("/release/settings.json")) { "安装包缺少发行设置" }
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    val defaults: AppSettings by lazy { AppSettings.complete(org.json.JSONObject(template)) }
}
