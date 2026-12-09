package com.mindtravel.reduction.app.desktophost.http

import org.junit.Assert.assertEquals
import org.junit.Test

class CardMediaContentTypeTest {
    @Test fun onlyDisplayableMediaKeepsItsType() {
        assertEquals("image/png", cardMediaContentType("PNG"))
        assertEquals("image/svg+xml", cardMediaContentType("svg"))
        assertEquals("audio/webm", cardMediaContentType("webm"))
        assertEquals("application/pdf", cardMediaContentType("pdf"))
    }

    @Test fun executableDocumentsAreOpaqueDownloads() {
        for (extension in listOf("html", "htm", "js", "mjs", "xml", "xhtml", "json", "css", ""))
            assertEquals("application/octet-stream", cardMediaContentType(extension))
    }
}
