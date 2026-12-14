package com.mindtravel.reduction.platform.android.update.ui

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.platform.android.update.BsPatch
import com.mindtravel.reduction.platform.android.update.UpdateManifest
import com.mindtravel.reduction.platform.android.update.UpdateSource
import com.mindtravel.reduction.platform.android.update.UpdateUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class UpdateController(
    private val host: UpdateHost,
    private val source: UpdateSource,
    private val updateAssets: (UpdateManifest) -> Boolean,
    private val emitter: EventSink,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    companion object {
        private val preparation = Mutex()
        private const val CHECK_INTERVAL = 15 * 60_000L
        private const val FIRST_RETRY = 15_000L
        private const val MAX_RETRY = 5 * 60_000L
        private const val PATCH_TRANSPORT_ATTEMPTS = 3
    }

    private data class Display(val state: String, val version: String = "", val progress: Int = 0)
    private data class CheckResult(
        val update: ReadyUpdate? = null,
        val checkAgain: Boolean = false
    )

    @Volatile private var display = Display("idle")
    private val saved by lazy { UpdateStateStore(host.updateDirectory()) }
    private var checking = false
    private var manualCheckRequested = false
    private var preparingInstall = false
    private var ready: ReadyUpdate? = null
    private var foreground: Job? = null
    private var nextCheckAt = Long.MIN_VALUE
    private var retryDelay = FIRST_RETRY

    fun state(): String = display.state
    fun version(): String = display.version

    fun onForeground() {
        if (foreground?.isActive == true) return
        foreground = scope.launch(mainDispatcher) {
            while (isActive) {
                if (now() >= nextCheckAt) check()
                delay(FIRST_RETRY)
            }
        }
    }

    fun onBackground() {
        foreground?.cancel()
        foreground = null
    }

    /** A paired connection was just verified; honour the same interval as foreground checks. */
    fun onComputerVerified() {
        if (now() >= nextCheckAt) check()
    }

    // Global archive preparation is serialized even if one Activity is replaced during I/O.
    fun check(userInitiated: Boolean = false) {
        scope.launch(mainDispatcher) {
            if (!source.available()) {
                if (userInitiated) emitter.onUpdateError("请先连接电脑")
                return@launch
            }
            if (checking) {
                manualCheckRequested = manualCheckRequested || userInitiated
                return@launch
            }
            if (preparingInstall || state() == "installing") return@launch
            checking = true
            manualCheckRequested = userInitiated
            setStatus("checking")
            try {
                val result = withContext(ioDispatcher) { preparation.withLock { checkOnDisk() } }
                if (result.checkAgain) {
                    scheduleRetry()
                } else {
                    nextCheckAt = now() + CHECK_INTERVAL
                    retryDelay = FIRST_RETRY
                }
                ready = result.update
                if (result.update != null) {
                    setStatus("ready", result.update.versionName)
                } else {
                    setStatus(if (manualCheckRequested) "up-to-date" else "idle")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: UpdateUnavailable) {
                Logs.add("Update source unavailable: ${error.message}")
                scheduleRetry()
                if (manualCheckRequested) emitter.onUpdateError(error.message ?: "电脑更新服务不可用，请重试")
                setStatus(if (ready != null) "ready" else "idle", ready?.versionName.orEmpty())
            } catch (error: Exception) {
                Logs.add("Update check failed: ${error.message}")
                scheduleRetry()
                ready = null
                setStatus("error")
                if (manualCheckRequested) emitter.onUpdateError(error.message ?: "自动更新失败")
            } finally {
                checking = false
                manualCheckRequested = false
            }
        }
    }

    private fun checkOnDisk(): CheckResult {
        val installed = host.installedVersionCode()
        val previous = saved.read()
        val cached = if (previous == null) null else {
            if (previous.versionCode <= installed) {
                Logs.add("Update completed: Android reports installed version code $installed")
                saved.clear()
                saved.keepOnly(null)
                null
            } else if (runCatching { verify(previous) }.isSuccess) {
                previous
            } else {
                saved.clear()
                null
            }
        }
        val manifest = try {
            source.fetch()
        } catch (error: Exception) {
            if (error is CancellationException || cached == null) throw error
            Logs.add("Update manifest unavailable; retaining verified APK")
            return CheckResult(update = cached, checkAgain = true)
        }
        if (manifest == null || manifest.versionCode <= installed) {
            saved.clear()
            saved.keepOnly(null)
            if (manifest != null) updateAssets(manifest)
            return CheckResult()
        }

        val target = ReadyUpdate(manifest.versionCode, manifest.versionName, manifest.sha256)
        if (cached == target) return CheckResult(update = cached)
        saved.clear()
        saved.keepOnly(target.versionCode)
        setStatus("available", target.versionName)
        val destination = saved.apk(target)
        destination.parentFile?.mkdirs()
        if (!target.matches(destination)) {
            destination.delete()
            if (!applyPatch(manifest, installed, destination)) {
                setStatus("downloading", target.versionName)
                source.download(manifest, destination) { progress ->
                    setStatus("downloading", target.versionName, progress)
                }
            }
        }
        try {
            verify(target)
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
        saved.write(target)
        return CheckResult(update = target)
    }

    private fun applyPatch(manifest: UpdateManifest, installed: Long, destination: File): Boolean {
        val patch = manifest.patch?.takeIf { it.fromVersionCode.toLong() == installed } ?: return false
        val patchFile = File(destination.parentFile, patch.apk)
        val fallback = File(destination.parentFile, "full-${patch.sha256}")
        val interruptions = File(destination.parentFile, "patch-retry-${patch.sha256}")
        if (fallback.isFile) return false
        setStatus("downloading", manifest.versionName)
        try {
            source.downloadFile(patch.apk, patch.sha256, patchFile, { progress ->
                setStatus("downloading", manifest.versionName, progress)
            }, minBytes = 1_000)
        } catch (error: UpdateUnavailable) {
            throw error
        } catch (error: IOException) {
            val count = (runCatching { interruptions.readText().toInt() }.getOrDefault(0)
                .coerceIn(0, PATCH_TRANSPORT_ATTEMPTS) + 1)
            if (count < PATCH_TRANSPORT_ATTEMPTS) {
                interruptions.writeText(count.toString())
                throw error
            }
            Logs.add("Update patch interrupted $count times; trying full APK")
            fallback.createNewFile()
            interruptions.delete()
            return false
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logs.add("Update patch unavailable: ${error.message}")
            fallback.createNewFile()
            return false
        }

        val rebuilt = File(destination.parentFile, "rebuilt.apk")
        return try {
            BsPatch.apply(host.installedApk(), patchFile, rebuilt)
            val target = ReadyUpdate(manifest.versionCode, manifest.versionName, manifest.sha256)
            if (!target.matches(rebuilt)) throw IOException("补丁结果校验失败")
            Files.move(rebuilt.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (error: Exception) {
            Logs.add("Update patch rejected: ${error.message}")
            fallback.createNewFile()
            false
        } finally {
            rebuilt.delete()
            patchFile.delete()
            interruptions.delete()
        }
    }

    private fun verify(update: ReadyUpdate) {
        val apk = saved.apk(update)
        if (!update.matches(apk)) throw IOException("更新文件 SHA-256 校验失败")
        host.verifyUpdateApk(apk, update.versionCode)
    }

    // Called only by the explicit install action. A refused action never schedules an install.
    fun install() {
        scope.launch(mainDispatcher) {
            val update = ready ?: return@launch
            if (state() != "ready" || preparingInstall) return@launch
            preparingInstall = true
            try {
                if (deferInstall(update)) return@launch
                try {
                    withContext(ioDispatcher) { verify(update) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    ready = null
                    nextCheckAt = now()
                    setStatus("error")
                    emitter.onUpdateError(error.message ?: "更新文件无法校验")
                    return@launch
                }
                // Verification can take time. Re-read native work, drafts and foreground now.
                if (deferInstall(update)) return@launch
                setStatus("installing", update.versionName)
                try {
                    host.installApk(saved.apk(update))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    setStatus("ready", update.versionName)
                    emitter.onUpdateError(error.message ?: "无法打开安装窗口")
                }
            } finally {
                preparingInstall = false
            }
        }
    }

    private suspend fun deferInstall(update: ReadyUpdate): Boolean {
        val reason = try {
            host.updateInstallBlockReason()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            error.message ?: "当前操作状态无法确认，请稍后再点安装更新"
        } ?: return false
        setStatus("ready", update.versionName)
        emitter.onUpdateError(reason)
        return true
    }

    fun onInstallerReturned() {
        val update = ready ?: return
        if (state() != "installing") return
        if (host.installedVersionCode() < update.versionCode) {
            setStatus("ready", update.versionName)
        }
        // A successful in-place upgrade restarts the process. The next check reads
        // the OS version against the saved receipt before deleting the verified APK.
    }

    private fun setStatus(state: String, version: String = "", progress: Int = 0) {
        val value = Display(state, version, progress)
        if (display != value) {
            display = value
            emitter.onUpdateState(state, version, progress)
        }
    }

    private fun now(): Long = System.nanoTime() / 1_000_000L

    private fun scheduleRetry() {
        nextCheckAt = now() + retryDelay
        retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY)
    }
}
