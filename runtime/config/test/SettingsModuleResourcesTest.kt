package com.mindtravel.reduction.runtime.config

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SettingsModuleResourcesTest {
    @Test fun eachReleaseResourceHasOneIndependentOwner() {
        val loader = javaClass.classLoader
        val settings = java.util.Collections.list(loader.getResources("release/settings.json"))
        val models = java.util.Collections.list(loader.getResources("release/model-plugins.json"))
        assertEquals("Settings defaults must not be duplicated", 1, settings.size)
        assertEquals("Model catalog must not be duplicated", 1, models.size)
        fun owner(url: java.net.URL) = url.toExternalForm().substringBefore("/release/")
        assertNotEquals("Settings and discovery resources have separate owners", owner(settings.single()), owner(models.single()))
        val decoded = settings.single().openStream().bufferedReader().use { AppSettings.fromJson(it.readText()) }
        assertTrue(JSONObject(decoded.toJson().toString()).similar(AppSettings().toJson()))
        assertTrue(models.single().openStream().bufferedReader().use { it.readText().isNotBlank() })
    }
}
