package com.mindtravel.reduction.plugin.tool.support

import com.mindtravel.reduction.runtime.api.io.SavePolicy
import com.mindtravel.reduction.runtime.api.io.UserFile
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val MAX_INTEGRATION_VALUE_CHARS = 8192

private fun privateTemp(directory: File): File {
    val parent = directory.toPath()
    val temp = if (Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null) {
        Files.createTempFile(parent, ".plugins-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    } else Files.createTempFile(parent, ".plugins-", ".tmp")
    Files.getFileAttributeView(temp, AclFileAttributeView::class.java)?.let { view ->
        val owner = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.owner)
            .setPermissions(java.util.EnumSet.allOf(AclEntryPermission::class.java)).build()
        view.acl = listOf(owner)
    }
    return temp.toFile()
}

/** Top-level keys are independent entries; all of them survive a save of any one of them. */
private val integrationFile = UserFile<JSONObject>(
    name = "integrations.json",
    writes = 1,
    reads = 1..1,
    default = { JSONObject() },
    parse = { it },
    render = { it },
    onUnreadableSave = SavePolicy.Refuse,
    report = { System.err.println(it) },
    tempFile = ::privateTemp
)

/**
 * Per-machine settings for the optional integrations. Values are read from the
 * saved settings file. The file holds credentials, so it is kept
 * beside the desktop settings (0600 when the host can set permissions) and never
 * rendered into a card.
 */
class IntegrationConfig(private val file: File, private val sealCredential: ((String)->String)? = null,
    private val openCredential: ((String)->String)? = null) {
    @Volatile var onRealtimeChanged: () -> Unit = {}

    private fun fileValues(): JSONObject = integrationFile.read(file)

    private val invocationValues = ThreadLocal<JSONObject>()

    /** Keep credentials and their destinations from the same revision throughout a tool call. */
    fun <T> withSavedValues(operation: () -> T): T {
        if (invocationValues.get() != null) return operation()
        invocationValues.set(fileValues())
        return try { operation() } finally { invocationValues.remove() }
    }

    fun get(name: String): String = (invocationValues.get() ?: fileValues()).optString(name).trim()

    fun has(name: String): Boolean = get(name).isNotBlank()

    fun source(name: String): String = when {
        has(name) -> "本机私有配置 $name"
        else -> "未配置 $name"
    }

    @Synchronized fun integrationSettings(input: JSONObject): JSONObject {
        val values = fileValues()
        val id=input.getString("id")
        if(input.getString("action")=="save") {
            SavedIntegrationFields.edit(id,input,values)
            integrationFile.save(file,values)
        } else require(input.getString("action")=="read")
        return SavedIntegrationFields.status(id,fileValues())
    }

    fun localApi(id: String): LocalApiConnection = LocalApiConnection.read(id, fileValues(), openCredential)

    /** The one reader of the desktop's speech-provider choice. */
    fun voiceService(): VoiceService = VoiceService.read(fileValues(), openCredential)

    @Synchronized fun voiceServiceSettings(input: JSONObject): JSONObject {
        val values = integrationFile.read(file)
        val before = VoiceService.read(values, openCredential)
        if (input.getString("action") == "read") return before.status()
        require(input.getString("action") == "save")
        val revision = input.opt("revision")
        require((revision is Int || revision is Long) && (revision as Number).toLong() == before.revision) {
            "配置已改变，请重新读取"
        }
        before.update(input, values, sealCredential)
        integrationFile.save(file, values)
        return VoiceService.read(fileValues(), openCredential).status()
    }

    @Synchronized fun localApiSettings(input: JSONObject): JSONObject {
        val values = integrationFile.read(file)
        val id = input.getString("id")
        val before = LocalApiConnection.read(id, values, openCredential)
        if (input.getString("action") == "read") return before.status()
        require(input.getString("action") == "save")
        val revision=input.opt("revision")
        require((revision is Int || revision is Long) && (revision as Number).toLong()==before.revision) { "配置已改变，请重新读取" }
        before.update(input, values, sealCredential)
        integrationFile.save(file,values)
        if(id=="realtime")onRealtimeChanged()
        return LocalApiConnection.read(id, fileValues(), openCredential).status()
    }

    val fileName: String get() = file.name

    companion object {
        const val ALPHAXIV_KEY = "REDUCTION_ALPHAXIV_API_KEY"
    }

    private fun alphaXivStatus(): JSONObject {
        val source = when {
            has(ALPHAXIV_KEY) -> "file"
            else -> "none"
        }
        return JSONObject().put("source",source)
    }

    /** This route exposes one credential's presence. Secret values never enter its response. */
    @Synchronized fun alphaXivSettings(input: JSONObject): JSONObject {
        val action = input.opt("action")
        if (action == "status") return alphaXivStatus()
        require(action == "save" || action == "clear") { "未知的研究插件设置操作" }
        val token = if (action == "save") {
            val value = (input.opt("key") as? String)?.trim().orEmpty()
            require(value.length in 1..MAX_INTEGRATION_VALUE_CHARS && value.all { it.code in 33..126 }) { "请输入有效的 alphaXiv API Key" }
            value
        } else null
        val values = integrationFile.read(file)
        if (token == null && !values.has(ALPHAXIV_KEY)) return alphaXivStatus()
        if (token == null) values.remove(ALPHAXIV_KEY) else values.put(ALPHAXIV_KEY,token)

        integrationFile.save(file,values)
        return alphaXivStatus()
    }
}

fun writePrivateText(target:java.nio.file.Path, text:String) {
    val parent = Files.createDirectories(target.toAbsolutePath().parent)
    val tmp = privateTemp(parent.toFile()).toPath()
    try {
        Files.writeString(tmp,text)
        Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    } finally { Files.deleteIfExists(tmp) }
}

/** One HTTP client and one browser-like identity for all three integrations. */
object IntegrationHttp {
    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    val client: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    fun get(
        url: String,
        http: HttpClient? = null,
        headers: Map<String, String> = emptyMap(),
        timeout: Duration = Duration.ofSeconds(15)
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(url.trim()))
            .timeout(timeout)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        for ((name, value) in headers) if (value.isNotBlank()) builder.header(name, value)
        return (http ?: client).send(builder.GET().build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    }

    fun post(
        url: String,
        body: String,
        contentType: String,
        http: HttpClient? = null,
        headers: Map<String, String> = emptyMap(),
        timeout: Duration = Duration.ofSeconds(15)
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(url.trim()))
            .timeout(timeout)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Content-Type", contentType)
        for ((name, value) in headers) if (value.isNotBlank()) builder.header(name, value)
        return (http ?: client).send(
            builder.POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)
        )
    }
}

/** A host and port parsed from a configured address, without its path or query. */
data class Endpoint(val host: String, val port: Int, val secure: Boolean)

fun parseEndpoint(raw: String): Endpoint {
    val uri = runCatching { URI.create(raw.trim()) }
        .getOrElse { throw IllegalArgumentException("地址格式不对") }
    val scheme = uri.scheme?.lowercase()
    require(scheme == "http" || scheme == "https") { "地址必须以 http:// 或 https:// 开头" }
    val host = uri.host?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("地址缺少主机名")
    val secure = scheme == "https"
    return Endpoint(host, if (uri.port > 0) uri.port else if (secure) 443 else 80, secure)
}

data class ReachResult(val reachable: Boolean, val detail: String)

/**
 * A connection attempt only: the socket is opened and closed. Nothing is written to the
 * service, which is what makes this safe to use for a connectivity check on a webhook.
 */
fun probeTcp(endpoint: Endpoint, timeoutMillis: Int = 4_000): ReachResult = try {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMillis)
    }
    ReachResult(true, "TCP ${endpoint.host}:${endpoint.port} 可达")
} catch (t: Throwable) {
    ReachResult(false, "TCP ${endpoint.host}:${endpoint.port} 不可达（${t.javaClass.simpleName}）")
}

fun nowText(): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.now())

/** Error text that cannot echo a configured address (and so a token in its query). */
fun safeFailure(t: Throwable, secrets: List<String> = emptyList()): String {
    var text = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    for (secret in secrets) if (secret.isNotBlank()) text = text.replace(secret, "<已隐藏>")
    text = text.replace(Regex("""\?[^\s]*"""), "?…")
    return text.take(240)
}

/** A boolean argument that also accepts the string "true", which some models send. */
fun JSONObject.flag(name: String): Boolean =
    optBoolean(name, false) || optString(name).trim().equals("true", ignoreCase = true)
