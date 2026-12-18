package com.mindtravel.reduction.runtime.api.settings

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The optional endpoint fields of a saved entry must not disturb settings written before them. */
class ModelEndpointTest {
    /** A role exactly as the release before these fields wrote it: three keys per entry. */
    private fun legacyRole(plugin: String, custom: Boolean) = JSONObject().put("plugin", plugin).apply {
        for (id in ModelPlugins.configurable) put(id, JSONObject().put("baseUrl", "").put("model", "").put("key", ""))
        if (custom) put("ws-custom", JSONObject().put("baseUrl", "https://example.test/v1").put("model", "m").put("key", "k2"))
    }
    private val legacy = JSONObject().put("assistant", legacyRole("ws-custom", true))
        .put("orchestrator", legacyRole(ModelPlugins.configurable.first(), false))
        .put("worker", legacyRole(ModelPlugins.configurable.first(), false)).toString()

    @Test fun settingsWrittenBeforeTheFieldsReadAsDefaultsAndWriteBackUnchanged() {
        val roles = RoleModels.read(JSONObject(legacy))
        val custom = roles.assistant.apis.getValue("ws-custom")
        assertTrue(custom.endpoint.isDefault)
        assertEquals(ModelEndpoint(), custom.endpoint)
        assertEquals("completions", ModelPlugins.custom("ws-custom", custom.endpoint)!!.adapter)
        assertEquals("", ModelPlugins.custom("ws-custom", custom.endpoint)!!.sessionHeader)
        val written = roles.toJson()
        assertTrue("Unchanged structure", JSONObject(legacy).similar(written))
        // An older release refuses any key it does not know, so none may appear.
        for (role in listOf("assistant", "orchestrator", "worker")) {
            val profile = written.getJSONObject(role)
            for (id in profile.keySet().filter { it != "plugin" })
                assertEquals(setOf("baseUrl", "model", "key"), profile.getJSONObject(id).keySet())
        }
    }

    @Test fun anExplicitDefaultProtocolIsNotWrittenBack() {
        val api = ModelApi.read(JSONObject().put("baseUrl", "").put("model", "").put("key", "").put("protocol", "completions"), "ws-custom")
        assertTrue(api.endpoint.isDefault)
        assertFalse(api.toJson().has("protocol"))
    }

    @Test fun aCustomEntryKeepsItsProtocolHeadersAndSessionHeader() {
        val saved = JSONObject().put("baseUrl", "https://relay.test/v1").put("model", "m").put("key", "k")
            .put("protocol", "messages").put("sessionHeader", "x-session-id")
            .put("headers", JSONObject().put("X-Tenant", "blue").put("x-feature", "a b"))
        val api = ModelApi.read(saved, "ws-custom")
        assertEquals(ModelEndpoint("messages", mapOf("X-Tenant" to "blue", "x-feature" to "a b"), "x-session-id"), api.endpoint)
        assertTrue(saved.similar(api.toJson()))
        val provider = ModelPlugins.custom("ws-custom", api.endpoint)!!
        assertEquals("messages", provider.adapter)
        assertEquals("x-session-id", provider.sessionHeader)
        val profile = RoleModelProfile("ws-custom", mapOf("ws-custom" to api))
        assertTrue(RoleModelProfile.read(profile.toJson()).apis.getValue("ws-custom").endpoint == api.endpoint)
        assertTrue(ModelProfileResolver.resolve(profile).localReady)
        assertFalse("A header value may be a credential", api.endpoint.toString().contains("blue"))
    }

    @Test fun headersTheTransportOwnsAndMalformedValuesAreRefused() {
        fun read(change: JSONObject.() -> Unit) = ModelApi.read(JSONObject().put("baseUrl", "").put("model", "").put("key", "").apply(change), "ws-custom")
        for (name in listOf("Authorization", "authorization", "Host", "Content-Length", "content-type", "Accept-Encoding", "bad name", "", "x:y"))
            assertThrows(name, IllegalArgumentException::class.java) { read { put("headers", JSONObject().put(name, "v")) } }
        for (value in listOf("", "line\nbreak", "café", "x".repeat(2049)))
            assertThrows(IllegalArgumentException::class.java) { read { put("headers", JSONObject().put("X-Ok", value)) } }
        assertThrows(IllegalArgumentException::class.java) { read { put("headers", JSONObject().put("X-Ok", 1)) } }
        assertThrows(IllegalArgumentException::class.java) { read { put("headers", JSONObject().put("X-Ok", "a").put("x-ok", "b")) } }
        assertThrows(IllegalArgumentException::class.java) { read { put("sessionHeader", "Authorization") } }
        assertThrows(IllegalArgumentException::class.java) { read { put("sessionHeader", "x-s").put("headers", JSONObject().put("X-S", "v")) } }
        assertThrows(IllegalArgumentException::class.java) { read { put("protocol", "Not A Protocol") } }
        assertThrows(IllegalArgumentException::class.java) { read { put("protocol", 3) } }
        // A field from a newer release is kept, not refused (see UnknownModelFieldsTest).
        assertEquals("x", read { put("unknown", "x") }.toJson().getString("unknown"))
    }

    @Test fun aCatalogueProviderCannotBeRedirectedByTheseFields() {
        val catalogue = ModelPlugins.providers.first().id
        assertThrows(IllegalArgumentException::class.java) {
            RoleModelProfile(catalogue, mapOf(catalogue to ModelApi(endpoint = ModelEndpoint(protocol = "messages"))))
        }
        assertEquals(null, ModelPlugins.custom(catalogue, ModelEndpoint(protocol = "messages")))
    }

    @Test fun thePreviewReadsTheDraftProtocolWithoutFailingOnAHalfTypedForm() {
        val draft = JSONObject().put("plugin", "ws-custom").put("ws-custom", JSONObject().put("baseUrl", "http://127.0.0.1:1/v1")
            .put("model", "m").put("key", "").put("protocol", "messages").put("headers", "not an object yet"))
        val preview = JSONObject(ModelProfileResolver.preview("assistant", draft.toString()))
        assertTrue(preview.getBoolean("localReady"))
        // Serving a paired phone still speaks the completions envelope only.
        assertFalse(preview.getBoolean("canServePaired"))
    }
}
