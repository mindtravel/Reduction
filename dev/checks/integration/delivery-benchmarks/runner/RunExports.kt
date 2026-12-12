package com.mindtravel.reduction.checks.deliverybenchmarks

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The one exporter for benchmark evidence. It renders each produced card to PDF and publishes a
 * zip that holds only the PDF and the verdict — cards themselves never leave the run directory.
 */
internal object RunExports {
    private val browsers = listOf(
        "/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser",
        "/mnt/c/Program Files/Google/Chrome/Application/chrome.exe",
        "/mnt/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
    ).map(::File)

    /** Renders every card of [caseDir] into delivery/pdf and returns the rendered files. */
    fun renderCards(caseDir: File, label: String): List<File> {
        val delivery = File(caseDir, "delivery")
        val cardsFile = File(delivery, "cards.json")
        if (!cardsFile.isFile) return emptyList()
        val cards = org.json.JSONArray(cardsFile.readText())
        if (cards.length() == 0) return emptyList()
        val browser = browsers.firstOrNull { it.isFile } ?: run {
            println("[$label] no browser found; PDF rendering skipped")
            return emptyList()
        }
        val pdfDir = File(delivery, "pdf").apply { mkdirs() }
        val htmlDir = File(pdfDir, "html").apply { mkdirs() }
        val rendered = mutableListOf<File>()
        for (index in 0 until cards.length()) {
            val card = cards.getJSONObject(index)
            val title = card.optString("title").ifBlank { "card" }
            val base = "%02d-%s".format(index + 1, title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-').take(60).ifBlank { "card" })
            val html = File(htmlDir, base + ".html").apply { writeText(card.optString("document")) }
            val pdf = File(pdfDir, base + ".pdf")
            val done = runCatching {
                val process = ProcessBuilder(browser.absolutePath, "--headless=new", "--disable-gpu", "--no-sandbox",
                    "--no-pdf-header-footer", "--print-to-pdf=" + pdf.absolutePath, html.toURI().toURL().toString())
                    .redirectErrorStream(true).start()
                process.waitFor(90, TimeUnit.SECONDS)
            }.getOrDefault(false)
            if (done && pdf.isFile) rendered.add(pdf) else println("[$label] PDF rendering failed for $title")
        }
        return rendered
    }

    /** Writes the case zip with PDFs and verdict only; no card source is exposed. */
    fun publish(caseDir: File, label: String) {
        val pdfs = renderCards(caseDir, label)
        val delivery = File(caseDir, "delivery")
        val verdict = File(caseDir, "verdict.md")
        if (pdfs.isEmpty() && !verdict.isFile) return
        val zip = File(delivery, "$label-pdf.zip")
        zip.parentFile.mkdirs()
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (pdf in pdfs) {
                out.putNextEntry(ZipEntry(pdf.name))
                pdf.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
            if (verdict.isFile) {
                out.putNextEntry(ZipEntry("verdict.md"))
                verdict.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        println("[$label] published ${zip.relativeTo(caseDir.parentFile.parentFile.parentFile.parentFile)} (${pdfs.size} PDF)")
    }

    /** Publishes every case that has a verdict under [runDir]; used by the Gradle export task. */
    fun publishRun(runDir: File) {
        runDir.listFiles { file -> file.isDirectory }?.sortedBy { it.name }?.forEach { caseDir ->
            if (File(caseDir, "verdict.md").isFile) publish(caseDir, caseDir.name)
        }
    }
}
