package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy

import org.json.JSONObject
import org.jsoup.nodes.Element
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/** PR01/PR04: native resource discovery must honor the same address cases as both CARD parsers. */
@RunWith(Parameterized::class)
class CardResourceReferenceTest(private val caseId: String, private val address: String, private val expected: String?) {
    @Test fun nativeResourceDiscoveryRetainsEveryBrowserEquivalentPublicAddress() {
        val ids = listOf("1".repeat(32), "m0123456789ab.png")
        for ((tag, attribute) in listOf("img" to "src", "img" to "data-attachment", "audio" to "src",
            "video" to "src", "source" to "src", "a" to "href")) {
            val resource = Element(tag).attr(attribute, address).outerHtml()
            val source = "<!doctype html><html><body>$resource</body></html>"
            val visible = PublicCardPrivacy.mediaReferenceFilter(source)
            for (id in ids) assertEquals("PR01/PR04 $caseId $tag/$attribute resource identity", expected == id, visible(id))

            val code = Element("pre").appendElement("code").text(address).parent()!!.outerHtml()
            val inert = PublicCardPrivacy.mediaReferenceFilter("<!doctype html><html><body>$code</body></html>")
            for (id in ids) assertEquals("PR01/PR04 $caseId visible code is not a resource", false, inert(id))
        }
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any?>> {
            val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
            val fixture = File(assets.parentFile.parentFile, "../plugin/standard/cards/format/test/resources/com/mindtravel/reduction/plugin/standard/cards/format/resource-address-cases.json")
            val rows = JSONObject(fixture.readText()).getJSONArray("cases")
            return List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                arrayOf(row.getString("id"), row.getString("address"),
                    if (row.isNull("attachmentId")) null else row.getString("attachmentId"))
            }
        }
    }
}
