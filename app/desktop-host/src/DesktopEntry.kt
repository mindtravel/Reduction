package com.mindtravel.reduction.app.desktophost

import com.mindtravel.reduction.app.desktophost.host.AlreadyRunning
import com.mindtravel.reduction.app.desktophost.host.DataDirectoryLock
import com.mindtravel.reduction.app.desktophost.host.Desktop
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopcommon.host.DesktopStartupTiming
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.system.exitProcess
import com.mindtravel.reduction.logging.audit.VoiceTrace

/**
 * Reduction on a computer. The conversation — history, prompt, tools, cards, worker,
 * speech — is the very code the phone runs; this file is only its host: a small web
 * server on this machine alone, and a browser page as the screen, the speaker and the
 * microphone.
 *
 *   page ──POST /bridge/<method>──▶ the calls the phone's page makes to its app
 *   page ◀──GET /events (stream)── the events the app sends its page, and speech as PCM
 */
internal fun prepareDesktopSockets() = DesktopRuntime.platform.ui.prepareSockets()

/** The same shutdown boundary is exercised by the isolated workspace process test. */
internal fun installDesktopShutdown(stopServing: () -> Unit, closeWorkspaces: () -> Unit): Thread =
    Thread({ try { stopServing() } finally { closeWorkspaces() } }, "reduction-workspaces-stop").also {
        Runtime.getRuntime().addShutdownHook(it)
    }

fun main(args: Array<String>) {
    prepareDesktopSockets()
    DesktopRuntime.platform.ui.checkStartup()
    val port = args.firstOrNull()?.toIntOrNull() ?: DesktopDefaults.port
    val paths = DesktopRuntime.platform.paths
    val data = paths.dataDir
    val locations = listOf(data, paths.configDir, paths.root.canonicalFile).map(File::toPath)
    require(locations.indices.all { i -> locations.indices.all { j -> i == j || !locations[i].startsWith(locations[j]) } }) {
        "程序资源、配置和用户数据需要使用独立目录"
    }
    try {
        verifyDesktopChannel(paths)
    } catch (e: Exception) {
        System.err.println("预览数据防护校验失败：${e.message ?: e}")
        exitProcess(1)
    }
    check(data.isDirectory || data.mkdirs()) { "无法打开个人数据目录：$data" }
    val dataLock = try {
        DataDirectoryLock.acquire(data)
    } catch (e: AlreadyRunning) {
        System.err.println(e.message)
        exitProcess(AlreadyRunning.EXIT_CODE)
    }
    VoiceTrace.directory = data
    try {
        snapshotPersonalLibraryBeforeOpen(data, desktopBuildVersion())
    } catch (e: Exception) {
        System.err.println("资料库升级快照失败，已停止启动：${e.message ?: e}")
        exitProcess(1)
    }

    val server = try {
        HttpServer.create(InetSocketAddress(DesktopDefaults.bindAddress, port), 0)
    } catch (e: java.net.BindException) {
        System.err.println("端口 $port 已被占用。换一个端口启动，比如：./dev/maintenance/start-wsl.sh ${port + 1}")
        return
    }
    val desktop = DesktopStartupTiming.measure("construct") {
        Desktop(data, DesktopRuntime.platform.paths.configDir, port, dataLock)
    }
    val requests = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    server.executor = requests
    val phone = if ("--phone-endpoint" in args && port != DesktopDefaults.port) {
        try {
            HttpServer.create(InetSocketAddress(DesktopDefaults.bindAddress, DesktopDefaults.port), 0).apply {
                executor = requests
                createContext("/", desktop::handlePhone)
            }
        } catch (_: java.net.BindException) {
            System.err.println("手机直连端口 ${DesktopDefaults.port} 已被占用。")
            null
        }
    } else null
    val servingStopped = java.util.concurrent.atomic.AtomicBoolean(false)
    fun stopServing() {
        if (!servingStopped.compareAndSet(false, true)) return
        runCatching { phone?.stop(0) }
        runCatching { server.stop(0) }
        runCatching { requests.shutdown() }
    }
    val exiting = java.util.concurrent.atomic.AtomicBoolean(false)
    fun requestApplicationExit() {
        if (!exiting.compareAndSet(false, true)) return
        Thread({
            var failure: Throwable? = null
            try {
                stopServing()
                desktop.closeWorkspaces()
            } catch (error: Throwable) {
                failure = error
                System.err.println("退出清理未完成：${error.message ?: error.javaClass.simpleName}")
            } finally {
                exitProcess(if (failure == null) 0 else 1)
            }
        }, "reduction-app-exit").apply { isDaemon = false; start() }
    }
    desktop.setExitHandler(::requestApplicationExit)
    installDesktopShutdown(::stopServing, desktop::closeWorkspaces)
    runCatching { desktop.retireLegacyRelaySupervisor() }
    server.createContext("/") { exchange ->
        runCatching { desktop.handle(exchange) }.onFailure {
            // Said in the log: a request that fails without a word leaves nothing to go on.
            System.err.println("${exchange.requestMethod} ${exchange.requestURI} failed: $it")
            exchange.close()
        }
    }
    server.start()
    phone?.start()
    desktop.serverReady()
    println("Reduction 已启动：http://localhost:$port")
    println(if (desktop.usesSystemAudio) "声音和麦克风：这台电脑自己的设备" else "声音和麦克风：没找到系统音频工具，由打开页面的浏览器代劳（运行 platform/wsl/install.sh 可装上）")
    println("数据在 ${data.path}，设置在 ${desktop.configDir.path}")
    Thread.currentThread().join()
}
