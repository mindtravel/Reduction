package com.mindtravel.reduction.app.desktopsuperagent.superagent

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Reads a file a worker names to send with a request. It may name what is its own: a file in the
 * workspace folder (`/workspace/...` or a relative path) or in its draft directory. Anything else
 * is refused with the reason, and nothing is sent.
 */
internal class SenderFiles(private val workspace: () -> File, private val draft: File) {
    fun read(path: String): ByteArray {
        require(path.none { it.isISOControl() }) { "path 不能包含控制字符" }
        val file = when {
            path.startsWith("/workspace/") -> inside(workspace(), path.removePrefix("/workspace/"))
            path.startsWith("/input/") || path == "/input" ->
                throw IllegalArgumentException("/input 里的文件是随这件事送来的，接收方同样会收到；要另外转交时先复制到工作区文件夹或草稿目录")
            File(path).isAbsolute -> inside(draft, draft.toPath().toAbsolutePath().normalize().relativize(
                File(path).toPath().toAbsolutePath().normalize()).toString())
            else -> inside(workspace(), path).takeIf { it?.isFile == true } ?: inside(draft, path)
        } ?: throw IllegalArgumentException("path 必须在工作区文件夹或草稿目录里")
        require(file.isFile) { "没有这个文件：$path" }
        require(file.length() > 0) { "文件是空的：$path" }
        return file.readBytes()
    }

    /** A file under [root]; null when the path leaves it, also through a link. */
    private fun inside(root: File, relative: String): File? {
        if (relative.isEmpty() || File(relative).isAbsolute) return null
        val base = root.toPath().toAbsolutePath().normalize()
        val target = base.resolve(relative).normalize()
        if (target == base || !target.startsWith(base)) return null
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !target.toRealPath().startsWith(base.toRealPath())) return null
        return target.toFile()
    }
}
