package com.mindtravel.reduction.platform.android.cards

import com.mindtravel.reduction.plugin.standard.cards.format.CardAssetIds
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * A card asset as the phone knows it: names, type, size and digest travel with the card,
 * but the bytes stay on the paired computer until the user explicitly asks for one.
 */
data class PhoneCardAsset(
    val id: String,
    val kind: Kind,
    val displayName: String,
    val mediaType: String,
    val size: Long,
    val sha256: String?,
    val state: State,
    val storeId: String? = null,
    val workspace: String? = null,
    val relativePath: String? = null
) {
    enum class Kind(val wire: String) {
        ATTACHMENT("attachment"), WORKSPACE_REF("workspace-ref");

        companion object {
            fun parse(value: String): Kind = entries.firstOrNull { it.wire == value } ?: WORKSPACE_REF
        }
    }

    enum class State(val wire: String) {
        AVAILABLE("available"), MISSING("missing"), STALE("stale");

        companion object {
            fun parse(value: String): State = entries.firstOrNull { it.wire == value } ?: STALE
        }
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("kind", kind.wire)
        .put("displayName", displayName).put("mediaType", mediaType).put("size", size).put("state", state.wire)
        .apply {
            if (sha256 != null) put("sha256", sha256)
            if (storeId != null) put("storeId", storeId)
            if (workspace != null) put("workspace", workspace)
            if (relativePath != null) put("relativePath", relativePath)
        }

    companion object {
        fun read(value: JSONObject): PhoneCardAsset = PhoneCardAsset(
            id = value.getString("id"),
            kind = Kind.parse(value.optString("kind")),
            displayName = value.optString("displayName", "资产"),
            mediaType = value.optString("mediaType", "application/octet-stream"),
            size = value.optLong("size", 0L),
            sha256 = value.optString("sha256").takeIf { it.isNotEmpty() },
            state = State.parse(value.optString("state")),
            storeId = value.optString("storeId").takeIf { it.isNotEmpty() },
            workspace = value.optString("workspace").takeIf { it.isNotEmpty() },
            relativePath = value.optString("relativePath").takeIf { it.isNotEmpty() }
        )
    }
}

/** The metadata-only list the phone keeps for one card. */
class PhoneCardAssetManifest(assets: Iterable<PhoneCardAsset> = emptyList()) {
    private val entries = LinkedHashMap<String, PhoneCardAsset>()

    init {
        assets.forEach { put(it) }
    }

    fun put(asset: PhoneCardAsset) { entries[asset.id] = asset }

    fun resolve(id: String): PhoneCardAsset? = entries[id]

    fun byStoreId(storeId: String): PhoneCardAsset? =
        entries.values.firstOrNull { it.kind == PhoneCardAsset.Kind.ATTACHMENT && it.storeId == storeId }

    fun assets(): List<PhoneCardAsset> = entries.values.toList()

    fun toJson(): JSONObject =
        JSONObject().put("schema", SCHEMA).put("assets", JSONArray(assets().map(PhoneCardAsset::toJson)))

    override fun toString(): String = toJson().toString()

    companion object {
        const val SCHEMA = 1

        fun parse(text: String): PhoneCardAssetManifest {
            val value = JSONObject(text)
            val rows = value.optJSONArray("assets") ?: JSONArray()
            return PhoneCardAssetManifest(List(rows.length()) { PhoneCardAsset.read(rows.getJSONObject(it)) })
        }
    }
}

/** A rendered card body plus the metadata the phone used to build it. */
data class PresentedCard(
    val source: String,
    val manifest: PhoneCardAssetManifest,
    val attachmentCount: Int,
    val workspaceCount: Int,
    val summary: String?
)

/** The answer to an explicit "download this attachment" tap. */
data class PhoneAssetDownload(val status: String, val assetId: String, val displayName: String?, val reason: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("status", status).put("assetId", assetId).apply {
        displayName?.let { put("displayName", it) }
        reason?.let { put("reason", it) }
    }

    companion object {
        const val DOWNLOADED = "downloaded"
        const val UNSUPPORTED = "unsupported"
        const val MISSING = "missing"
    }
}

object PhoneCardAssets {
    const val ATTACHMENT_SUFFIX = "· 在电脑上打开"
    const val WORKSPACE_LABEL = "此文件在当前电脑的工作区"

    private val inert = "template,script,style,title,textarea,noscript,iframe,noembed,noframes,plaintext,xmp,select"

    /**
     * Builds the phone's asset list from what the personal library already carries: the card's
     * attachment references (name, type, digest) and the asset IDs authored into the body.
     * Bytes are never read here.
     */
    fun derive(
        attachments: List<AttachmentRef>,
        document: String,
        sizes: Map<String, Long> = emptyMap(),
        available: Set<String> = emptySet()
    ): PhoneCardAssetManifest {
        val manifest = PhoneCardAssetManifest()
        val known = mutableSetOf<String>()
        for (ref in attachments) {
            val storeId = ref.id.value
            val id = assetId(storeId)
            known += id
            manifest.put(
                PhoneCardAsset(
                    id = id,
                    kind = PhoneCardAsset.Kind.ATTACHMENT,
                    displayName = ref.filename,
                    mediaType = ref.mediaType,
                    size = sizes[storeId] ?: 0L,
                    sha256 = ref.content.value,
                    state = if (storeId in available) PhoneCardAsset.State.AVAILABLE else PhoneCardAsset.State.STALE,
                    storeId = storeId
                )
            )
        }
        if (document.isNotBlank()) {
            val doc = parse(document)
            for (element in doc.select("[data-asset],[data-attachment]")) {
                if (element.closest(inert) != null) continue
                val assetId = element.attr("data-asset").takeIf { it.isNotBlank() }
                if (assetId != null && assetId in known) continue
                val storeId = element.attr("data-attachment").removePrefix("media:").takeIf { it.isNotBlank() }
                if (assetId == null && storeId == null) continue
                val displayName = element.text().trim().ifBlank { element.attr("alt").trim() }
                    .ifBlank { storeId?.let { "附件 $it" } ?: "工作区文件" }
                if (storeId != null && manifest.byStoreId(storeId) == null) {
                    val id = assetId ?: assetId(storeId)
                    known += id
                    manifest.put(
                        PhoneCardAsset(
                            id = id,
                            kind = PhoneCardAsset.Kind.ATTACHMENT,
                            displayName = displayName,
                            mediaType = "application/octet-stream",
                            size = 0L,
                            sha256 = null,
                            state = PhoneCardAsset.State.MISSING,
                            storeId = storeId
                        )
                    )
                } else if (assetId != null) {
                    known += assetId
                    manifest.put(
                        PhoneCardAsset(
                            id = assetId,
                            kind = PhoneCardAsset.Kind.WORKSPACE_REF,
                            displayName = displayName,
                            mediaType = "application/octet-stream",
                            size = 0L,
                            sha256 = null,
                            state = PhoneCardAsset.State.STALE
                        )
                    )
                }
            }
        }
        return manifest
    }

    /**
     * Rewrites a card body for phone reading. Remote attachments and workspace references become
     * inert placeholders, so the WebView never asks the personal library or the computer for bytes.
     * Only assets passed in [available] (files explicitly downloaded to a temporary directory) keep
     * an openable address.
     */
    fun present(
        attachments: List<AttachmentRef>,
        document: String,
        sizes: Map<String, Long> = emptyMap(),
        available: Set<String> = emptySet(),
        manifest: PhoneCardAssetManifest = derive(attachments, document, sizes, available),
        openUrl: (PhoneCardAsset) -> String? = { null }
    ): PresentedCard {
        val doc = parse(document)
        var attachmentCount = 0
        var workspaceCount = 0
        for (element in doc.select("[data-asset],[data-attachment]").toList()) {
            if (element.closest(inert) != null) continue
            val assetId = element.attr("data-asset").takeIf { it.isNotBlank() }
            val storeId = element.attr("data-attachment").removePrefix("media:").takeIf { it.isNotBlank() }
            val asset = assetId?.let(manifest::resolve)
                ?: storeId?.let(manifest::byStoreId)
                ?: assetId?.let { workspaceReference(it, element) }
                ?: continue
            when (asset.kind) {
                PhoneCardAsset.Kind.WORKSPACE_REF -> {
                    workspaceCount++
                    replaceWithPlaceholder(element, asset, "文件：${asset.displayName} · $WORKSPACE_LABEL", "workspace")
                }
                PhoneCardAsset.Kind.ATTACHMENT -> {
                    attachmentCount++
                    val openable = asset.storeId != null && asset.storeId in available
                    val url = if (openable) openUrl(asset) else null
                    if (url != null) {
                        element.removeAttr("data-asset")
                        element.removeAttr("data-attachment")
                        element.attr("data-phone-asset", "available")
                        if (element.tagName() == "a") {
                            element.attr("href", url)
                            if (!element.hasAttr("download")) element.attr("download", asset.displayName)
                        } else {
                            element.attr("src", url)
                        }
                    } else {
                        replaceWithPlaceholder(element, asset, "附件：${asset.displayName} $ATTACHMENT_SUFFIX", "attachment")
                    }
                }
            }
        }
        val summary = if (attachmentCount > 0) "$attachmentCount 个附件 $ATTACHMENT_SUFFIX" else null
        if (summary != null) {
            doc.body().prependElement("div").apply {
                addClass("phone-asset-summary")
                attr("data-phone-asset-summary", "")
                attr("data-asset-count", attachmentCount.toString())
                text(summary)
            }
        }
        doc.outputSettings().prettyPrint(false)
        return PresentedCard(doc.outerHtml(), manifest, attachmentCount, workspaceCount, summary)
    }

    /**
     * The paired backend exposes whole-library catalog/parts routes only. There is no single-original
     * read, so an explicit download reports that instead of pretending to have fetched bytes.
     */
    fun download(attachments: List<AttachmentRef>, assetId: String): PhoneAssetDownload {
        val ref = attachments.firstOrNull {
            it.id.value == assetId || assetId(it.id.value) == assetId
        }
        return if (ref == null) {
            PhoneAssetDownload(PhoneAssetDownload.MISSING, assetId, null, "卡片没有这个附件")
        } else {
            PhoneAssetDownload(
                PhoneAssetDownload.UNSUPPORTED, assetId, ref.filename,
                "当前配对协议没有单文件读取接口，无法只拉取一个附件"
            )
        }
    }

    private fun assetId(storeId: String): String =
        runCatching { CardAssetIds.forStore(storeId) }.getOrElse { "a_$storeId" }

    private fun workspaceReference(id: String, element: Element) = PhoneCardAsset(
        id = id,
        kind = PhoneCardAsset.Kind.WORKSPACE_REF,
        displayName = element.text().trim().ifBlank { element.attr("alt").trim() }.ifBlank { "工作区文件" },
        mediaType = "application/octet-stream",
        size = 0L,
        sha256 = null,
        state = PhoneCardAsset.State.STALE
    )

    private fun replaceWithPlaceholder(element: Element, asset: PhoneCardAsset, text: String, kind: String) {
        val placeholder = element.ownerDocument()!!.createElement("span")
        placeholder.addClass("phone-asset-placeholder")
        placeholder.attr("data-phone-asset", kind)
        placeholder.attr("data-asset-id", asset.id)
        placeholder.attr("title", if (kind == "workspace") WORKSPACE_LABEL else "在电脑上打开")
        placeholder.text(text)
        element.replaceWith(placeholder)
    }

    private fun parse(document: String): Document =
        Jsoup.parse(document).apply { outputSettings().prettyPrint(false) }
}
