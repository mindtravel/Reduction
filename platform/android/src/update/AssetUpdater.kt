package com.mindtravel.reduction.hardware.update

import android.content.Context
import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.hardware.update.UpdateClient
import com.mindtravel.reduction.core.ApiException
import com.mindtravel.reduction.diagnostics.Logs
import com.mindtravel.reduction.core.events.EventSink
import com.mindtravel.reduction.hardware.update.UpdateManifest
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

class AssetUpdater(
    private val context: Context,
    private val client: UpdateClient,
    private val emitter: EventSink
) {
    companion object {
        private const val PREFS = "asset_update"
        private const val KEY_ACTIVE = "active"
        private const val KEY_ACTIVE_DIRECTORY = "active_directory"
        private const val KEY_ACTIVE_MIN_CODE = "active_min_code"

        /**
         * The app version whose JS bridge the web assets must be written for.
         * A pack declaring a lower assetsMinVersionCode targets an earlier bridge and is not used.
         */
        val BRIDGE_VERSION_CODE = com.mindtravel.reduction.BuildConfig.VERSION_CODE
        private const val MAX_TOTAL_BYTES = 80L * 1024 * 1024

        fun activeDir(context: Context): File? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val version = prefs.getString(KEY_ACTIVE, "").orEmpty()
            if (version.isBlank()) return null
            if (prefs.getInt(KEY_ACTIVE_MIN_CODE, 0) < BRIDGE_VERSION_CODE) return null
            val directory = prefs.getString(KEY_ACTIVE_DIRECTORY, version).orEmpty()
            if (!directory.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) return null
            val dir = File(context.filesDir, "web/$directory")
            return dir.takeIf { File(it, "index.html").isFile }
        }

        internal fun pinAssets(context: Context): WebAssetSnapshot =
            WebAssetStore(File(context.filesDir, "web")).snapshot { activeDir(context) }

        fun activeVersion(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ACTIVE, "").orEmpty()
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val store = WebAssetStore(File(context.filesDir, "web"))

    init { store.prune { activeDir(context) } }

    fun updateIfNeeded(manifestUrl: String, manifest: UpdateManifest): Boolean {
        val bundle = manifest.assets ?: return false
        val version = bundle.version

        if (bundle.minVersionCode < BRIDGE_VERSION_CODE ||
            bundle.minVersionCode > BuildConfig.VERSION_CODE
        ) return false

        if (!version.matches(Regex("^[A-Za-z0-9._-]{1,64}$"))) {
            Logs.add("Hot assets version invalid")
            return false
        }
        val active = prefs.getString(KEY_ACTIVE, "").orEmpty()
        if (active == version &&
            (activeDir(context) != null || version == BuildConfig.VERSION_NAME)
        ) return false
        if (active.isBlank() && version == BuildConfig.VERSION_NAME) {
            prefs.edit().putString(KEY_ACTIVE, version).apply()
            return false
        }

        val cache = File(context.cacheDir, "assets").apply { mkdirs() }
        val zip = File(cache, "assets-$version.zip")
        return try {
            client.downloadFile(
                manifestUrl = manifestUrl,
                relativePath = bundle.zip,
                expectedSha256 = bundle.sha256,
                destination = zip,
                minBytes = 1_000
            )
            install(zip, version, bundle.minVersionCode)
            zip.delete()
            emitter.onAssetsUpdated(version)
            Logs.add("Hot assets updated to $version")
            true
        } catch (t: Throwable) {
            Logs.add("Hot assets update failed: ${t.message}")
            zip.delete()
            false
        }
    }

    private fun install(zip: File, version: String, minVersionCode: Int) {
        val temp = store.newStage()
        var total = 0L
        try {
            ZipInputStream(FileInputStream(zip)).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/')
                    if (name.startsWith("/") || name.split('/').any { it == ".." }) {
                        throw ApiException("资源包路径非法")
                    }
                    val out = File(temp, name)
                    val canonical = out.canonicalFile
                    if (!canonical.path.startsWith(temp.canonicalPath + File.separator)) {
                        throw ApiException("资源包路径越界")
                    }
                    canonical.parentFile?.mkdirs()
                    FileOutputStream(canonical).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_TOTAL_BYTES) throw ApiException("资源包过大")
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            if (!File(temp, "index.html").isFile) throw ApiException("资源包缺少 index.html")
            store.publish(temp) { directory ->
                if (!prefs.edit()
                        .putString(KEY_ACTIVE, version)
                        .putString(KEY_ACTIVE_DIRECTORY, directory)
                        .putInt(KEY_ACTIVE_MIN_CODE, minVersionCode)
                        .commit()) throw ApiException("资源版本保存失败，请稍后重试")
            }
        } finally {
            store.discardStage(temp)
        }
    }
}
