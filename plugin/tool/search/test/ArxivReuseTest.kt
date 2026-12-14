package com.mindtravel.reduction.plugin.tool.search.research

import com.mindtravel.reduction.runtime.api.materials.*
import org.junit.Assert.*
import org.junit.Test

class ArxivReuseTest {
    @Test fun downloadsOnlyAbsentVersions() {
        val version = "1706.03762v7"
        val bytes = "%PDF-fixture".toByteArray()
        val hash = BlobHash.of(bytes)
        val ref = AttachmentRef(AttachmentId("a".repeat(32)), "original.pdf", "application/pdf", hash)
        val source = """<section data-pdf-group="g" data-arxiv-id="$version" data-arxiv-sha256="${hash.value}">
          <p data-pdf-version><a data-asset="a_${ref.id.value}">英文原件</a></p></section>"""
        val paper = Card(CardId("test"), "arXiv $version","论文精读",source,attachments=listOf(ref))
        var downloads = 0
        var opens = 0
        fun request(card: Card?, content: ByteArray=bytes) = ArxivPaper.forReader(version, {
            assertEquals("论文精读/arXiv $version", it)
            card
        }, {
            assertEquals(ref.id,it)
            opens++
            content.inputStream()
        }) { downloads++; bytes }
        assertEquals(paper.id, request(paper).existing)
        assertEquals(1,opens)
        for(invalid in listOf(paper.copy(document="普通卡"),paper.copy(attachments=emptyList()),
            paper.copy(document=source.replace(version,"1706.03762v6")),
            paper.copy(document=source.replace(hash.value,"b".repeat(64))),
            paper.copy(document=source.replace(ref.id.value,"b".repeat(32))))) {
            assertThrows(IllegalStateException::class.java){request(invalid)}
        }
        assertEquals(1,opens)
        assertThrows(IllegalStateException::class.java){request(paper,"%PDF-damaged".toByteArray())}
        assertEquals(0,downloads)
        assertArrayEquals(bytes,request(null).bytes)
        assertEquals(1,downloads)
    }
}
