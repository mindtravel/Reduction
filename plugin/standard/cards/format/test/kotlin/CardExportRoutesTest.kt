package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes.Host
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes.View
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CardExportRoutesTest {
    @Test fun articleProfileResolvesAnExistingStaticRoute() {
        assertSame(CardExportRoutes.requireFor("png", Host.WINDOWS), CardExportRoutes.profile("article"))
        assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.profile("unknown") }
        val routes = CardExportRoutes.formats(Host.WINDOWS).map { CardExportRoutes.requireFor(it, Host.WINDOWS) }
        fun row(target: String) = JSONObject().put("id", "custom").put("format", target).put("label", "自定义")
        for (invalid in listOf("missing", "zip", "html", "markdown")) {
            assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.readProfiles(JSONArray().put(row(invalid)), routes) }
        }
        for (removed in listOf("jpeg")) {
            assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.requireFor(removed, Host.WINDOWS) }
        }
        val duplicate = JSONArray().put(row("png")).put(row("pdf"))
        assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.readProfiles(duplicate, routes) }
    }

    @Test fun menusAndWritersResolveTheSameOrderedFormats() {
        val expected = mapOf(
            Host.WINDOWS to listOf("zip", "png", "jpg", "pdf", "html", "markdown"),
            Host.ANDROID to listOf("zip", "png", "pdf")
        )
        for ((host, ids) in expected) {
            val menu = CardExportRoutes.menu(host)
            assertEquals(ids, CardExportRoutes.formats(host))
            assertEquals(ids, (0 until menu.length()).map { menu.getJSONObject(it).getString("format") })
            for ((i, id) in ids.withIndex()) {
                assertEquals(CardExportRoutes.requireFor(id, host).label, menu.getJSONObject(i).getString("label"))
            }
        }
        for (id in listOf("jpg", "html", "markdown", "unknown", "")) {
            assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.requireFor(id, Host.ANDROID) }
        }
        assertThrows(IllegalArgumentException::class.java) { CardExportRoutes.requireFor("jpeg", Host.WINDOWS) }
        for (id in listOf("png", "jpg", "pdf")) assertEquals(View.STATIC, CardExportRoutes.requireFor(id, Host.WINDOWS).view)
        assertEquals("html", CardExportRoutes.requireFor("html", Host.WINDOWS).pipeline.name.lowercase())
        assertNull(CardExportRoutes.requireFor("html", Host.WINDOWS).view)
    }
}
