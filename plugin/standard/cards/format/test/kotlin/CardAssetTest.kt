package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.card.CardAssetWorkspace
import com.mindtravel.reduction.runtime.api.card.CardAssetWorkspaceResolution
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files

class CardAssetTest {
    private val storeId = "0123456789abcdef0123456789abcdef"
    private val sha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private fun attachment(name: String = "原件.txt", id: String = storeId) =
        JSONObject().put("id", id).put("name", name).put("type", "text/plain")

    private fun generated(file: JSONObject): String =
        CardComponents.apply(JSONObject().put("source", "").put("change",
            JSONObject().put("type", "attachment").put("attachment", file))).getString("source")

    @Test fun newComponentsCarryAnOpaqueAssetIdAndKeepLegacyMediaParsing() {
        val source = generated(attachment())
        val link = Jsoup.parse(source).selectFirst("a")!!
        assertEquals(CardAssetIds.fromLegacyMedia(storeId), link.attr("data-asset"))
        assertEquals("media:$storeId", link.attr("data-attachment"))
        val directory = CardComponents.apply(JSONObject().put("source", source)).getJSONArray("blocks").getJSONObject(0)
        assertEquals(CardAssetIds.fromLegacyMedia(storeId), directory.getString("asset"))
        assertEquals(storeId, directory.getString("storeId"))

        val legacy = "<!doctype html><html><body><figure><img data-attachment=\"media:$storeId\"></figure></body></html>"
        assertEquals(storeId, CardComponents.apply(JSONObject().put("source", legacy))
            .getJSONArray("blocks").getJSONObject(0).getString("media"))
        val asset = CardAsset.fromLegacyAttachment(storeId, "原件.txt", "text/plain", 0, sha)
        assertEquals(CardAssetIds.fromLegacyMedia(storeId), asset.id)
        assertEquals(storeId, asset.storeId)
        assertEquals(CardAsset.Kind.ATTACHMENT, asset.kind)
    }

    @Test fun manifestRoundTripsBothKindsAndMapsLegacyIdsOneToOne() {
        val workspace = CardAsset.workspace("ws-1", "notes/report.txt", "报告.txt", "text/plain", 12, sha)
        val attachment = CardAsset.fromLegacyAttachment(storeId, "原件.txt", "text/plain", 0, sha)
        val manifest = CardAssetManifest(listOf(workspace, attachment))
        val parsed = CardAssetManifest.parse(manifest.toString())
        assertEquals(2, parsed.assets().size)
        assertEquals(CardAsset.Kind.WORKSPACE_REF, parsed.require(workspace.id).kind)
        assertEquals("notes/report.txt", parsed.require(workspace.id).relativePath)
        assertEquals(storeId, parsed.byStoreId(storeId)?.storeId)
        assertEquals(CardAsset.State.AVAILABLE, parsed.require(attachment.id).state)
        assertEquals(storeId, CardAssetIds.storeId(attachment.id))

        val roundTrip = CardAsset.read(JSONObject(workspace.toJson().toString()))
        assertEquals(workspace, roundTrip)
    }

    @Test fun attachmentAssetsReuseTheStoreIdForTheSameContent() {
        val manifest = CardAssetManifest()
        val first = manifest.attach("first", "一.txt", "text/plain", 0, sha)
        val second = manifest.attach("second", "二.txt", "text/plain", 0, sha)
        assertEquals(first.storeId, second.storeId)
        assertEquals(1, manifest.assets().size)
        assertEquals(1, manifest.bySha256(sha).size)
        assertEquals(1, manifest.referenceCount(first.storeId!!))
    }

    @Test fun workspacePathsAreNormalisedAndUnsafeFormsAreRejected() {
        assertEquals("notes/report.txt", CardAssetPaths.normalize("notes\\report.txt"))
        assertEquals("a/b/c", CardAssetPaths.normalize("./a//b/./c"))
        for (raw in listOf(
            "../escape.txt", "notes/../../escape.txt", "/absolute.txt", "\\absolute.txt",
            "C:\\windows.txt", "C:/windows.txt", "//server/share.txt", "CON", "notes/con.txt",
            "AUX.txt", "COM1.log", "LPT9.txt", "bad:name.txt", "bad?.txt"
        )) {
            assertThrows("应拒绝路径：$raw", IllegalArgumentException::class.java) { CardAssetPaths.normalize(raw) }
        }
    }

    @Test fun symbolicLinksThatLeaveTheWorkspaceAreRejected() {
        val root = Files.createTempDirectory("card-asset-root-").toFile()
        val outside = Files.createTempDirectory("card-asset-outside-").toFile()
        try {
            File(root, "inside.txt").writeText("inside")
            Files.createDirectories(root.toPath().resolve("sub"))
            File(root, "sub/ok.txt").writeText("ok")
            File(outside, "secret.txt").writeText("secret")
            Files.createSymbolicLink(root.toPath().resolve("escape"), outside.toPath())

            assertEquals("ok", (CardAssetPaths.resolve(root, "sub/ok.txt") as CardAssetPaths.Resolution.Available).file.readText())
            assertTrue(CardAssetPaths.resolve(root, "missing.txt") is CardAssetPaths.Resolution.Missing)
            val escaped = assertThrows(IllegalArgumentException::class.java) {
                CardAssetPaths.resolve(root, "escape/secret.txt")
            }
            assertTrue(escaped.message.orEmpty().contains("符号链接"))
            assertThrows(IllegalArgumentException::class.java) { CardAssetPaths.open(root, "escape/secret.txt") }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test fun workspaceAvailabilityIsUnknownWithoutAHostImplementation() {
        val workspace = CardAsset.workspace("ws-1", "notes.txt", "notes.txt", "text/plain", 4, sha)
        assertEquals(CardAssetWorkspaceResolution.Unknown, workspace.availability(null))
        val resolver = object : CardAssetWorkspace {
            override fun resolve(workspaceId: String, relativePath: String) =
                if (workspaceId == "ws-1" && relativePath == "notes.txt")
                    CardAssetWorkspaceResolution.Available("reduction-workspace://ws-1/notes.txt")
                else CardAssetWorkspaceResolution.Missing
            override fun open(workspaceId: String, relativePath: String): InputStream? = null
        }
        assertEquals(CardAssetWorkspaceResolution.Available("reduction-workspace://ws-1/notes.txt"),
            workspace.availability(resolver))
    }
}
