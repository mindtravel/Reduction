package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.card.CardAssetWorkspace
import com.mindtravel.reduction.runtime.api.card.CardAssetWorkspaceResolution
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID

/** A stable, program-generated identity for one attachment or workspace reference on a card. */
data class CardAsset(
    val id: String,
    val kind: Kind,
    val workspace: String? = null,
    val relativePath: String? = null,
    val storeId: String? = null,
    val displayName: String,
    val mediaType: String,
    val size: Long,
    val sha256: String? = null,
    val state: State = State.AVAILABLE,
    val pinnedAt: Long? = null
) {
    enum class Kind(val wire: String) {
        WORKSPACE_REF("workspace-ref"), ATTACHMENT("attachment");

        companion object {
            fun parse(value: String): Kind = entries.singleOrNull { it.wire == value }
                ?: throw IllegalArgumentException("未知资产类型：$value")
        }
    }

    enum class State(val wire: String) {
        AVAILABLE("available"), MISSING("missing"), STALE("stale");

        companion object {
            fun parse(value: String): State = entries.singleOrNull { it.wire == value }
                ?: throw IllegalArgumentException("未知资产状态：$value")
        }
    }

    init {
        CardAssetIds.requireValid(id)
        require(displayName.isNotBlank() && displayName.none(Char::isISOControl)) { "资产名称无效" }
        require(mediaType.isNotBlank() && mediaType.none(Char::isISOControl)) { "资产类型无效" }
        require(size >= 0) { "资产大小无效" }
        when (kind) {
            Kind.WORKSPACE_REF -> {
                require(!workspace.isNullOrBlank() && workspace.none(Char::isISOControl)) { "工作区资产缺少工作区 ID" }
                require(relativePath != null) { "工作区资产缺少相对路径" }
                require(CardAssetPaths.normalize(relativePath) == relativePath) { "工作区资产路径未规范化" }
            }
            Kind.ATTACHMENT -> {
                require(!storeId.isNullOrBlank() && storeId.none(Char::isISOControl)) { "附件资产缺少存储 ID" }
                require(relativePath == null && workspace == null) { "附件资产不能带工作区路径" }
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("kind", kind.wire)
        .put("displayName", displayName).put("mediaType", mediaType).put("size", size).put("state", state.wire)
        .apply {
            if (workspace != null) put("workspace", workspace)
            if (relativePath != null) put("relativePath", relativePath)
            if (storeId != null) put("storeId", storeId)
            if (sha256 != null) put("sha256", sha256)
            if (pinnedAt != null) put("pinnedAt", pinnedAt)
        }

    /** The storage identity used by the existing PersonalStore attachment mechanism. */
    fun attachmentStoreId(): String? = storeId

    fun availability(resolver: CardAssetWorkspace?): CardAssetWorkspaceResolution {
        if (state == State.MISSING) return CardAssetWorkspaceResolution.Missing
        if (kind == Kind.ATTACHMENT) return CardAssetWorkspaceResolution.Available("media:$storeId")
        resolver ?: return CardAssetWorkspaceResolution.Unknown
        return CardAssetPaths.resolveWorkspace(resolver, requireNotNull(workspace), requireNotNull(relativePath))
    }

    companion object {
        fun read(value: JSONObject): CardAsset = CardAsset(
            id = value.getString("id"),
            kind = Kind.parse(value.getString("kind")),
            workspace = value.optStringOrNull("workspace"),
            relativePath = value.optStringOrNull("relativePath"),
            storeId = value.optStringOrNull("storeId"),
            displayName = value.getString("displayName"),
            mediaType = value.getString("mediaType"),
            size = value.getLong("size"),
            sha256 = value.optStringOrNull("sha256"),
            state = State.parse(value.optString("state", State.AVAILABLE.wire)),
            pinnedAt = value.optLongOrNull("pinnedAt")
        )

        fun attachment(
            storeId: String,
            displayName: String,
            mediaType: String,
            size: Long,
            sha256: String? = null,
            state: State = State.AVAILABLE,
            pinnedAt: Long? = null,
            id: String = CardAssetIds.forStore(storeId)
        ): CardAsset = CardAsset(id, Kind.ATTACHMENT, storeId = storeId, displayName = displayName,
            mediaType = mediaType, size = size, sha256 = sha256, state = state, pinnedAt = pinnedAt)

        fun workspace(
            workspaceId: String,
            relativePath: String,
            displayName: String,
            mediaType: String,
            size: Long,
            sha256: String? = null,
            state: State = State.AVAILABLE,
            pinnedAt: Long? = null,
            id: String = CardAssetIds.new()
        ): CardAsset = CardAsset(id, Kind.WORKSPACE_REF, workspace = workspaceId,
            relativePath = CardAssetPaths.normalize(relativePath), displayName = displayName,
            mediaType = mediaType, size = size, sha256 = sha256, state = state, pinnedAt = pinnedAt)

        /** Historical `data-attachment="media:<id>"` references map one-to-one onto an asset ID. */
        fun fromLegacyAttachment(
            mediaId: String,
            displayName: String,
            mediaType: String,
            size: Long,
            sha256: String? = null,
            state: State = State.AVAILABLE
        ): CardAsset = attachment(mediaId, displayName, mediaType, size, sha256, state)
    }
}

object CardAssetIds {
    private val pattern = Regex("a_[A-Za-z0-9._-]{1,200}")

    fun isValid(id: String): Boolean = pattern.matches(id)

    fun requireValid(id: String) { require(isValid(id)) { "无效的资产 ID" } }

    fun new(): String = "a_" + UUID.randomUUID().toString().replace("-", "")

    fun forStore(storeId: String): String {
        require(storeId.isNotBlank() && storeId.none(Char::isISOControl) &&
            '/' !in storeId && '\\' !in storeId && '"' !in storeId && '<' !in storeId && '>' !in storeId) {
            "无效的附件存储 ID"
        }
        return "a_$storeId".also(::requireValid)
    }

    /** Reverse of [forStore] for attachment assets generated before a manifest was stored. */
    fun storeId(assetId: String): String? = if (isValid(assetId)) assetId.removePrefix("a_") else null

    fun fromLegacyMedia(mediaId: String): String = forStore(mediaId)
}

/** A card's asset manifest. The document body refers to [CardAsset.id]; the manifest owns the rest. */
class CardAssetManifest(assets: Iterable<CardAsset> = emptyList()) {
    private val entries = LinkedHashMap<String, CardAsset>()

    init {
        for (asset in assets) put(asset)
    }

    fun put(asset: CardAsset): CardAsset? = entries.put(asset.id, asset)

    fun resolve(id: String): CardAsset? = entries[id]

    fun require(id: String): CardAsset = requireNotNull(entries[id]) { "资产不存在：$id" }

    fun assets(): List<CardAsset> = entries.values.toList()

    fun byStoreId(storeId: String): CardAsset? =
        entries.values.firstOrNull { it.kind == CardAsset.Kind.ATTACHMENT && it.storeId == storeId }

    fun bySha256(sha256: String): List<CardAsset> =
        entries.values.filter { it.sha256 != null && it.sha256.equals(sha256, ignoreCase = true) }

    /**
     * Content-addressed attachments reuse the store ID already recorded for the same digest.
     * The existing PersonalStore remains the owner of the bytes.
     */
    fun attach(storeId: String, displayName: String, mediaType: String, size: Long, sha256: String): CardAsset {
        val existing = bySha256(sha256).firstOrNull { it.kind == CardAsset.Kind.ATTACHMENT }
        val asset = CardAsset.attachment(existing?.storeId ?: storeId, displayName, mediaType, size, sha256)
        put(asset)
        return asset
    }

    fun referenceCount(storeId: String): Int = entries.values.count {
        it.kind == CardAsset.Kind.ATTACHMENT && it.storeId == storeId
    }

    fun toJson(): JSONObject = JSONObject().put("schema", SCHEMA).put("assets", JSONArray(assets().map(CardAsset::toJson)))

    override fun toString(): String = toJson().toString()

    companion object {
        const val SCHEMA = 1

        fun fromJson(value: JSONObject): CardAssetManifest {
            require(value.optInt("schema", SCHEMA) == SCHEMA) { "不支持的资产清单版本" }
            val rows = value.optJSONArray("assets") ?: JSONArray()
            return CardAssetManifest(List(rows.length()) { CardAsset.read(rows.getJSONObject(it)) })
        }

        fun parse(text: String): CardAssetManifest = fromJson(JSONObject(text))
    }
}

/** Normalises and safely resolves workspace-relative paths. */
object CardAssetPaths {
    private val drive = Regex("^[A-Za-z]:")
    private val windowsReserved = Regex("(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])", RegexOption.IGNORE_CASE)
    private val windowsSpecial = Regex("[<>:\"|?*\\u0000-\\u001f]")

    fun normalize(raw: String): String {
        require(raw.isNotBlank() && raw.none(Char::isISOControl)) { "工作区路径无效" }
        require(!raw.startsWith('/') && !raw.startsWith('\\') && !raw.startsWith("//") && !drive.containsMatchIn(raw)) {
            "工作区路径必须是相对路径"
        }
        val segments = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        require(segments.isNotEmpty()) { "工作区路径无效" }
        for (segment in segments) {
            require(segment != "..") { "工作区路径不能包含 .." }
            require(segment.none(Char::isISOControl) && !windowsSpecial.containsMatchIn(segment)) { "工作区路径包含非法字符" }
            val leaf = segment.trimEnd(' ', '.')
            require(leaf.isNotEmpty()) { "工作区路径包含无效文件名" }
            val stem = leaf.substringBefore('.').trimEnd(' ', '.')
            require(!windowsReserved.matches(stem)) { "工作区路径包含 Windows 保留名：$segment" }
        }
        return segments.joinToString("/")
    }

    fun resolveWorkspace(resolver: CardAssetWorkspace, workspaceId: String, relativePath: String): CardAssetWorkspaceResolution {
        val normalized = normalize(relativePath)
        return try {
            resolver.resolve(workspaceId, normalized)
        } catch (_: IllegalArgumentException) {
            CardAssetWorkspaceResolution.Missing
        }
    }

    sealed interface Resolution {
        data class Available(val relativePath: String, val file: File) : Resolution
        data object Missing : Resolution
    }

    /**
     * Resolve a file under [root]. `..`, absolute paths and Windows reserved names are rejected
     * before touching the filesystem. A symbolic link that leaves the real workspace root is
     * rejected rather than silently exported.
     */
    fun resolve(root: File, raw: String): Resolution {
        val relative = normalize(raw)
        val rootReal = root.toPath().toRealPath(LinkOption.NOFOLLOW_LINKS)
        val candidate = rootReal.resolve(relative).normalize()
        require(candidate.startsWith(rootReal)) { "工作区路径越界" }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return Resolution.Missing
        val real = candidate.toRealPath()
        require(real.startsWith(rootReal)) { "工作区路径经符号链接逃逸" }
        require(Files.isRegularFile(real)) { "工作区资产不是普通文件" }
        return Resolution.Available(relative, real.toFile())
    }

    fun open(root: File, raw: String): InputStream? = when (val result = resolve(root, raw)) {
        is Resolution.Available -> Files.newInputStream(result.file.toPath())
        Resolution.Missing -> null
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)

internal fun JSONObject.optLongOrNull(key: String): Long? =
    if (!has(key) || isNull(key)) null else getLong(key)
