package com.mindtravel.reduction.runtime.api.settings

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings written by a newer release must read here and write back without losing what this release does not know. */
class UnknownModelFieldsTest {
    private fun entry(model: String) = JSONObject().put("baseUrl", "https://relay.test/v1").put("model", model).put("key", "secret-key")
    private fun role(plugin: String) = JSONObject().put("plugin", plugin).apply {
        for (id in ModelPlugins.configurable) put(id, JSONObject().put("baseUrl", "").put("model", "").put("key", ""))
    }

    /** As a later release might write: new fields in an entry, in a role and beside the roles. */
    private fun newer(): JSONObject {
        val assistant = role("ws-custom").put("ws-custom", entry("m")
            .put("protocol", "messages").put("retryPolicy", JSONObject().put("attempts", 3).put("codes", JSONArray(listOf(429, 503))))
            .put("region", "eu"))
            .put("fallback", "ws-other").put("Limits", JSONObject().put("tokens", 4096))
        return JSONObject().put("assistant", assistant).put("orchestrator", role(ModelPlugins.configurable.first()))
            .put("worker", role(ModelPlugins.configurable.first())).put("reviewer", role(ModelPlugins.configurable.first()))
    }

    @Test fun readsAndWritesBackUnknownFieldsVerbatim() {
        val saved = newer()
        val roles = RoleModels.read(JSONObject(saved.toString()))
        val api = roles.assistant.apis.getValue("ws-custom")
        assertEquals("m", api.model)
        assertEquals("messages", api.endpoint.protocol)
        assertEquals(setOf("ws-custom") + ModelPlugins.configurable, roles.assistant.apis.keys)
        assertTrue("Unchanged structure", saved.similar(roles.toJson()))
        assertEquals(roles, RoleModels.read(roles.toJson()))
    }

    @Test fun anEditKeepsTheUnknownFieldsOfTheEditedEntry() {
        val roles = RoleModels.read(newer())
        val edited = roles.copy(assistant = roles.assistant.copy(apis = roles.assistant.apis +
            ("ws-custom" to roles.assistant.apis.getValue("ws-custom").copy(model = "m2"))))
        val written = edited.toJson()
        val entry = written.getJSONObject("assistant").getJSONObject("ws-custom")
        assertEquals("m2", entry.getString("model"))
        assertEquals("eu", entry.getString("region"))
        assertTrue(newer().getJSONObject("assistant").getJSONObject("ws-custom").getJSONObject("retryPolicy")
            .similar(entry.getJSONObject("retryPolicy")))
        assertEquals("ws-other", written.getJSONObject("assistant").getString("fallback"))
        assertTrue(written.has("reviewer"))
        assertFalse(edited == roles)
    }

    @Test fun keyOrderDoesNotMakeAnEditAndValuesAreNeverRendered() {
        val a = UnknownFields.of(JSONObject().put("x", 1).put("y", JSONObject().put("p", "secret-a").put("q", 2))) { false }
        val b = UnknownFields.of(JSONObject("""{"y":{"q":2,"p":"secret-a"},"x":1}""")) { false }
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a.toString().contains("secret"))
        assertFalse(RoleModels.read(newer()).toString().contains("secret-key"))
    }
}
