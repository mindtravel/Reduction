package com.mindtravel.reduction.plugin.model.codex

import java.io.File

/**
 * Codex auto-updates install each version into a new directory and delete the old one, so a
 * path resolved when Reduction started goes stale. Re-resolve before every launch: keep the
 * configured file while it exists, otherwise follow the update to the newest sibling install
 * of the same managed layout. Never searches outside the configured installation root.
 */
internal object CodexLocator {
    private val storePackage = Regex("""(OpenAI\.Codex)_[^_]+_([^_]+)__([^_]+)""", RegexOption.IGNORE_CASE)

    fun resolve(path: String?): File? {
        CodexSubscription.executable(path)?.let { return it }
        val stale = path?.let(::File)?.takeIf { it.isAbsolute && it.name.equals("codex.exe", true) } ?: return null
        return updatedSiblings(stale).mapNotNull { CodexSubscription.executable(it.path) }.maxByOrNull { it.lastModified() }
    }

    private fun updatedSiblings(stale: File): List<File> {
        val folder = stale.parentFile ?: return emptyList()
        val root = folder.parentFile ?: return emptyList()
        // Managed CLI: ...\OpenAI\Codex\bin\<hash>\codex.exe
        if (root.name.equals("bin", true) && root.parentFile?.name.equals("Codex", true) == true)
            return root.listFiles().orEmpty().filter { it.isDirectory }.map { File(it, stale.name) }
        // Store app: ...\WindowsApps\OpenAI.Codex_<version>_<arch>__<publisher>\app\resources\codex.exe
        if (!folder.name.equals("resources", true) || !root.name.equals("app", true)) return emptyList()
        val installed = root.parentFile ?: return emptyList()
        val identity = storePackage.matchEntire(installed.name)?.groupValues?.drop(2) ?: return emptyList()
        return installed.parentFile?.listFiles().orEmpty()
            .filter { storePackage.matchEntire(it.name)?.groupValues?.drop(2) == identity }
            .map { File(File(File(it, "app"), "resources"), stale.name) }
    }
}
