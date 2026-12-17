package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class CardComponentCapabilityTest {
    private fun card(body: String) = "<!doctype html><html><body>$body</body></html>"
    private fun apply(source: String, change: JSONObject? = null): JSONObject =
        CardComponents.apply(JSONObject().put("source", source).put("change", change))
    private fun entries(source: String) = apply(source).getJSONArray("blocks").let { rows ->
        List(rows.length(), rows::getJSONObject)
    }
    private fun ref(source: String, tag: String) = entries(source).single { it.getString("tag") == tag }.getString("ref")

    @Test fun aRefGivenAsTheTargetEditsThatComponent() {
        val source = card("<p>one</p><p>two</p>")
        val second = entries(source)[1].getString("ref")
        val byLabel = apply(source, JSONObject().put("target", "two").put("text", "changed")).getString("source")
        assertEquals(byLabel, apply(source, JSONObject().put("target", second).put("text", "changed")).getString("source"))
        assertEquals(card("<p>one</p><p>changed</p>"), byLabel)
        val stale = assertThrows(IllegalArgumentException::class.java) {
            apply(source, JSONObject().put("target", "0000000000000000.2").put("text", "changed"))
        }
        assertTrue(stale.message.orEmpty().contains("stale_ref"))
    }

    @Test fun bareImagesUseTheSameAuthoredRangeForPrivacyInsertionAndMovement() {
        val image = "<img data-attachment='media:11111111111111111111111111111111' alt='a &amp; b'>"
        val source = card("<p>before</p>$image<p>after</p>")
        val imageRef = ref(source, "img")
        val inserted = apply(source, JSONObject().put("type","text").put("text","inserted")
            .put("at",JSONObject().put("after",imageRef))).getString("source")
        assertEquals(card("<p>before</p>$image<p>inserted</p><p>after</p>"),inserted)
        val first = entries(source).first().getString("ref")
        val moved = apply(source, JSONObject().put("move",imageRef).put("at",JSONObject().put("before",first))).getString("source")
        assertEquals(card("$image<p>before</p><p>after</p>"),moved)
        assertTrue(entries(source).single { it.getString("tag")=="img" }.getJSONObject("capabilities").getBoolean("move"))
        assertThrows(IllegalArgumentException::class.java) {
            apply(moved,JSONObject().put("ref",imageRef).put("private",true))
        }
    }

    @Test fun historicalPlainPrivacyTextHasEquivalentExactSubstringAndRefEditing() {
        for ((start,end) in listOf("<card-private>" to "</card-private>")) {
            val source=card("<p>public ${start}original note$end tail</p>")
            val exact=apply(source,JSONObject().put("target","original note").put("text","changed < & >")).getString("source")
            assertEquals(source.replace("original note","changed &lt; &amp; &gt;"),exact)
            val part=apply(source,JSONObject().put("target","original").put("text","changed")).getString("source")
            assertEquals(source.replace("original","changed"),part)
            val selected=entries(source).single { it.getBoolean("privacyContainer") }.getString("ref")
            val byRef=apply(source,JSONObject().put("ref",selected).put("old","note").put("text","memo")).getString("source")
            assertEquals(source.replace("note$end","memo$end"),byRef)
        }
        val group=card("<card-private><p>one</p><p>two</p></card-private>")
        val spaced=card("<p>public <card-private>  original note  </card-private></p>")
        assertEquals(spaced.replace("original note","changed"),apply(spaced,JSONObject().put("target","original note").put("text","changed")).getString("source"))
        assertThrows(IllegalArgumentException::class.java) {
            apply(group,JSONObject().put("ref",ref(group,"card-private")).put("text","cannot erase group"))
        }
    }

    @Test fun capabilitiesDistinguishLinksPrivacyContainersAndEditingCells() {
        val doc=Jsoup.parse(card("<a href='https://example.test'>link</a><details><summary>heading</summary><p>body</p></details><table><tr><td>cell</td></tr></table>"))
        val link=doc.selectFirst("a")!!
        assertTrue(CardComponentCapabilities.supports(link,"privacy"))
        assertTrue(CardComponentCapabilities.supports(link,"copy"))
        assertFalse(CardComponentCapabilities.supports(link,"move"))
        assertFalse(CardComponentCapabilities.supports(link,"insert"))
        assertTrue(CardComponentCapabilities.supports(doc.selectFirst("td")!!,"text"))
        assertFalse(CardComponentCapabilities.supports(doc.selectFirst("td")!!,"directory"))
        assertTrue(entries(doc.outerHtml()).any { it.getString("tag")=="details" })
    }

    @Test fun privacyContainersUseTheSharedDeclarationInsteadOfASecondSelector() {
        val doc=Jsoup.parse(card("<card-private>a</card-private><span data-other='x'>c</span>"))
        val containers=doc.select(CardComponentCapabilities.privacyContainers)
        assertEquals(1,containers.size)
        assertTrue(containers.all(CardPrivacyComponents::isContainer))
        assertFalse(CardPrivacyComponents.isContainer(doc.selectFirst("[data-other]")!!))
    }

    @Test fun directoryChangesInvalidateReferencesFromTheOldCapabilityVersion() {
        val source=card("<p>note</p>")
        val old=MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).take(8).joinToString("") { "%02x".format(it) }+".1"
        assertNotEquals(old,entries(source).first().getString("ref"))
        assertThrows(IllegalArgumentException::class.java) { apply(source,JSONObject().put("ref",old).put("private",true)) }
    }
}
