package com.mindtravel.reduction.runtime.config

/** Every constructor field is passed explicitly by the strict decoder, including plugin settings. */
internal object ReleaseSettings {
    val defaults: AppSettings by lazy {
        val source=requireNotNull(javaClass.getResourceAsStream("/release/settings.json")) { "安装包缺少发行设置" }
        source.bufferedReader(Charsets.UTF_8).use { AppSettings.fromJson(it.readText()) }
    }
}
