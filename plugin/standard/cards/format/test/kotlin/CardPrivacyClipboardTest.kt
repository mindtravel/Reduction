package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacyClipboard
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class CardPrivacyClipboardTest {
    private fun selection(source: String, part: String, format: String = "html"): JSONObject {
        val start = source.indexOf(part)
        check(start >= 0)
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
        return JSONObject().put("format",format).put("start",start).put("end",start+part.length).put("sourceSha256",digest)
    }

    @Test fun authoredRangeSelectsTheExactComponentIncludingDuplicateWords() {
        val source = "<html><body><p id='one'>same</p><p id='two'>same</p></body></html>"
        val target = "<p id='two'>same</p>"
        assertEquals(target,CardPrivacyClipboard.resolve(source,selection(source,target)))
        assertThrows(IllegalArgumentException::class.java) {
            CardPrivacyClipboard.resolve(source,selection(source,target).put("start",source.indexOf("same")))
        }
    }

    @Test fun copiedSourceCannotChangeAfterTheReaderBoundItsSelection() {
        val source = "<html><body><p>old</p></body></html>"
        val target=selection(source,"<p>old</p>")
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source.replace("old","new"),target) }
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,target.put("end",1.5)) }
    }

    @Test fun privateAncestorCannotBeDroppedAndNestedPrivateChildrenAreRemoved() {
        val source = "<html><body><card-private><p>PRIVATE</p></card-private><p>PUBLIC<card-private>HIDDEN</card-private></p></body></html>"
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,selection(source,"<p>PRIVATE</p>")) }
        val visible = "<p>PUBLIC<card-private>HIDDEN</card-private></p>"
        assertEquals("<p>PUBLIC</p>",CardPrivacyClipboard.resolve(source,selection(source,visible)))
    }

    @Test fun hiddenAncestorsAndNonComponentTextRangesAreRefused() {
        val source="<html><body><section hidden><p>HIDDEN</p></section><p>PUBLIC</p></body></html>"
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,selection(source,"<p>HIDDEN</p>")) }
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,selection(source,"<p>HIDDEN</p>","markdown")) }
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,selection(source,"PUBLIC")) }
        assertThrows(IllegalArgumentException::class.java) { CardPrivacyClipboard.resolve(source,selection(source,"<p>PUBLIC</p>").put("fragment","anything")) }
    }

    @Test fun markdownBlocksKeepFormulaAndCodeSourceInsteadOfRenderedDecorations() {
        val ticks=96.toChar().toString().repeat(3)
        val parts=listOf("Formula $"+"x+y$", "$"+"$\nx^2\n$"+"$", ticks+"js\nconst x = '<tag>';\n"+ticks, "| Name | Value |\n|---|---|\n| A | 3 |")
        for(part in parts) {
            val source="# Heading\n\n"+part+"\n\nTail\n"
            assertEquals(part,CardPrivacyClipboard.resolve(source,selection(source,part,"markdown")))
        }
        val privateSource="<card-private>\n\nPRIVATE\n\n</card-private>\n"
        assertThrows(IllegalArgumentException::class.java) {
            CardPrivacyClipboard.resolve(privateSource,selection(privateSource,"PRIVATE","markdown"))
        }
    }
}
