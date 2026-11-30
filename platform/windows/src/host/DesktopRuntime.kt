package com.mindtravel.reduction.desktop

import java.io.File

/** Host paths and child processes shared by the native Windows and WSL desktops. */
internal object DesktopRuntime {
    val windows = System.getProperty("os.name").startsWith("Windows")
    val root = File(System.getenv("REDUCTION_ROOT") ?: System.getProperty("user.dir"))
    private fun userDirectory(variable: String, fallback: String): File {
        val configured = System.getenv(variable)?.takeIf(String::isNotBlank)?.let(::File)
        require(configured == null || configured.isAbsolute) { "$variable requires an absolute path" }
        return (configured ?: File(System.getProperty("user.home"), fallback)).canonicalFile
    }
    val configDir = userDirectory("REDUCTION_CONFIG_DIR", ".config/reduction")
    val dataDir = userDirectory("REDUCTION_DATA_DIR", ".local/share/reduction")
    val toolsDir by lazy { userDirectory("REDUCTION_TOOLS_DIR", ".local/lib/reduction") }
    fun toolDirectory(variable: String, name: String): File {
        val override = System.getenv(variable)?.takeIf(String::isNotBlank)
        if (override != null) {
            val dir = File(override)
            require(dir.isAbsolute) { "$variable requires an absolute path" }
            return dir.canonicalFile
        }
        return File(toolsDir,name)
    }

    private val windowsDir = if (windows) File(System.getenv("SystemRoot")) else File("/mnt/c/Windows")
    val powershell = File(windowsDir, "System32/WindowsPowerShell/v1.0/powershell.exe")
    val explorer = File(windowsDir, "explorer.exe")

    // A packaged host loads card tools from the same versioned bundle as its JAR.
    private val packagedCards: File? by lazy {
        if (!windows) return@lazy null
        val jar = File(DesktopRuntime::class.java.protectionDomain.codeSource.location.toURI())
        val cardRuntime = File(jar.parentFile.parentFile, "card-runtime")
        if (WindowsPackage.identity != null) {
            check(cardRuntime.isDirectory) { "The installed package is missing card-runtime" }
        }
        cardRuntime.takeIf { jar.isFile && it.isDirectory }
    }
    val cardProgramDirectory: File
        get() = packagedCards?.resolve("desktop/card") ?: root.resolve("platform/windows/card")

    fun python(script: String, useConfiguredReader: Boolean = false): Process {
        val isCard = script.startsWith("desktop/card/")
        val bundle = packagedCards.takeIf { isCard }
        val program = bundle ?: root
        val configured = System.getenv("REDUCTION_PYTHON")?.takeIf(String::isNotBlank)
        val executable = if (bundle != null && !(useConfiguredReader && configured != null)) {
            File(bundle, "python/python.exe").path
        } else configured ?: if (windows) "python.exe" else "python3"
        val scriptFile = if (isCard) cardProgramDirectory.resolve(script.removePrefix("desktop/card/")) else root.resolve(script)
        return ProcessBuilder(executable, "-B", "-X", "utf8", scriptFile.path)
            .directory(program).redirectErrorStream(true)
            .apply {
                if (bundle != null) {
                    environment()["REDUCTION_NODE"] = File(bundle, "node/node.exe").path
                    environment()["REDUCTION_CARD_PANDOC"] = File(bundle, "pandoc/pandoc.exe").path
                }
                environment()["PYTHONUTF8"] = "1"
                environment()["REDUCTION_DATA_DIR"] = dataDir.path
                environment()["REDUCTION_CONFIG_DIR"] = configDir.path
                if (script == "desktop/card/files.py") environment()["REDUCTION_CARD_READERS_DIR"] =
                    toolDirectory("REDUCTION_CARD_READERS_DIR","card-readers").path
            }.start()
    }

    fun localPath(path: String): File {
        if (!windows && Regex("""^[A-Za-z]:[\\/].*""").matches(path))
            return File("/mnt/" + path[0].lowercaseChar() + "/" + path.substring(3).replace('\\', '/'))
        if (windows && Regex("""/mnt/[A-Za-z](/.*)?""").matches(path))
            return File(path[5] + ":/" + path.drop(7))
        return File(path)
    }

    fun windowsPath(file: File): String {
        if (windows) return file.canonicalPath
        val process = ProcessBuilder("wslpath", "-w", file.canonicalPath).start()
        val path = process.inputStream.bufferedReader().use { it.readText().trimEnd() }
        check(process.waitFor() == 0 && path.isNotBlank()) { "wslpath failed for $file" }
        return path
    }
}
