package com.mindtravel.reduction.platform.android.update.ui

import com.mindtravel.reduction.platform.android.update.UpdateInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

internal data class ReadyUpdate(val versionCode: Int, val versionName: String, val sha256: String) {
    fun matches(file: File): Boolean = file.isFile && UpdateInstaller.sha256(file) == sha256
}

internal class UpdateStateStore(private val directory: File) {
    private val receipt = File(directory, "ready.properties")
    private val codeDirectory = Regex("v[1-9][0-9]*")
    private val version = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
    private val hash = Regex("[a-f0-9]{64}")

    fun apk(update: ReadyUpdate): File =
        File(File(directory, "v${update.versionCode}"), "Reduction-v${update.versionName}.apk")

    fun read(): ReadyUpdate? {
        if (!receipt.isFile) return null
        return runCatching {
            val values = Properties().apply { receipt.inputStream().use(::load) }
            val code = requireNotNull(values.getProperty("code").toIntOrNull())
            val name = values.getProperty("version")
            val digest = values.getProperty("sha256")
            require(code > 0 && version.matches(name) && hash.matches(digest))
            ReadyUpdate(code, name, digest)
        }.getOrNull()
    }

    fun write(update: ReadyUpdate) {
        directory.mkdirs()
        val temp = File.createTempFile("ready-", ".tmp", directory)
        try {
            temp.outputStream().use { output ->
                val values = Properties().apply {
                    setProperty("code", update.versionCode.toString())
                    setProperty("version", update.versionName)
                    setProperty("sha256", update.sha256)
                }
                values.store(output, null)
                output.fd.sync()
            }
            Files.move(temp.toPath(), receipt.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun clear() {
        receipt.delete()
    }

    fun keepOnly(code: Int?) {
        val keep = code?.let { "v$it" }
        directory.listFiles().orEmpty().filter {
            it.name != keep && codeDirectory.matches(it.name) && it.isDirectory
        }.forEach { it.deleteRecursively() }
    }
}
