package com.mindtravel.reduction.runtime.api.settings

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Exercises the model-owned resolver used by both settings previews and actual dispatch. */
class ModelProfileResolverTest {
    private fun profile(plugin: String = "deepseek", base: String = "https://api.deepseek.com/v1",
                        model: String = "fixture-model", key: String = "") =
        RoleModelProfile(plugin, mapOf(plugin to ModelApi(base, model, key)))
    private fun paired(plugin: String = "deepseek", model: String = "fixture-model", role: String = "assistant") =
        JSONObject().put("roles", JSONObject().put(role, JSONObject().put("profile", plugin).put("model", model)))
    private fun resolve(value: RoleModelProfile, role: String = "assistant", facts: JSONObject? = null) =
        ModelProfileResolver.resolve(value, role, facts)

    @Test fun officialHostRequiresCredentialButPrivateCompatibleEndpointDoesNot() {
        assertEquals("missing_credential", resolve(profile()).reason)
        assertTrue(profile().missingApi())
        assertEquals("local", resolve(profile(key="fixture-only-secret")).route)
        val privateWithKey = profile(base="http://127.0.0.1:8080/v1", key="fixture")
        assertFalse(privateWithKey.missingApi())
        assertTrue(resolve(privateWithKey).canServePaired)
        assertEquals("missing_credential", resolve(profile(base="http://127.0.0.1:8080/v1")).reason)
        assertEquals("missing_credential", resolve(profile(base="https://API.OPENAI.COM/v1")).reason)
    }

    @Test fun malformedAndIncompleteDraftsStayUnavailable() {
        for (base in listOf("broken", "file:///tmp/model", "https://u:p@example.test", "https://example.test?key=no")) {
            val draft = profile(base=base,key="fixture")
            assertEquals(base, "invalid_base", resolve(draft).reason)
            assertFalse(resolve(draft).localReady)
        }
        assertEquals("missing_base", resolve(profile(base="  ",key="fixture")).reason)
        assertEquals("missing_model", resolve(profile(model="  ",key="fixture")).reason)
        assertEquals("missing_credential", resolve(profile(key="  ")).reason)
    }

    @Test fun partialPreviewUsesSamePolicyAndNeverReturnsCredentials() {
        val draft = profile(base="unfinished", key="fixture-secret-never-returned")
        val result = JSONObject(ModelProfileResolver.preview("assistant",draft.toJson().toString()))
        assertEquals("invalid_base", result.getString("reason"))
        assertFalse(result.toString().contains("fixture-secret"))
        assertFalse(result.has("key"))
        assertEquals(resolve(draft).toJson().toString(), result.toString())
    }

    @Test fun pairedRoutingRequiresExactRoleProfileAndModel() {
        val local = profile()
        assertEquals("none", resolve(local).route)
        assertEquals("check", resolve(local, facts=JSONObject()).route)
        assertEquals("desktop", resolve(local, facts=paired()).route)
        assertEquals("none", resolve(local, facts=paired(model="changed")).route)
        assertEquals("none", resolve(local, facts=paired(plugin="other")).route)
        assertEquals("none", resolve(local, facts=paired(role="orchestrator")).route)
        assertEquals("none", resolve(local,"worker",paired(role="worker")).route)
        assertEquals("none", resolve(local,facts=JSONObject().put("roles",JSONObject.NULL)).route)
    }

    @Test fun localConfigurationWinsAndUnconfiguredProfilesDoNotBecomeApiForwarding() {
        assertEquals("local",resolve(profile(key="fixture"),facts=paired()).route)
        val unconfigured = RoleModelProfile("deepseek",emptyMap())
        assertFalse(resolve(unconfigured).localReady)
        assertFalse(resolve(unconfigured).canServePaired)
        assertFalse(resolve(unconfigured).pairedCandidate)
    }

    @Test fun anAddressOutsideTheCatalogueIsACustomCompletionsEndpoint() {
        val custom = profile(plugin="ext-fixture")
        assertTrue(resolve(custom).known)
        assertEquals("local", resolve(custom).route)
        assertTrue(resolve(custom).canServePaired)
        val blank = RoleModelProfile("ext-fixture", mapOf("ext-fixture" to ModelApi()))
        assertEquals("missing_base", resolve(blank).reason)
        assertFalse(resolve(blank).localReady)
    }

    @Test fun changedFactsAndDraftsInvalidatePriorResolution() {
        val draft = profile()
        val first = resolve(draft,facts=paired())
        assertEquals("desktop",first.route)
        assertEquals("none",resolve(draft).route)
        assertEquals("none",resolve(draft,facts=paired(model="changed")).route)
        assertEquals("local",resolve(profile(key="fixture"),facts=paired()).route)
        assertEquals("none",resolve(profile(model=""),facts=paired()).route)
        assertEquals("desktop",first.route) // A snapshot never silently mutates into new authorization.
    }

    @Test fun browserFixturesAreActualNativePolicyResults() {
        val file = File(System.getProperty("reduction.modelResolutionFixtures"))
        val cases = JSONArray(file.readText())
        for (i in 0 until cases.length()) {
            val row=cases.getJSONObject(i)
            val draft=JSONObject().put("plugin",row.getString("plugin"))
            row.optJSONObject("api")?.let { draft.put(row.getString("plugin"),it) }
            val actual=JSONObject(ModelProfileResolver.preview(row.getString("role"),draft.toString(),row.optJSONObject("paired")))
            val expected=row.getJSONObject("expected")
            for (key in expected.keySet()) assertEquals("fixture $i $key",expected.get(key),actual.get(key))
            val response=row.getJSONObject("response")
            assertEquals("fixture $i complete fields",actual.keySet(),response.keySet())
            for (key in response.keySet()) assertEquals("fixture $i reply $key",actual.get(key),response.get(key))
        }
    }

    @Test fun traceFromActualResolutionCoversDocumentedChanges() {
        fun observed(event:String,value:RoleModelProfile,facts:JSONObject?=null): JSONObject {
            val result=resolve(value,facts=facts)
            val state=when(result.route) {"local"->"Local";"desktop"->"Paired";"check"->"Check";else->"Unavailable"}
            return JSONObject().put("event",event).put("state",state).put("result",result.toJson())
        }
        val traces=JSONArray().put(JSONArray()
            .put(observed("MR04",profile()))
            .put(observed("MR01",profile(key="fixture")))
            .put(observed("MR05",profile()))
            .put(observed("MR02",profile(),paired()))
            .put(observed("MR06",profile()))
            .put(observed("MR03",profile(),JSONObject()))
            .put(observed("MR07",profile(),paired()))
            .put(observed("MR06",profile()))
            .put(observed("MR08",profile(base="http://127.0.0.1:8080", key="fixture"))))
        val output=File(System.getProperty("reduction.modelResolutionTrace","build/model-resolution-trace.json"))
        output.parentFile.mkdirs();output.writeText(JSONObject().put("traces",traces).toString(2))
        assertEquals("local", traces.getJSONArray(0).getJSONObject(8).getJSONObject("result").getString("route"))
        val check=ProcessBuilder("node",System.getProperty("reduction.modelResolutionCheck"),output.absolutePath)
            .redirectErrorStream(true).start()
        val evidence=check.inputStream.bufferedReader().use { it.readText() }
        assertEquals(evidence,0,check.waitFor())

    }
}
