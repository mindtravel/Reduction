package com.mindtravel.reduction.feature.chat.data

import com.mindtravel.reduction.card.CardAnnotation

import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class CardAnnotationTest {
    @Test fun writeCommentOnOriginalParagraph() {
        val source = "<html><body><p>A &amp; <b>B</b></p><p>Second paragraph.</p></body></html>"
        val request = JSONObject().put("quote","A & B").put("comment","Compare <units> & scale")
        val saved = CardAnnotation.comment(source,request)
        assertTrue(saved.contains("A &amp; <b>B</b>"))
        assertTrue(saved.contains("<p>Second paragraph.</p>"))
        assertTrue(Jsoup.parse(saved).selectFirst("p [data-card-comment]")!!.text().contains("Compare <units> & scale"))
        assertEquals(saved,CardAnnotation.comment(saved,request))
        assertTrue(runCatching { CardAnnotation.comment(source.replace("Second paragraph.","A &amp; B"),request) }.isFailure)
    }

    @Test fun wholeCardCommentCanBeRetried() {
        val request = JSONObject().put("comment","Read the figures first")
        val saved = CardAnnotation.comment("<html><body><p>Paper</p></body></html>",request)
        assertEquals(saved,CardAnnotation.comment(saved,request))
    }
}
