package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class CardAssetExportMode(val wire: String) { PORTABLE("portable"), LINKED("linked") }

class CardAssetMissingException(val assetIds: List<String>) :
    IllegalArgumentException("资产缺失：" + assetIds.joinToString("、"))

data class CardAssetExportFile(
    val assetId: String,
    val path: String,
    val name: String,
    val mediaType: String,
    val bytes: ByteArray
)

data class CardAssetExportPlan(
    val mode: CardAssetExportMode,
    val body: String,
    val manifest: JSONObject,
    val files: List<CardAssetExportFile>
)

/**
 * Exports a CARD body using its asset manifest.
 *
 * Portable exports copy every referenced asset into the archive and rewrite resource attributes
 * to archive-relative links. Linked exports leave the body alone, copy nothing, and mark workspace
 * references as non-portable in the manifest. Both modes revalidate first and list missing assets.
 */
object CardAssetExport {
    private val windowsReserved = Regex("(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])", RegexOption.IGNORE_CASE)
    private val windowsSpecial = Regex("[<>:\"|?*\\u0000-\\u001f]")

    fun referencedAssetIds(body: String): List<String> {
        val doc = Jsoup.parse(body)
        return doc.select("[data-asset]").map { it.attr("data-asset") }.filter(String::isNotEmpty).distinct()
    }

    fun revalidate(body: String, manifest: CardAssetManifest): List<CardAsset> {
        val ids = referencedAssetIds(body)
        val missing = ids.filter { id ->
            val asset = manifest.resolve(id)
            asset == null || asset.state == CardAsset.State.MISSING
        }
        if (missing.isNotEmpty()) throw CardAssetMissingException(missing)
        return ids.map(manifest::require)
    }

    fun portable(
        body: String,
        manifest: CardAssetManifest,
        open: (CardAsset) -> InputStream?
    ): CardAssetExportPlan {
        val assets = revalidate(body, manifest)
        val paths = LinkedHashMap<String, String>()
        val files = mutableListOf<CardAssetExportFile>()
        val missing = mutableListOf<String>()
        for (asset in assets) {
            val bytes = try {
                open(asset)?.use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
            if (bytes == null) {
                missing += asset.id
                continue
            }
            val folder = if (asset.kind == CardAsset.Kind.WORKSPACE_REF) "assets" else "attachments"
            val path = "$folder/${asset.id}/${portableName(asset.displayName)}"
            paths[asset.id] = path
            files += CardAssetExportFile(asset.id, path, asset.displayName, asset.mediaType, bytes)
        }
        if (missing.isNotEmpty()) throw CardAssetMissingException(missing)
        val bodyWithLinks = rewrite(body, paths)
        return CardAssetExportPlan(CardAssetExportMode.PORTABLE, bodyWithLinks,
            manifestJson(assets, CardAssetExportMode.PORTABLE, paths), files)
    }

    fun linked(body: String, manifest: CardAssetManifest): CardAssetExportPlan {
        val assets = revalidate(body, manifest)
        return CardAssetExportPlan(CardAssetExportMode.LINKED, body,
            manifestJson(assets, CardAssetExportMode.LINKED, emptyMap()), emptyList())
    }

    private fun rewrite(body: String, paths: Map<String, String>): String {
        val full = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE).containsMatchIn(body)
        val doc = Jsoup.parse(body).apply { outputSettings().prettyPrint(false) }
        for (element in doc.select("[data-asset]")) {
            val path = paths[element.attr("data-asset")] ?: continue
            assignLink(element, path)
            element.removeAttr("data-asset")
            element.removeAttr("data-attachment")
        }
        return when {
            full -> doc.outerHtml()
            body.isBlank() -> doc.body().html()
            else -> doc.body().html()
        }
    }

    private fun assignLink(element: Element, path: String) {
        if (element.normalName() == "a") element.attr("href", path) else element.attr("src", path)
    }

    private fun manifestJson(
        assets: List<CardAsset>,
        mode: CardAssetExportMode,
        paths: Map<String, String>
    ): JSONObject {
        val rows = JSONArray()
        for (asset in assets) {
            val row = JSONObject().put("id", asset.id).put("kind", asset.kind.wire)
                .put("displayName", asset.displayName).put("mediaType", asset.mediaType)
                .put("size", asset.size).put("state", asset.state.wire)
                .put("portable", mode == CardAssetExportMode.PORTABLE || asset.kind == CardAsset.Kind.ATTACHMENT)
            if (asset.sha256 != null) row.put("sha256", asset.sha256)
            if (asset.workspace != null) row.put("workspace", asset.workspace)
            if (asset.relativePath != null) row.put("relativePath", asset.relativePath)
            if (asset.storeId != null) row.put("storeId", asset.storeId)
            paths[asset.id]?.let { row.put("path", it) }
            rows.put(row)
        }
        return JSONObject().put("schema", CardAssetManifest.SCHEMA).put("mode", mode.wire).put("assets", rows)
    }

    private fun portableName(raw: String): String {
        // A display name is one path segment: separators and dot-only names cannot leave the asset's folder.
        val leaf = raw.replace(windowsSpecial, "_").replace('/', '_').replace('\\', '_').trimEnd(' ', '.')
            .ifEmpty { "asset" }
        return if (windowsReserved.matches(leaf.substringBefore('.').trimEnd())) "_$leaf" else leaf
    }

    fun writeArchive(documentName: String, document: InputStream, plan: CardAssetExportPlan, output: OutputStream) {
        ZipOutputStream(output).use { archive ->
            archive.putNextEntry(ZipEntry(documentName))
            document.copyTo(archive)
            archive.closeEntry()
            for (file in plan.files) {
                archive.putNextEntry(ZipEntry(file.path))
                archive.write(file.bytes)
                archive.closeEntry()
            }
            archive.putNextEntry(ZipEntry("manifest.json"))
            archive.write(plan.manifest.toString().toByteArray(Charsets.UTF_8))
            archive.closeEntry()
        }
    }
}
