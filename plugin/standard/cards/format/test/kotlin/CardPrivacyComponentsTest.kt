package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class CardPrivacyComponentsTest {
    private fun card(body: String) = "<!doctype html><html><body>$body</body></html>"
    private fun apply(source: String, change: JSONObject? = null): JSONObject =
        CardComponents.apply(JSONObject().put("source", source).put("change", change))
    private fun entries(source: String): List<JSONObject> = apply(source).getJSONArray("blocks").let { rows ->
        (0 until rows.length()).map(rows::getJSONObject)
    }
    private fun set(source: String, ref: String, enabled: Boolean) =
        apply(source, JSONObject().put("ref", ref).put("private", enabled)).getString("source")

    @Test fun eachCompleteComponentCanBeWrappedAndUnwrappedWithoutChangingItsBytes() {
        val id = "0123456789abcdef0123456789abcdef"
        val components = listOf(
            "<p>two\nlines &amp; data-card-privacy</p>",
            "<table data-chart='bar'><tr><td>count</td><td>7</td></tr></table>",
            "<figure><img data-attachment='media:$id'><figcaption>picture</figcaption></figure>",
            "<figure><audio controls data-attachment='media:$id'></audio></figure>",
            "<figure><video controls data-attachment='media:$id'></video></figure>",
            "<pre data-card-source='main.cpp'><code>a &lt; b\ndata-card-privacy</code></pre>",
            "<section data-pdf-group='fixture'><p data-pdf-version><a data-attachment='media:$id'>PDF</a></p></section>",
            "<img data-attachment='media:$id'>"
        )
        for (component in components) {
            val source = card(component)
            val original = entries(source).first()
            val wrapped = set(source, original.getString("ref"), true)
            assertEquals(card("<card-private>$component</card-private>"), wrapped)
            val list = entries(wrapped)
            assertTrue(list.first().getBoolean("privacyContainer"))
            assertTrue(list.all { it.getBoolean("private") })
            assertEquals(card(""), CardPrivacy.projectHtml(wrapped))
            assertEquals(source, set(wrapped, list.first().getString("ref"), false))
            assertThrows(IllegalArgumentException::class.java) { set(wrapped, original.getString("ref"), false) }
        }
    }

    @Test fun editingAndMovingPrivateChildrenKeepTheirOuterBoundary() {
        val source = card("<p>public</p><card-private><p>first</p><p>second</p></card-private>")
        val first = entries(source).single { it.optString("target") == "first" }
        val edited = apply(source, JSONObject().put("ref", first.getString("ref")).put("text", "changed")).getString("source")
        assertEquals("changed", Jsoup.parse(edited).selectFirst("card-private p")!!.text())
        val list = entries(edited)
        val child = list.single { it.optString("target") == "changed" }
        val publicBlock = list.single { it.optString("target") == "public" }
        assertThrows(IllegalArgumentException::class.java) {
            apply(edited, JSONObject().put("move", child.getString("ref")).put("at", JSONObject().put("after", publicBlock.getString("ref"))))
        }
        val wrapper = list.single { it.getBoolean("privacyContainer") }
        val moved = apply(edited, JSONObject().put("move", wrapper.getString("ref")).put("at", JSONObject().put("before", publicBlock.getString("ref")))).getString("source")
        assertEquals("card-private", Jsoup.parse(moved).body().child(0).normalName())
        assertEquals(listOf("changed", "second"), Jsoup.parse(moved).select("card-private p").map { it.text() })
    }

    @Test fun unwrappingOneLayerRetainsNestedPrivacyAndBuilderSupportsComponentGroups() {
        val group = JSONObject().put("type", "private").put("components", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "outer"))
            .put(JSONObject().put("type", "private").put("components", JSONArray()
                .put(JSONObject().put("type", "text").put("text", "inner")))))
        val source = apply("", group).getString("source")
        val containers = entries(source).filter { it.getBoolean("privacyContainer") }
        assertEquals(2, containers.size)
        val publicOuter = set(source, containers.first().getString("ref"), false)
        assertEquals("<p>outer</p><card-private><p>inner</p></card-private>", Jsoup.parse(publicOuter).apply { outputSettings().prettyPrint(false) }.body().html())
        assertEquals("outer", Jsoup.parse(CardPrivacy.projectHtml(publicOuter)).body().text())
        val innerChild = entries(publicOuter).last()
        assertThrows(IllegalArgumentException::class.java) { set(publicOuter, innerChild.getString("ref"), false) }
        assertThrows(IllegalArgumentException::class.java) { apply(publicOuter, JSONObject().put("target", "outer").put("private", true)) }
        assertThrows(IllegalArgumentException::class.java) { apply(publicOuter, JSONObject().put("ref", entries(publicOuter).first().getString("ref")).put("private", "true")) }
    }

    @Test fun malformedOrRelocatedPrivacyCannotBeRepairedByAnUnrelatedEdit() {
        for (body in listOf(
            "<p>public</p><card-private><p>missing end</p>",
            "<table><card-private><tr><td>escaped</td></tr></card-private></table>"
        )) {
            assertThrows(IllegalArgumentException::class.java) { entries(card(body)) }
        }
    }
}
