package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.main
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONObject
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** Imported grants describe a workspace; a preview executes exclusively in its own mount. */
internal class DesktopPreviewWorkspaces private constructor(private val profile: Path) {
    companion object {
        @JvmStatic fun main(args: Array<String>) {
            if (args.contentEquals(arrayOf("--version"))) { println("preview-workspaces-v1"); return }
            require(args.size == 1 && forConfig(File(args[0])) != null) { "预览工作区映射未就绪" }
        }

        fun forConfig(config: File): DesktopPreviewWorkspaces? {
            val local = System.getenv("LOCALAPPDATA") ?: return null
            val base = Path.of(local, "ReductionDevPreview").toAbsolutePath().normalize()
            val cfg = config.toPath().toAbsolutePath().normalize()
            val home = cfg.parent ?: return null
            val parent = home.parent ?: return null
            if (parent != base && !(Files.exists(base) && Files.exists(parent) && Files.isSameFile(base, parent))) return null
            require(cfg.fileName.toString() == "config" && home.fileName.toString().matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}")))
            val root = base.toRealPath().resolve(home.fileName)
            require(root.toRealPath() == root && cfg.toRealPath() == root.resolve("config")) { "预览配置目录必须属于当前 profile" }
            val receipt = root.resolve("preview-profile.json")
            require(Files.isRegularFile(receipt, NOFOLLOW_LINKS) && receipt.toRealPath() == receipt)
            val identity = JSONObject(Files.readString(receipt).removePrefix("\uFEFF"))
            require(identity.getInt("schema") == 1 && identity.getString("status") == "ready" && identity.getString("profile") == home.fileName.toString())
            return DesktopPreviewWorkspaces(root)
        }
    }

    private fun directory(parent: Path, name: String): Path {
        val child = parent.resolve(name)
        try { Files.createDirectory(child) } catch (_: FileAlreadyExistsException) { }
        require(Files.isDirectory(child, NOFOLLOW_LINKS) && child.toRealPath() == child) { "预览工作区目录无法验证" }
        return child
    }

    fun path(original: String, project: String): String {
        val identity = project + "\u0000" + original
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        val parts = original.trimEnd('/', '\\').split('/', '\\')
        val leaf = parts.last().replace(Regex("[^\\p{L}\\p{N}_. -]"), "_").take(60).trim(' ', '.')
        val reserved = Regex("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")
        val label = leaf.takeUnless { it.isEmpty() || reserved.matches(it.substringBefore('.')) } ?: "workspace"
        return directory(directory(directory(profile, "workspaces"), digest), label).toString()
    }

    fun project(saved: AppSettings) = saved.copy(agentDirectories = saved.agentDirectories.map {
        it.copy(path = path(it.path, it.projectId))
    })

    fun persisted(proposed: List<AgentDirectory>, stored: List<AgentDirectory>): List<AgentDirectory> {
        val originals = stored.associate { path(it.path, it.projectId) to it.path }
        return proposed.map { row -> originals[row.path]?.let { row.copy(path = it) } ?: row }
    }
}
