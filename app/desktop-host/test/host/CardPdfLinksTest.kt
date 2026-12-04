package com.mindtravel.reduction.app.desktophost.host

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files

class CardPdfLinksTest {
    @Test fun packagedPdfLinksUseTheArchiveRelativeOriginalPath() {
        val python = listOf("python3", "python").firstOrNull { command ->
            runCatching { ProcessBuilder(command, "--version").redirectErrorStream(true).start().waitFor() == 0 }
                .getOrDefault(false)
        }
        assumeTrue("Python is required for the desktop CARD worker", python != null)
        val worker = listOf(File("card/files.py"), File("app/desktop-host/card/files.py")).first { it.isFile }
        val directory = Files.createTempDirectory("card-pdf-links-").toFile()
        val relative = "attachments/${"a".repeat(32)}/同名 报告.pdf"
        try {
            val pdf = File(directory, "card.pdf")
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(200f, 100f))
                document.addPage(page)
                page.annotations.addAll(listOf(link("file:///tmp/staging/$relative"),
                    link("https://example.test/report.pdf")))
                document.save(pdf)
            }
            val script = "import runpy,sys\n" +
                "runpy.run_path(sys.argv[1])['rewrite_pdf_links'](sys.argv[2], sys.argv[3:])\n"
            val process = ProcessBuilder(listOf(python!!, "-c", script, worker.absolutePath, pdf.absolutePath, relative))
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())

            Loader.loadPDF(pdf).use { document ->
                val uris = document.getPage(0).annotations.map { (it as PDAnnotationLink).action }
                    .filterIsInstance<PDActionURI>().map { it.uri }
                assertTrue(uris.toString(), "https://example.test/report.pdf" in uris)
                val archive = uris.single { it != "https://example.test/report.pdf" }
                assertTrue(archive, !archive.startsWith("file:") && !archive.startsWith("/"))
                assertEquals(relative, URLDecoder.decode(archive, Charsets.UTF_8))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun link(uri: String): PDAnnotationLink = PDAnnotationLink().apply {
        rectangle = PDRectangle(10f, 10f, 80f, 12f)
        action = PDActionURI().apply { this.uri = uri }
    }
}
