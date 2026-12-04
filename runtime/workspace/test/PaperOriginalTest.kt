package com.mindtravel.reduction.runtime.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PaperOriginalTest {
    private val host = "https://arxiv" + ".org"

    @Test
    fun urlsKeepTheExistingScheme() {
        assertEquals(host, PaperOriginal.HOST)
        assertEquals("$host/abs/2401.00001", PaperOriginal.abstractUrl("2401.00001"))
        assertEquals("$host/pdf/2401.00001", PaperOriginal.pdfUrl("2401.00001"))
    }

    @Test
    fun identifyAcceptsOfficialAbstractAndPdfLinks() {
        assertEquals("2401.00001", PaperOriginal.identify(PaperOriginal.abstractUrl("2401.00001")))
        assertEquals("2401.00001", PaperOriginal.identify(PaperOriginal.pdfUrl("2401.00001")))
        assertEquals("2401.00001", PaperOriginal.identify(PaperOriginal.pdfUrl("2401.00001") + ".pdf"))
        assertEquals("2401.00001v2", PaperOriginal.identify("arXiv:2401.00001v2"))
    }

    @Test
    fun identifyRejectsJunk() {
        assertThrows(IllegalArgumentException::class.java) {
            PaperOriginal.identify("https://example.com/abs/2401.00001")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PaperOriginal.identify("not-an-arxiv-id")
        }
    }
}
