package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.platform.desktopcommon.PYTHON_EXECUTABLE_VARIABLE
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutionReceipt
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutorRoute
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Locale

/** Reads and stops historical Windows Staff workers through their original receipts. */
class WindowsAgentLauncher(private val records: File, private val platform: WindowsDesktopPlatform) : WorkerExecutor {
    override val capturesFinalReceipt = true
    override val route by lazy {
        WorkerExecutorRoute.bind("windows-native", System.getenv("COMPUTERNAME").orEmpty().lowercase(Locale.ROOT),
            records.canonicalPath.lowercase(Locale.ROOT))
    }
    private val home = File(System.getProperty("user.home")).canonicalFile

    private fun resolve(raw: String): File {
        val path = raw.replace('\\', '/')
        val wslRoot = System.getenv("REDUCTION_WSL_PROJECT_ROOT")?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val file = when {
            path.startsWith("~/") -> File(home, path.drop(2))
            Regex("^/mnt/[a-zA-Z](/.*)?").matches(path) -> File(path[5] + ":/" + path.drop(7))
            wslRoot != null && (path == wslRoot || path.startsWith("$wslRoot/")) ->
                File(platform.paths.root, path.removePrefix(wslRoot).trimStart('/'))
            Regex("^[a-zA-Z]:/.*").matches(path) -> File(path)
            else -> error("未映射为 Windows 本机目录：$raw")
        }
        check(path.split('/').none { it == ".." || it == "." }) { "目录需要使用实际路径：$raw" }
        check(file.toPath().normalize() == file.canonicalFile.toPath()) { "目录需要使用实际路径：$raw" }
        return file.canonicalFile
    }

    private fun mappedExclusion(raw: String): File? {
        val path = raw.replace('\\', '/')
        val wslRoot = System.getenv("REDUCTION_WSL_PROJECT_ROOT")?.trimEnd('/')?.takeIf(String::isNotEmpty)
        val mapped = path.startsWith("~/") || Regex("^([A-Za-z]:/|/mnt/[A-Za-z](/|$)).*").matches(path) ||
            (wslRoot != null && (path == wslRoot || path.startsWith("$wslRoot/")))
        return if (mapped) resolve(raw) else null
    }

    internal fun overlapsGrant(roots: List<String>, excluded: List<String>): Boolean {
        val paths = roots.mapNotNull(::mappedExclusion).map(File::toPath)
        return excluded.mapNotNull(::mappedExclusion).any { other -> paths.any { other.toPath().startsWith(it) } }
    }

    override fun checkReady() {
        error("旧版 Windows 执行已退役，请通过工作区工单重新交办")
    }

    override fun projectWorkspace(script: String, request: JSONObject): String {
        for (key in listOf("project", "workspace")) request.put(key, resolve(request.getString(key)).path)
        val grants = request.getJSONArray("grants")
        for (i in 0 until grants.length()) {
            val grant = grants.getJSONObject(i)
            grant.put("path", resolve(grant.getString("path")).path)
        }
        val excluded = request.getJSONArray("excludedDirectories")
        for (i in 0 until excluded.length()) {
            val path = excluded.getString(i)
            mappedExclusion(path)?.let { excluded.put(i, it.path) }
        }
        // Run the module packaged with this build. Loading code from a worker checkout
        // would make the checkout itself responsible for vetting its own modifications.
        val module = Files.createTempFile("reduction-workspace-", ".py")
        try {
            Files.writeString(module, script)
            val python = System.getenv(PYTHON_EXECUTABLE_VARIABLE)?.takeIf(String::isNotBlank) ?: "python.exe"
            val process = ProcessBuilder(python, "-I", "-X", "utf8", module.toString()).redirectErrorStream(true).start()
            process.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val code = process.waitFor()
            return output.ifBlank { "项目工作区执行退出 $code" }
        } finally {
            Files.deleteIfExists(module)
        }
    }

    private fun record(folder: String, id: String): File? {
        if (!Regex("(attempt|win)-[a-f0-9-]{36}").matches(id)) return null
        return File(records, id).takeIf { File(it, "folder").isFile && File(it, "folder").readText() == folder }
    }

    override fun progress(folder: String, id: String): WorkerExecutionReceipt.Progress {
        val run = record(folder, id) ?: error("本机尚未确认该任务的执行记录")
        val exit = File(run, "exit").takeIf { it.isFile }?.readText()?.trim()?.toInt()
        val running = if (exit != null) false else {
            val identity = (File(run, "staff").takeIf(File::isFile) ?: File(run, "worker")).readLines()
            ProcessHandle.of(identity.first().toLong()).map {
                it.isAlive && it.info().startInstant().map { start -> start.toString() == identity.last() }.orElseThrow()
            }.orElse(false)
        }
        val header = when {
            File(run, "stop-confirmed").isFile -> "cancelled"
            exit == 143 -> "interrupted $exit"
            exit != null -> "done $exit"
            running -> "running"
            else -> "interrupted"
        }
        val finalReply = File(run, "final-reply.md")
        val captured = exit != null && Files.isRegularFile(finalReply.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            finalReply.canonicalFile.parentFile == run.canonicalFile
        return WorkerExecutionReceipt.parse(buildString {
            appendLine("STATE $header")
            File(run, "events").takeIf { it.isFile }?.let { events ->
                append(WorkerExecutionReceipt.eventFrames(events.readBytes(), exit != null || !running))
            }
            for (name in listOf("stderr", "staff.log", "worker.log")) {
                val log = File(run, name)
                if (log.length() > 0) appendLine("STDERR64 " + Base64.getEncoder().encodeToString(log.readBytes()))
            }
            val result = File(run, "result")
            val receipt = File(result, "result.md")
            fun safe(f: File) = f.isFile && !Files.isSymbolicLink(f.toPath()) && f.canonicalFile.parentFile == result.canonicalFile
            if (exit != null) {
                File(run, "outputs").takeIf { it.isFile }?.forEachLine { name ->
                    if (com.mindtravel.reduction.runtime.api.tasks.isArtifactPath(name)) {
                        val file = File(result, name.removePrefix("result/"))
                        if (safe(file)) {
                            val hash = java.security.MessageDigest.getInstance("SHA-256")
                            java.security.DigestInputStream(file.inputStream(), hash).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
                            appendLine("ARTIFACT " + hash.digest().joinToString("") { "%02x".format(it) } + " " + name)
                        }
                    }
                }
            }
            if (captured || (exit != null && safe(receipt))) {
                appendLine("=====RESULT FILE=====")
                appendLine((if (captured) finalReply else receipt).readText())
            }
            if (exit != null) {
                var images = 0
                for (f in result.listFiles().orEmpty()) {
                    if (!safe(f) || !f.name.matches(Regex("[A-Za-z0-9._-]+"))) continue
                    val type = when (f.extension.lowercase()) {
                        "png", "webp", "gif" -> f.extension.lowercase()
                        "jpg", "jpeg" -> "jpeg"
                        else -> continue
                    }
                    if (images >= WorkerExecutionReceipt.MAX_IMAGES || f.length() > 3145728) {
                        appendLine("=====IMAGE SKIPPED ${f.name}=====")
                    } else {
                        images++
                        appendLine("=====IMAGE ${f.name} image/$type=====")
                        appendLine(Base64.getEncoder().encodeToString(f.readBytes()))
                    }
                }
            }
        }, capturedReceipt = captured)
    }

    override fun stop(folder: String, id: String): Boolean {
        val run = record(folder, id) ?: error("Windows 子任务记录不存在")
        if (File(run, "exit").exists()) return false
        // A prior Windows boot cannot leave this attempt's process tree running.
        if (WindowsAttemptTermination.endedBeforeBoot(run) { pid -> WindowsAttemptTermination.bootWithoutWorker(pid, platform.powershell) }) return false
        File(run, "stop").createNewFile()
        repeat(100) {
            val receipt = File(run, "exit")
            if (receipt.isFile) return File(run, "stop-confirmed").isFile
            Thread.sleep(100)
        }
        error("Windows 执行器尚未确认停止")
    }
}
