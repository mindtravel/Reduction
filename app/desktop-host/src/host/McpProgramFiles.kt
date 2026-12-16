package com.mindtravel.reduction.app.desktophost.host

import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The plugin host's own program files live outside the application bundle, next to the installed
 * dependencies. They are copied there when a plugin is first installed, so an application update
 * must bring them up to date itself: a host that starts an older helper speaks a protocol the
 * helper does not know and every plugin call fails.
 */
internal object McpProgramFiles {
    /** Files whose change means the installed dependencies no longer match the bundled program. */
    private val dependencyFiles = setOf("package.json", "package-lock.json")

    enum class State { ABSENT, CURRENT, UPDATED, NEEDS_INSTALL }

    fun bundled(): List<String>? = McpProgramFiles::class.java.getResourceAsStream("/mcp-files.txt")
        ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readLines() }?.filter(String::isNotBlank)

    fun bundledFile(relative: String): InputStream? = McpProgramFiles::class.java.getResourceAsStream("/mcp/$relative")

    /**
     * Brings an existing installation in [home] up to the bundled program. Nothing is written when
     * no plugin was installed yet, or when the dependency declaration changed: then the plugin
     * needs its ordinary install again and the old files stay as they are.
     */
    fun refresh(
        home: File,
        files: List<String>? = bundled(),
        open: (String) -> InputStream? = ::bundledFile,
    ): State {
        // Only an installation this program made is refreshed: its install always writes both files.
        if (files == null || !File(home, "mcp.mjs").isFile || !File(home, "package-lock.json").isFile) return State.ABSENT
        val changed = ArrayList<Pair<File, ByteArray>>()
        for (relative in files) {
            val bytes = open(relative)?.use { it.readBytes() } ?: return State.CURRENT
            val target = File(home, relative)
            if (target.isFile && target.readBytes().contentEquals(bytes)) continue
            if (relative in dependencyFiles) return State.NEEDS_INSTALL
            changed += target to bytes
        }
        if (changed.isEmpty()) return State.CURRENT
        for ((target, bytes) in changed) {
            target.parentFile?.mkdirs()
            val staged = File(target.parentFile, target.name + ".update")
            Files.write(staged.toPath(), bytes)
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return State.UPDATED
    }
}
