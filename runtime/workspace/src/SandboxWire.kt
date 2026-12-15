package com.mindtravel.reduction.runtime.workspace

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The one request the native helpers read. Both platforms use the same field names; Linux adds the
 * named mounts and exclusions, Windows names the writable SIDs and the card bin.
 */
object SandboxWire {
    fun windows(policy: SandboxPolicy, argv: List<String>, card: SandboxCardServer?): JSONObject =
        JSONObject().put("op", "execute")
            .put("cwd", policy.cwd.canonicalPath)
            .put("argv", JSONArray(argv))
            .put("environment", JSONObject(policy.environment))
            .apply { policy.timeoutMillis?.let { put("timeoutMs", it) } }
            .put("outputLimitBytes", SupervisedSandbox.OUTPUT_LIMIT_BYTES)
            .put("writable", JSONArray(policy.writableRoots.map { it.canonicalPath }.distinct()))
            .put("readable", JSONArray(policy.mounts.filter { !it.writable }.map { it.source.canonicalPath }.distinct()))
            .put("unrestricted", policy.fullAccess)
            .put("scratch", policy.scratch.canonicalPath)
            .apply { policy.stateRoot?.let { put("stateRoot", it.canonicalPath) } }
            .apply { policy.cardBin?.let { put("bin", it.canonicalPath) } }
            .apply {
                card?.let {
                    put("callback", JSONObject().put("kind", "http").put("url", it.location).put("token", it.token))
                }
            }

    fun linux(policy: SandboxPolicy, argv: List<String>, card: SandboxCardServer?): JSONObject =
        JSONObject()
            .put("op", "execute")
            .put("identity", (policy.writableRoots.firstOrNull() ?: policy.cwd).path)
            .put("mounts", JSONArray(policy.mounts.map { mount ->
                JSONObject().put("path", mount.target).put("source", mount.source.path)
                    .put("writable", mount.writable).put("protectGit", mount.protectGit)
            }))
            .put("excluded", JSONArray(policy.excluded.mapNotNull { sandboxExclusion(it, policy.mounts) }.distinct()))
            .put("hidden", JSONArray(policy.hiddenRoots.map { it.path }.distinct()))
            .put("unrestricted", policy.fullAccess)
            .put("scratch", policy.scratch.path)
            .put("cwd", policy.cwd.path)
            .put("argv", JSONArray(argv))
            .put("environment", JSONObject(policy.environment))
            .apply { policy.timeoutMillis?.let { put("timeoutMs", it) } }
            .put("outputLimitBytes", SupervisedSandbox.OUTPUT_LIMIT_BYTES)
            .apply {
                card?.let {
                    put("callback", JSONObject().put("kind", "socket").put("name", it.location).put("token", it.token))
                    it.cli?.let { text -> put("cli", text) }
                }
            }
    /** A host path inside [mounts], named the way the sandbox sees it; null when it is not mounted. */
    private fun sandboxExclusion(file: File, mounts: List<SandboxMount>): String? {
        val path = file.toPath()
        // A nested authorized root is itself a mount, but the outer writable mount must still
        // hide it: skip the mount whose source is the excluded path and use its outer mount.
        val mount = mounts.filter { path.startsWith(it.source.toPath()) }
            .filter { it.source.toPath() != path }
            .maxByOrNull { it.source.path.length } ?: return null
        val relative = mount.source.toPath().relativize(path)
        if (relative.toString().isEmpty()) return null
        return mount.target.trimEnd('/') + "/" + relative.toString().replace(File.separatorChar, '/')
    }
}

/**
 * The one-time card endpoints. Windows uses loopback HTTP; Linux uses a Unix socket. The
 * transport thread only queues a frame and waits for the reply; [pump] runs the dispatcher on
 * the shell's own thread, so a nested card call keeps its owning invocation.
 */
object SandboxCards {
    private class Pending(val body: String) {
        val reply = java.util.concurrent.CompletableFuture<JSONObject>()
    }

    private class Endpoint(private val channel: SandboxCardChannel) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Pending>()
        fun request(body: String): JSONObject {
            val pending = Pending(body)
            queue.put(pending)
            return pending.reply.get(60, java.util.concurrent.TimeUnit.SECONDS)
        }
        fun pump() {
            while (true) {
                val pending = queue.poll() ?: return
                pending.reply.complete(dispatch(channel, pending.body))
            }
        }
    }

    fun http(channel: SandboxCardChannel): SandboxCardServer {
        val endpoint = Endpoint(channel)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "workspace-card-http").apply { isDaemon = true }
        }
        server.executor = executor
        server.createContext("/card") { exchange ->
            val reply = runCatching { endpoint.request(exchange.requestBody.readBytes().toString(UTF_8)) }
                .getOrElse { JSONObject().put("ok", false).put("text", it.message.orEmpty()) }
            val bytes = reply.toString().toByteArray(UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val location = "http://${server.address.address.hostAddress}:${server.address.port}/card"
        return object : SandboxCardServer {
            override val location = location
            override val token = channel.token
            override fun pump() = endpoint.pump()
            override fun close() {
                runCatching { server.stop(0) }
                executor.shutdownNow()
            }
        }
    }

    fun socket(channel: SandboxCardChannel): SandboxCardServer {
        val endpoint = Endpoint(channel)
        val directory = Files.createTempDirectory("rc-")
        val target = directory.resolve("c.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(target))
        val worker = thread(isDaemon = true, name = "workspace-card-socket") {
            try {
                server.accept().use { connection ->
                    val buffer = java.nio.ByteBuffer.allocate(1 shl 16)
                    val line = StringBuilder()
                    while (!line.contains('\n')) {
                        buffer.clear()
                        if (connection.read(buffer) < 0) break
                        buffer.flip()
                        val chunk = ByteArray(buffer.remaining()); buffer.get(chunk)
                        line.append(String(chunk, UTF_8))
                    }
                    val reply = endpoint.request(line.toString().substringBefore('\n'))
                    val bytes = (reply.toString() + "\n").toByteArray(UTF_8)
                    val out = java.nio.ByteBuffer.wrap(bytes)
                    while (out.hasRemaining()) connection.write(out)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { server.close() }
                deleteTree(directory)
            }
        }
        return object : SandboxCardServer {
            override val location = target.toString()
            override val token = channel.token
            override val cli = channel.cli
            override fun pump() = endpoint.pump()
            override fun close() {
                runCatching { server.close() }
                runCatching { worker.interrupt() }
                deleteTree(directory)
            }
        }
    }

    private fun dispatch(channel: SandboxCardChannel, body: String): JSONObject {
        val frame = runCatching { JSONObject(body) }.getOrElse { return JSONObject().put("ok", false).put("text", "invalid") }
        if (frame.optString("token") != channel.token) return JSONObject().put("ok", false).put("text", "unauthorized")
        frame.remove("token")
        return runCatching { channel.dispatch(frame) }
            .getOrElse { JSONObject().put("ok", false).put("text", it.message.orEmpty()) }
    }

    private fun deleteTree(directory: Path) {
        runCatching {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
