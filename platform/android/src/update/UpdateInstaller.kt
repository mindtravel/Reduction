package com.mindtravel.reduction.platform.android.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.mindtravel.reduction.runtime.api.ApiException
import java.io.File
import java.security.MessageDigest

object UpdateInstaller {

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    @Suppress("DEPRECATION")
    fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    fun verifyApk(context: Context, apk: File, expectedCode: Int) {
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
        val installed = manager.getPackageInfo(context.packageName, flags)
        val incoming = manager.getPackageArchiveInfo(apk.absolutePath, flags)
        if (incoming == null || incoming.packageName != installed.packageName ||
            versionCode(incoming) != expectedCode.toLong() || versionCode(incoming) <= versionCode(installed)
        ) throw ApiException("APK 的包名或版本不匹配")
        val compatible = if (Build.VERSION.SDK_INT >= 28) {
            val current = installed.signingInfo
            val next = incoming.signingInfo
            val currentSigners = current?.apkContentsSigners.orEmpty().toSet()
            val nextSigners = next?.apkContentsSigners.orEmpty().toSet()
            currentSigners.isNotEmpty() && (currentSigners == nextSigners ||
                (currentSigners.size == 1 && nextSigners.size == 1 &&
                    currentSigners.single() in next?.signingCertificateHistory.orEmpty()))
        } else {
            val current = installed.signatures.orEmpty().toSet()
            current.isNotEmpty() && current == incoming.signatures.orEmpty().toSet()
        }
        if (!compatible) throw ApiException("APK 的签名与已安装应用不兼容")
    }

    @Suppress("DEPRECATION")
    fun installIntent(context: Context, apk: File): Intent {
        if (!canInstall(context)) {
            openInstallPermission(context)
            throw ApiException("请允许本应用安装未知应用，再点“安装”")
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.files",
            apk
        )
        return Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
            clipData = android.content.ClipData.newRawUri("apk", uri)
        }
    }
}
