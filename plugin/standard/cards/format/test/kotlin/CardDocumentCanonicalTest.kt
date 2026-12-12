package com.mindtravel.reduction.plugin.standard.cards.format

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardDocumentCanonicalTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test fun markdownBecomesHtmlAndLegacyMediaGetsAnAssetIdentity() {
        val source = "![](media:$id)"
        val migrated = CardDocument.canonicalStored(source)
        assertTrue(migrated.startsWith("<!doctype html>"))
        assertTrue(migrated.contains("data-asset=\"a_$id\""))
        assertFalse(migrated.contains("data-attachment"))
        assertEquals(migrated, CardDocument.canonicalStored(migrated))
    }

    @Test fun legacyMediaMirrorIsReplacedByTheAssetIdentity() {
        val source = "<!doctype html><html><body><p><a data-attachment=\"media:$id\">原件</a></p></body></html>"
        val migrated = CardDocument.canonicalStored(source)
        assertTrue(migrated.contains("data-asset=\"a_$id\""))
        assertFalse(migrated.contains("data-attachment"))
        assertEquals(migrated, CardDocument.canonicalStored(migrated))
    }

    @Test fun cardsWithoutLegacyReferencesKeepTheirExactBytes() {
        val source = "<!doctype html><html><body><p>正文</p></body></html>"
        assertEquals(source, CardDocument.canonicalStored(source))
    }

    @Test fun missingLegacyMediaDoesNotInventAnAsset() {
        val source = "<!doctype html><html><body><p><a data-attachment=\"media:missing\">原件</a></p></body></html>"
        assertEquals(source, CardDocument.canonicalStored(source))
    }
}
