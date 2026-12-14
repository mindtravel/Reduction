package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONObject

data class UpdatePatch(val fromVersionCode: Int, val apk: String, val sha256: String)
data class AssetBundle(val version: String, val zip: String, val sha256: String, val minVersionCode: Int)
data class UpdateFile(val name: String, val size: Long, val sha256: String)

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val assets: AssetBundle?,
    val patch: UpdatePatch?,
    val files: Map<String, UpdateFile>
) {
    companion object {
        private val digest = Regex("[a-f0-9]{64}")
        private val fileName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val assetKeys = setOf("assetsVersion", "assetsZip", "assetsSha256", "assetsMinVersionCode")
        fun decode(json: JSONObject, pairing: SealedPersonalExchange.Pairing? = null): UpdateManifest {
            require(true) { "更新清单签名无效" }
            fun JSONObject.text(key: String) = (get(key) as? String)?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Invalid manifest field $key")
            fun JSONObject.code(key: String) = (get(key) as? Int)?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("Invalid version code $key")
            fun JSONObject.hash(key: String) = text(key).also { require(digest.matches(it)) { "Invalid digest $key" } }
            val files = json.optJSONArray("files")
            if (pairing != null) require(files != null) { "Missing manifest files" }
            val entries = linkedMapOf<String, UpdateFile>()
            if (files != null) for (i in 0 until files.length()) {
                val row = files.getJSONObject(i)
                require(row.keySet() == setOf("name", "size", "sha256"))
                val name = row.getString("name")
                require(fileName.matches(name) && name !in entries) { "Invalid update file $name" }
                val size = row.get("size") as? Number ?: throw IllegalArgumentException("Invalid file size $name")
                require(size.toLong() > 0) { "Invalid file size $name" }
                val sha = row.getString("sha256")
                require(digest.matches(sha)) { "Invalid digest $name" }
                entries[name] = UpdateFile(name, size.toLong(), sha)
            }
            // The same feed can carry publisher metadata. Only Android artifact fields drive an update.
            val code = json.code("versionCode")
            val version = json.text("versionName")
            require(Regex("""\d+\.\d+\.\d+""").matches(version))
            val apk = json.text("apk")
            require(apk == "Reduction-v$version.apk")
            val apkSha = json.hash("sha256")
            if (pairing != null) require(entries[apk]?.sha256 == apkSha) { "APK digest is missing from the signed file list" }
            val assets = if (assetKeys.none(json::has)) null else AssetBundle(
                json.text("assetsVersion").also { require(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*").matches(it)) },
                json.text("assetsZip"), json.hash("assetsSha256"), json.code("assetsMinVersionCode"))
            assets?.let { if (pairing != null) require(entries[it.zip]?.sha256 == it.sha256) { "Asset digest is missing from the signed file list" } }
            val patch = if (json.has("patch")) json.getJSONObject("patch").let { row ->
                require(row.keys().asSequence().toSet() == setOf("fromVersionCode", "apk", "sha256"))
                val from = row.code("fromVersionCode")
                require(from < code && row.text("apk") == "patch-$from-$code.bin")
                UpdatePatch(from, row.text("apk"), row.hash("sha256"))
            } else null
            patch?.let { if (pairing != null) require(entries[it.apk]?.sha256 == it.sha256) { "Patch digest is missing from the signed file list" } }
            return UpdateManifest(code, version, apk, apkSha, assets, patch, entries)
        }
    }
}
