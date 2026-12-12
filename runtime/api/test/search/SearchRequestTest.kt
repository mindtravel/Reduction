package com.mindtravel.reduction.runtime.api.search

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchRequestTest {
    @Test fun queryCountsUnicodeCodePointsNotUtf16Units() {
        val emoji = "\uD83D\uDE00"
        assertEquals(128, SearchRequest(emoji.repeat(128), 5).query.codePointCount(0, 256))
        try {
            SearchRequest(emoji.repeat(129), 5)
            throw AssertionError("129 code points must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun countUsesOfficialOneToFiftyBounds() {
        SearchRequest("query", 1)
        SearchRequest("query", 50)
        try {
            SearchRequest("query", 51)
            throw AssertionError("count 51 must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            SearchRequest("query", 0)
            throw AssertionError("count 0 must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }
}
