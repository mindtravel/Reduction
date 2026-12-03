package com.mindtravel.reduction.platform.android.cards

import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCardAssetsTest {
    private val firstId = "0123456789abcdef0123456789abcdef"
    private val secondId = "fedcba9876543210fedcba9876543210"

    private fun ref(id: String, filename: String, mediaType: String) =
        AttachmentRef(AttachmentId(id), filename, mediaType, BlobHash(hash(id)))

    private fun hash(id: String) = id.padEnd(64, '0').take(64)

    private fun document() = """
        <!doctype html><html><body>
        <figure><a href="media:$firstId" data-asset="a_$firstId" data-attachment="media:$firstId">季度报告.pdf</a>
        <figcaption>季度报告.pdf</figcaption></figure>
        <figure><img src="media:$secondId" data-asset="a_$secondId" data-attachment="media:$secondId" alt="现场照片.jpg"></figure>
        </body></html>
    """.trimIndent()

    private fun attachments() = listOf(
        ref(firstId, "季度报告.pdf", "application/pdf"),
        ref(secondId, "现场照片.jpg", "image/jpeg")
    )

    @Test fun attachmentAssetsBecomePlaceholdersAndNeverPointAtBytes() {
        val presented = PhoneCardAssets.present(attachments(), document(), sizes = mapOf(firstId to 2048L))

        assertEquals(2, presented.attachmentCount)
        assertEquals("2 个附件 · 在电脑上打开", presented.summary)
        assertTrue(presented.source.contains("2 个附件 · 在电脑上打开"))
        assertTrue(presented.source.contains("data-phone-asset=\"attachment\""))
        assertFalse(presented.source.contains("data-attachment="))
        assertFalse(presented.source.contains("media:$firstId"))
        assertFalse(presented.source.contains("media:$secondId"))
        assertFalse(
            Regex("""(?:href|src)\s*=\s*["'][^"']*(?:card-media|media:)""").containsMatchIn(presented.source)
        )

        val asset = presented.manifest.resolve("a_$firstId")!!
        assertEquals(PhoneCardAsset.Kind.ATTACHMENT, asset.kind)
        assertEquals("季度报告.pdf", asset.displayName)
        assertEquals("application/pdf", asset.mediaType)
        assertEquals(2048L, asset.size)
        assertEquals(hash(firstId), asset.sha256)
        assertEquals(PhoneCardAsset.State.STALE, asset.state)
    }

    @Test fun workspaceReferenceIsNamedButNotOpenable() {
        val source = """<!doctype html><html><body><p><a data-asset="a_workspace-report" href="file:///C:/work/report.xlsx">季度报告.xlsx</a></p></body></html>"""
        val presented = PhoneCardAssets.present(emptyList(), source)

        assertEquals(1, presented.workspaceCount)
        assertEquals(0, presented.attachmentCount)
        val asset = presented.manifest.resolve("a_workspace-report")!!
        assertEquals(PhoneCardAsset.Kind.WORKSPACE_REF, asset.kind)
        assertEquals("季度报告.xlsx", asset.displayName)
        assertEquals(PhoneCardAsset.State.STALE, asset.state)
        assertTrue(presented.source.contains(PhoneCardAssets.WORKSPACE_LABEL))
        assertTrue(presented.source.contains("季度报告.xlsx"))
        assertFalse(presented.source.contains("file:///"))
        assertFalse(presented.source.contains("href="))
    }

    @Test fun explicitDownloadReportsUnsupportedProtocolInsteadOfFakingBytes() {
        val unsupported = PhoneCardAssets.download(attachments(), "a_$firstId")
        assertEquals(PhoneAssetDownload.UNSUPPORTED, unsupported.status)
        assertEquals("季度报告.pdf", unsupported.displayName)
        assertNotNull(unsupported.reason)
        assertTrue(unsupported.reason!!.contains("单文件"))

        val missing = PhoneCardAssets.download(attachments(), "a_ffffffffffffffffffffffffffffffff")
        assertEquals(PhoneAssetDownload.MISSING, missing.status)
        assertEquals(null, missing.displayName)
    }

    @Test fun readsTheDesktopAssetManifestMetadataWithoutBytes() {
        val manifest = PhoneCardAssetManifest.parse(
            """
            {"schema":1,"assets":[
              {"id":"a_$firstId","kind":"attachment","displayName":"季度报告.pdf",
               "mediaType":"application/pdf","size":2048,"state":"available",
               "sha256":"${hash(firstId)}","storeId":"$firstId"},
              {"id":"a_ws","kind":"workspace-ref","displayName":"笔记.md",
               "mediaType":"text/markdown","size":12,"state":"stale",
               "workspace":"ws-1","relativePath":"notes/笔记.md"}
            ]}
            """.trimIndent()
        )

        val attachment = manifest.resolve("a_$firstId")!!
        assertEquals(2048L, attachment.size)
        assertEquals(PhoneCardAsset.State.AVAILABLE, attachment.state)
        assertEquals(hash(firstId), attachment.sha256)
        val workspace = manifest.resolve("a_ws")!!
        assertEquals("ws-1", workspace.workspace)
        assertEquals("notes/笔记.md", workspace.relativePath)

        // The metadata may say available, but without a downloaded temporary file the phone still
        // shows a placeholder rather than pointing at the personal library.
        val presented = PhoneCardAssets.present(attachments(), document(), manifest = manifest)
        assertTrue(presented.source.contains(PhoneCardAssets.ATTACHMENT_SUFFIX))
        assertFalse(presented.source.contains("media:$firstId"))
    }

    @Test fun onlyExplicitlyDownloadedAssetsKeepAnAddress() {
        val presented = PhoneCardAssets.present(
            attachments(), document(), available = setOf(firstId), openUrl = { "file/${it.storeId}" }
        )

        assertTrue(presented.source.contains("file/$firstId"))
        assertTrue(presented.source.contains("data-phone-asset=\"available\""))
        assertFalse(presented.source.contains("附件：季度报告.pdf · 在电脑上打开"))
        // The undownloaded asset is still an inert placeholder.
        assertTrue(presented.source.contains("附件：现场照片.jpg · 在电脑上打开"))
    }
}
