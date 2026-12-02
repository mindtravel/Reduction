package com.mindtravel.reduction.hardware.update

import org.json.JSONObject

data class UpdatePatch(val fromVersionCode: Int, val apk: String, val sha256: String)
data class AssetBundle(val version: String, val zip: String, val sha256: String, val minVersionCode: Int)

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val assets: AssetBundle?,
    val patch: UpdatePatch?
) {
    companion object {
        private val digest = Regex("[a-f0-9]{64}")
        private val assetKeys = setOf("assetsVersion", "assetsZip", "assetsSha256", "assetsMinVersionCode")
        fun decode(json: JSONObject): UpdateManifest {
            fun JSONObject.text(key: String) = (get(key) as? String)?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Invalid manifest field $key")
            fun JSONObject.code(key: String) = (get(key) as? Int)?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("Invalid version code $key")
            fun JSONObject.hash(key: String) = text(key).also { require(digest.matches(it)) { "Invalid digest $key" } }
            // The same feed can carry publisher metadata. Only Android artifact fields drive an update.
            val code = json.code("versionCode")
            val version = json.text("versionName")
            require(Regex("""\d+\.\d+\.\d+""").matches(version))
            val apk = json.text("apk")
            require(apk == "Reduction-v$version.apk")
            val assets = if (assetKeys.none(json::has)) null else AssetBundle(
                json.text("assetsVersion").also { require(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*").matches(it)) },
                json.text("assetsZip"), json.hash("assetsSha256"), json.code("assetsMinVersionCode"))
            val patch = if (json.has("patch")) json.getJSONObject("patch").let { row ->
                require(row.keys().asSequence().toSet() == setOf("fromVersionCode", "apk", "sha256"))
                val from = row.code("fromVersionCode")
                require(from < code && row.text("apk") == "patch-$from-$code.bin")
                UpdatePatch(from, row.text("apk"), row.hash("sha256"))
            } else null
            return UpdateManifest(code, version, apk, json.hash("sha256"), assets, patch)
        }
    }
}
