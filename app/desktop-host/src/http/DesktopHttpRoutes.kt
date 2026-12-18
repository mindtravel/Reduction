package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureCoordinator
import com.mindtravel.reduction.app.desktophost.capture.PageSpeech
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotations
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.app.desktophost.host.McpInstallFailure
import com.mindtravel.reduction.app.desktophost.host.WorkspaceFolderPicker
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.pairing.DesktopPhoneRoutes
import com.mindtravel.reduction.runtime.platform.MicrophoneInput

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles


import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure






import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.tool.search.research.ArxivPaper

import com.mindtravel.reduction.app.desktopcommon.host.TaskHarness
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.util.Base64
import com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.util.concurrent.Semaphore
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

private fun workspaceErrorMessage(error: Throwable): String {
    val cause = error.cause
    if (cause != null && (error is CompletionException || error is ExecutionException)) return workspaceErrorMessage(cause)
    return error.message ?: "任务操作失败"
}

/** Recording the source must never prevent the card list from refreshing after a transfer. */
internal fun notifyTransferChanges(
    result: PersonalExchange.Result,
    recordSource: (List<String>, CardChangeSource) -> Unit,
    onChange: (String) -> Unit
) {
    if (result.cards.isNotEmpty())
        runCatching { recordSource(result.cards, CardChangeSource.device()) }
    onChange("")
}

/** Local HTTP authorization, endpoint selection and request limits. */
internal class DesktopHttpRoutes(
    private val port: Int,
    private val data: java.io.File,
    private val sync: SealedPersonalExchange,
    private val page: PageLink,
    private val petState: (Long?) -> String,
    private val resources: DesktopHttpResources,
    private val assistantAuthorization: String,
    private val annotationReaders: Semaphore,
    private val annotations: PenAnnotations,
    private val diagnosticLog: DiagnosticLog,
    private val conversation: Conversation,
    private val toolPlugins: ToolPlugins,
    private val activeHarness: () -> TaskHarness,
    private val microphones: MicrophoneInput?,
    private val captures: CaptureCoordinator,
    private val settings: DesktopSettings,
    private val speech: SpeechController,
    private val routingGateway: ChatGateway,
    private val cardSources: CardSources,
    private val integrationConfig: IntegrationConfig,
    private val phoneAssistant: PhoneAssistantEndpoint,
    private val chat: ChatController,
    private val cards: CardRepository,
    private val cardFiles: CardFiles,
    private val personalStore: PersonalStore,
    private val workspaceTask: (String, JSONObject) -> String?,
    private val bridge: DesktopBridge,
    private val memos: MemoStore,
    private val appearance: LibraryAppearance,
    private val pageSpeech: PageSpeech,
    private val answerApproval: (String, Boolean) -> JSONObject,
    private val stopDesktop: () -> Boolean = { false },
    private val firstPaint: () -> Unit,
    private val taskHarnessSettings: (JSONObject) -> JSONObject,
    private val saveRoleModels: (JSONObject) -> JSONObject,
    private val asrReady: ()->Boolean = { settings.load().apiKey.isNotBlank() },
    private val onPhonePaired: (SealedPersonalExchange.Pairing) -> Unit = {},
    private val onPhoneRemoved: (String) -> Unit = {},
    private val requestExit: (Boolean) -> JSONObject = { JSONObject().put("status", "exiting") },
    private val updatePageExitWork: (JSONObject) -> JSONObject = { JSONObject().put("ok", true) },
) {
    private val updateRoutes by lazy { DesktopUpdateRoutes(data, port, pairing = { sync.currentPairing() }) }
    private val phoneRoutes by lazy {
        DesktopPhoneRoutes(sync, updateRoutes, ::applyTransfer, onPhonePaired,
            authorizePeer = phoneAssistant::authorizeLibraryPeer,
            handleControl = { identity, clear, size -> phoneAssistant.handle(identity, clear, size) })
    }

    private fun applyTransfer(result: PersonalExchange.Result) {
        page.gazeSelection(toolPlugins.broadcastGazeBinding())
        conversation.reloadPersonalMessages()
        memos.onChange()
        appearance.onChange()
        notifyTransferChanges(result, cards::recordChangeSource) { cards.onChange(it) }
        if (result.conflicts.isNotEmpty()) page.onPersonalConflict(result.conflicts.size)
    }

    private fun headersOf(exchange: HttpExchange): Map<String, String> =
        exchange.requestHeaders.entries.associate { it.key.lowercase() to (it.value.firstOrNull() ?: "") }

    private fun readPhoneBody(exchange: HttpExchange, path: String): ByteArray? {
        val limit = DesktopPhoneRoutes.bodyLimit(path)
        val bytes = exchange.requestBody.readNBytes(limit + 1)
        if (bytes.size > limit) {
            replyJson(exchange, 413, "{}")
            return null
        }
        return bytes
    }

    private fun writePhoneReply(exchange: HttpExchange, reply: DesktopPhoneRoutes.Reply) {
        for ((key, value) in reply.headers) exchange.responseHeaders.set(key, value)
        exchange.sendResponseHeaders(reply.status, if (reply.body.isEmpty()) -1 else reply.body.size.toLong())
        if (reply.body.isNotEmpty()) exchange.responseBody.use { it.write(reply.body) }
    }

    private fun handleLocalPhone(exchange: HttpExchange, rawPath: String, rawQuery: String?): Boolean {
        if (!exchange.remoteAddress.address.isLoopbackAddress || !phoneRoutes.isPhonePath(rawPath)) return false
        val hasBody = exchange.requestMethod != "GET" && exchange.requestMethod != "HEAD"
        val body = if (hasBody) readPhoneBody(exchange, rawPath) ?: return true else ByteArray(0)
        val reply = phoneRoutes.handle(exchange.requestMethod, rawPath, rawQuery, headersOf(exchange), body, fromRelay = false)
            ?: return false
        writePhoneReply(exchange, reply)
        return true
    }

    fun handlePhone(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        val headers = exchange.requestHeaders
        if (!exchange.remoteAddress.address.isLoopbackAddress || !phoneRoutes.isPhonePath(path) ||
            headers["Host"]?.size != 1 || (headers["Origin"]?.size ?: 0) > 1 ||
            !LocalOrigin.allows(exchange.localAddress.port, headers.getFirst("Host"), headers.getFirst("Origin"))) {
            replyJson(exchange, 404, "{}"); return
        }
        if (!handleLocalPhone(exchange, path, exchange.requestURI.rawQuery)) replyJson(exchange, 404, "{}")
    }

    fun handleRelayPhone(method: String, target: String, headers: Map<String, String>, body: ByteArray): DesktopPhoneRoutes.Reply? {
        val separator = target.indexOf('?')
        val path = if (separator < 0) target else target.substring(0, separator)
        val query = if (separator < 0) null else target.substring(separator + 1)
        if (!phoneRoutes.isPhonePath(path)) return null
        return phoneRoutes.handle(method, path, query, headers, body, fromRelay = true)
    }

    fun handle(exchange: HttpExchange, listenerPort: Int = port) {
        val headers=exchange.requestHeaders
        val path = exchange.requestURI.path
        val origin = headers.getFirst("Origin")
        val opaqueGazeAsset = origin == "null" && exchange.requestMethod == "GET" &&
            path.startsWith("/gaze-webgazer/vendor/") && ".." !in path
        if (headers["Host"]?.size!=1 || (headers["Origin"]?.size ?: 0)>1 ||
            !LocalOrigin.allows(listenerPort,headers.getFirst("Host"),if (opaqueGazeAsset) null else origin)) {
            return replyJson(exchange,403,"{}")
        }
        if (phoneRoutes.isPhonePath(path)) {
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            if (handleLocalPhone(exchange, path, exchange.requestURI.rawQuery)) return
        }
        if (exchange.requestMethod == "GET" && path == "/events") return page.serve(exchange)
        if (exchange.requestMethod == "GET" && path == "/pet") {
            val after = exchange.requestURI.rawQuery.orEmpty().split('&')
                .firstOrNull { it.startsWith("after=") }?.removePrefix("after=")?.toLongOrNull()
            return replyJson(exchange, 200, petState(after))
        }
        if (exchange.requestMethod == "GET" && path == "/runtime-identity.json") {
            val identity = DesktopRuntime.platform.ui.packageIdentity() ?: return replyJson(exchange, 404, "{}")
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            return replyJson(exchange, 200, identity.toString())
        }
        if (exchange.requestMethod == "GET" && path.startsWith(DesktopSourceHtml.ROUTE)) {
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            val file = runCatching {
                cardSources.html(path.removePrefix(DesktopSourceHtml.ROUTE), settings.load())
            }.getOrElse { return replyJson(exchange, 404, "{}") }
            return DesktopSourceHtml.serve(exchange, file)
        }
        if (exchange.requestMethod == "GET") return resources.serveFile(exchange, path)
        // Only this page may give orders: a request from any other site cannot carry this header.
        if (exchange.requestHeaders.getFirst("X-Reduction") != "1") return replyJson(exchange, 403, "{}")
        if (path == "/startup/painted" && exchange.requestMethod == "POST") {
            firstPaint()
            return replyJson(exchange,200,"{}")
        }
        if (path == "/exit") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            val raw = exchange.requestBody.readNBytes(1025)
            if (raw.size > 1024) return replyJson(exchange, 413, "{}")
            val confirm = try {
                if (raw.isEmpty()) false else JSONObject(raw.toString(Charsets.UTF_8)).optBoolean("confirm", false)
            } catch (_: org.json.JSONException) { return replyJson(exchange, 400, "{}") }
            exchange.responseHeaders.set("Cache-Control", "no-store")
            return replyJson(exchange, 200, requestExit(confirm).toString())
        }
        if (path == "/exit/work") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            val raw = exchange.requestBody.readNBytes(65537)
            if (raw.size > 65536) return replyJson(exchange, 413, "{}")
            return try {
                val body = JSONObject(raw.toString(Charsets.UTF_8))
                replyJson(exchange, 200, updatePageExitWork(body).toString())
            } catch (_: org.json.JSONException) { replyJson(exchange, 400, "{}") }
        }
        if (path == "/task-harness") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            val bytes = exchange.requestBody.readNBytes(1025)
            if (bytes.size > 1024) return replyJson(exchange, 413, "{}")
            return try {
                replyJson(exchange, 200, taskHarnessSettings(JSONObject(bytes.toString(Charsets.UTF_8))).toString())
            } catch (error: Exception) {
                replyJson(exchange, 400, JSONObject().put("error", error.message ?: error.javaClass.simpleName).toString())
            }
        }
        if (path == "/task-harness/models") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            val bytes = exchange.requestBody.readNBytes(65537)
            if (bytes.size > 65536) return replyJson(exchange, 413, "{}")
            return try {
                replyJson(exchange, 200, saveRoleModels(JSONObject(bytes.toString(Charsets.UTF_8))).toString())
            } catch (error: Exception) {
                replyJson(exchange, 400, JSONObject().put("error", error.message ?: error.javaClass.simpleName).toString())
            }
        }
        if (path == "/pet/annotation") {
            exchange.responseHeaders.set("Cache-Control","no-store")
            if (exchange.requestMethod != "POST") return replyJson(exchange,405,"{}")
            if (origin != null || !exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange,403,"{}")
            if (!headers.getFirst("Content-Type").orEmpty().substringBefore(';').trim().equals("application/json",true))
                return replyJson(exchange,415,"{}")
            if (!annotationReaders.tryAcquire()) return replyJson(exchange,429,"{}")
            try {
                val raw = exchange.requestBody.readNBytes(PenAnnotations.MAX_BODY + 1)
                if (raw.size > PenAnnotations.MAX_BODY) return replyJson(exchange,413,"{}")
                val input = org.json.JSONTokener(raw.toString(Charsets.UTF_8))
                val request = input.nextValue()
                require(request is JSONObject && input.nextClean() == 0.toChar())
                return replyJson(exchange,200,annotations.handle(request).toString())
            } catch (e: PenAnnotations.Rejected) {
                return replyJson(exchange,e.status,JSONObject().put("error",e.message).toString())
            } catch (e: IllegalArgumentException) {
                return replyJson(exchange,400,"{\"error\":\"圈画请求无效\"}")
            } catch (e: org.json.JSONException) {
                return replyJson(exchange,400,"{\"error\":\"圈画请求无效\"}")
            } finally {
                annotationReaders.release()
            }
        }
        if (path.startsWith("/diagnostics/")) {
            if (exchange.requestMethod != "POST") return replyJson(exchange,405,"{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress || headers.getFirst("Authorization") != assistantAuthorization)
                return replyJson(exchange,403,"{}")
            exchange.responseHeaders.set("Cache-Control","no-store")
            val raw = exchange.requestBody.readNBytes(16385)
            if (raw.size > 16384) return replyJson(exchange,413,"{}")
            return try {
                val args = JSONObject(raw.toString(Charsets.UTF_8))
                if (path == "/diagnostics/evidence-bytes") {
                    val reference = args.getJSONObject("ref")
                    diagnosticLog.copyEvidence(reference, java.io.OutputStream.nullOutputStream())
                    exchange.responseHeaders.set("Content-Type", "application/octet-stream")
                    exchange.sendResponseHeaders(200, reference.getLong("bytes"))
                    exchange.responseBody.use { diagnosticLog.copyEvidence(reference, it) }
                    return
                }
                val result = when(path) {
                    "/diagnostics/status" -> diagnosticLog.status()
                    "/diagnostics/catalog" -> JSONObject().put("version", com.mindtravel.reduction.logging.diagnostics.DiagnosticContract.VERSION)
                        .put("profiles", JSONArray(com.mindtravel.reduction.logging.diagnostics.DiagnosticContract.profiles.toList()))
                        .put("events", com.mindtravel.reduction.logging.diagnostics.DiagnosticContract.catalog())
                    "/diagnostics/verify", "/diagnostics/report" -> {
                        val report = diagnosticLog.verifyTrace(args.getString("traceId")) { request ->
                            val personal = conversation.diagnosticEvidence(request)
                            if (personal.optBoolean("verified")) personal
                            else if (request.optString("eventType").startsWith("plugin.configuration.")) toolPlugins.configurationEvidence(request)
                            else JSONObject().put("verified", false).put("reason", "No current workspace receipt is attached to this diagnostic event")
                        }
                        if (path == "/diagnostics/report") diagnosticLog.persistVerification(report) else report
                    }
                    "/diagnostics/legacy-trace" -> diagnosticLog.readLegacyTraceReport(args.getString("traceId"))
                    "/diagnostics/traces" -> JSONObject().put("traces",JSONArray(diagnosticLog.traceIds()))
                    "/diagnostics/trace" -> diagnosticLog.readTraceReport(args.getString("traceId"))
                    "/diagnostics/evidence" -> JSONObject().put("base64",Base64.getEncoder().encodeToString(diagnosticLog.readEvidence(args.getJSONObject("ref"))))
                    else -> return replyJson(exchange,404,"{}")
                }
                replyJson(exchange,200,result.toString())
            } catch (_: IllegalArgumentException) { replyJson(exchange,400,"{}") }
              catch (_: org.json.JSONException) { replyJson(exchange,400,"{}") }
              catch (_: java.io.IOException) { replyJson(exchange,503,"{\"error\":\"evidence_unavailable\"}") }
        }
        if (path == "/capture/v2/microphones") {
            val settings = microphones ?: return replyJson(exchange, 404, "{}")
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            val bytes = exchange.requestBody.readNBytes(1025)
            if (bytes.size > 1024) return replyJson(exchange, 413, "{}")
            return try {
                replyJson(exchange, 200, settings.settings(JSONObject(bytes.toString(Charsets.UTF_8))).toString())
            } catch (error: CaptureFailure) {
                replyJson(exchange, error.status, JSONObject().put("error", error.code).toString())
            } catch (_: IllegalArgumentException) {
                replyJson(exchange, 400, "{}")
            } catch (_: org.json.JSONException) {
                replyJson(exchange, 400, "{}")
            } catch (_: Exception) {
                replyJson(exchange, 503, "{}")
            }
        }
        if (path.startsWith("/capture/v2/")) {
            try {
                val result = if (path.startsWith("/capture/v2/audio/")) {
                    require(exchange.requestMethod == "PUT")
                    val bytes = exchange.requestBody.readNBytes(CaptureCoordinator.MAX_AUDIO_BYTES+1)
                    require(bytes.size <= CaptureCoordinator.MAX_AUDIO_BYTES)
                    captures.upload(path.removePrefix("/capture/v2/audio/"),
                        headers.getFirst("X-Capture-Owner").orEmpty(),headers.getFirst("X-Capture-Epoch").orEmpty(),
                        headers.getFirst("X-Capture-Token").orEmpty(),bytes)
                } else {
                    require(exchange.requestMethod == "POST")
                    val bytes = exchange.requestBody.readNBytes(16_385)
                    require(bytes.size <= 16_384)
                    val request = JSONObject(bytes.toString(Charsets.UTF_8))
                    when {
                        path == "/capture/v2/realtime/models" -> JSONObject().put("models",captures.realtimeModels())
                        path == "/capture/v2/realtime/session" -> captures.realtimeCommand(request)
                        path == "/capture/v2/owners" -> captures.register(request)
                        path.matches(Regex("/capture/v2/owners/[a-f0-9-]{36}/renew")) -> captures.renew(path.split('/')[4],request)
                        path == "/capture/v2/commands" -> {
                            if (request.optString("action") == "Begin") {
                                if (request.optString("purpose") == "Annotation" && !toolPlugins.annotationAvailable()) throw CaptureFailure("PluginDisabled",403)
                                if (request.optString("purpose") != "Realtime" && !asrReady()) throw CaptureFailure("NotConfigured")
                            }
                            captures.command(request)
                        }
                        else -> throw CaptureFailure("UnknownCaptureRoute",404)
                    }
                }
                return replyJson(exchange,200,result.toString())
            } catch (error: CaptureFailure) {
                return replyJson(exchange,error.status,JSONObject().put("error",error.code).toString())
            } catch (error: IllegalArgumentException) {
                return replyJson(exchange,400,JSONObject().put("error","InvalidCaptureRequest").toString())
            } catch (error: org.json.JSONException) {
                return replyJson(exchange,400,JSONObject().put("error","InvalidCaptureRequest").toString())
            }
        }
        if (path == "/model/v1/responses") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (headers.getFirst("Authorization") == null) {
                exchange.responseHeaders.set("WWW-Authenticate", "Bearer realm=\"Reduction\"")
                return replyJson(exchange, 401, "{}")
            }
            if (headers.getFirst("Authorization") != assistantAuthorization) return replyJson(exchange, 403, "{}")
            val limit = 48 * 1024 * 1024
            val body = exchange.requestBody.readNBytes(limit + 1)
            if (body.size > limit) return replyJson(exchange, 413, "{}")
            val result = try {
                val signal = com.mindtravel.reduction.runtime.api.CancelSignal()
                com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(200,
                    mapOf("Content-Type" to listOf("application/json; charset=utf-8")),
                    com.mindtravel.reduction.runtime.chat.protocol.HarnessProtocol.respond(
                        JSONObject(body.toString(Charsets.UTF_8)), settings.load().roleModels, routingGateway, signal).toString())
            } catch (error: Exception) {
                val status = when (error) {
                    is IllegalArgumentException, is org.json.JSONException -> 400
                    is com.mindtravel.reduction.runtime.api.HttpStatusException -> error.status
                    is com.mindtravel.reduction.runtime.api.NetworkException -> 503
                    else -> 502
                }
                return replyJson(exchange, status, JSONObject().put("error", JSONObject()
                    .put("code", if (status == 400) "invalid_request" else "model_error")
                    .put("message", error.message?.take(180) ?: "模型请求失败")).toString())
            }
            val bytes = result.body.toByteArray(Charsets.UTF_8)
            result.headers.forEach { (name, values) -> exchange.responseHeaders[name] = values }
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.sendResponseHeaders(result.statusCode, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            return
        }
        if (path == "/card-source/pdf" || path == "/card-source/arxiv") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            val arxiv = path == "/card-source/arxiv"
            if (arxiv && !toolPlugins.permits("arxiv_pdf")) return replyJson(exchange, 403, "{}")
            val raw = exchange.requestBody.readNBytes(16385)
            if (raw.size > 16384) return replyJson(exchange, 413, "{}")
            val pdf = runCatching {
                if (arxiv) {
                    val id = ArxivPaper.pin(raw.decodeToString())
                    exchange.responseHeaders.set("X-Arxiv-Id", id)
                    val paper = try {
                        ArxivPaper.forReader(id, cards::resolve, cards::openOriginal)
                    } catch (_: IllegalStateException) {
                        return replyJson(exchange, 409, """{"error":"paper_conflict"}""")
                    }
                    paper.existing?.let { card ->
                        exchange.responseHeaders.set("Cache-Control","no-store")
                        return replyJson(exchange, 200, JSONObject().put("cardId",card.value).put("name",paper.name).toString())
                    }
                    requireNotNull(paper.bytes)
                } else {
                    val args = bridgeArguments(raw)
                    cardSources.readPdf(args.getString(0), args.getString(1), settings.load())
                }
            }.getOrElse { return replyJson(exchange, 400, """{"error":"pdf_unavailable"}""") }
            exchange.responseHeaders.set("Content-Type", "application/pdf")
            exchange.responseHeaders.set("Content-Disposition", "attachment")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, pdf.size.toLong())
            exchange.responseBody.use { it.write(pdf) }
            return
        }
        if (path == "/chief/panel") {
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return replyJson(exchange, 403, "{}")
            val raw = exchange.requestBody.readNBytes(WorkspacePanelRequest.MAX_CARRIER_BYTES + 1)
            if (raw.size > WorkspacePanelRequest.MAX_CARRIER_BYTES) return replyJson(exchange, 413, "{}")
            return try {
                val request = WorkspacePanelRequest.parse(JSONObject(String(raw, Charsets.UTF_8)))
                replyJson(exchange, 200, activeHarness().panel(request).toString())
            } catch (failure: Exception) {
                replyJson(exchange, 400, JSONObject().put("error", workspaceErrorMessage(failure)).toString())
            }
        }
        if (path.startsWith("/chief/") || path.startsWith("/assistant/")) {
            val action = path.substringAfterLast('/')
            val personControl = action in setOf("resume","retry","cancel")
            val nativeOnly = action in setOf("submit","report","question","refresh-question-wording")
            val nativeControl = path == "/assistant/$action" && (nativeOnly || personControl)
            if (!nativeControl && (path != "/chief/$action" || nativeOnly)) return replyJson(exchange,404,"{}")
            if (nativeControl && headers.getFirst("Authorization") != assistantAuthorization) return replyJson(exchange,403,"{}")
            if (!nativeControl && personControl && headers.getFirst("X-Reduction")!="1") return replyJson(exchange,403,"{}")
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            val raw = exchange.requestBody.readNBytes(65537)
            if (raw.size > 65536) return replyJson(exchange, 413, "{}")
            return try {
                val args = JSONObject(String(raw, Charsets.UTF_8))
                val result: Any = when (action) {
                    "mcp-account" -> toolPlugins.account(args)
                    "mcp-key" -> synchronized(toolPlugins) { toolPlugins.mcpKey(args) }
                    "tool-plugins" -> synchronized(toolPlugins) {
                        if (args.optString("action") == "gaze-module") {
                            val entry = toolPlugins.packages.active("gaze")
                            require(entry != null && entry.id == args.getString("id") && entry.epoch == args.getString("epoch"))
                            JSONObject().put("wasm",entry.provider.getString("wasm"))
                        } else toolPlugins.settings(args).also {
                            if (args.length() > 0) {
                                if (!toolPlugins.annotationAvailable()) {
                                    annotations.revokeIfDisabled()
                                    captures.revokeAnnotation()
                                }
                                page.gazeSelection(toolPlugins.gazeBinding())
                            }
                        }
                    }
                    "pairing-route" -> toolPlugins.pairingTransport("tailscale") ?: JSONObject.NULL
                    "phone-invitation" -> {
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        val action = args.getString("action")
                        require(args.keySet() == if (action == "replace") setOf("action", "peer") else setOf("action"))
                        when (action) {
                            "create" -> JSONObject().put("code",sync.issueInvitation())
                            "replace" -> JSONObject().put("code",sync.issueInvitation(args.getString("peer")))
                            "cancel" -> { sync.cancelInvitation(); JSONObject().put("ok",true) }
                            else -> error("未知的连接码操作")
                        }
                    }
                    "phone-assistant-settings" -> {
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        val operation = args.getString("action")
                        require(args.keySet() == if (operation == "grant") setOf("action","peer") else setOf("action"))
                        if (operation == "revoke" || operation == "remove") sync.cancelInvitation()
                        if (operation == "remove") {
                            val phone = sync.revokePhone()
                            if (phone != null) onPhoneRemoved(phone)
                        }
                        phoneAssistant.manage(if (operation == "remove") "revoke" else operation,args.optString("peer").ifBlank { null }).also {
                            it.put("invitationPending", sync.hasPendingInvitation())
                            if (operation == "revoke" || operation == "remove") chat.cancelUnauthorized()
                        }
                    }
                    "integration-api-settings" -> integrationConfig.integrationSettings(args)
                    "local-api-settings" -> integrationConfig.localApiSettings(args)
                    "voice-service-settings" -> integrationConfig.voiceServiceSettings(args)
                    "research-settings" -> try {
                        integrationConfig.alphaXivSettings(args)
                    } catch (_: java.io.IOException) {
                        error("无法读写本机插件配置")
                    }
                    "workspaces" -> activeHarness().workspaces()
                    "choose-folder" -> JSONObject().put("path", WorkspaceFolderPicker.choose(
                        args.optString("initial"), headers.getFirst("X-Reduction-Window")?.toLong()
                    ) ?: JSONObject.NULL)
                    "open-folder" -> { activeHarness().openFolder(args.getString("project")); JSONObject().put("ok", true) }
                    "resume", "retry", "cancel" -> activeHarness().change(args.getString("project"), args.getString("id"), action,args.getString("scope"))
                    "paper-original" -> {
                        val bytes = activeHarness().paperOriginal(args.getString("project"), args.getString("id"), args.getString("sha256"))
                        exchange.responseHeaders.set("Content-Type", "application/pdf")
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        exchange.responseHeaders.set("Content-Disposition", "attachment; filename=\"original.pdf\"")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                        return
                    }
                    "submit", "task-submit" -> activeHarness().taskView(action, args, paired = false)
                        ?: error("请从对话发送原始需求和附件，再选择工作区")
                    else -> workspaceTask(action, args) ?: return replyJson(exchange, 404, "{}")
                }
                if (action == "task-original") exchange.responseHeaders.set("Cache-Control","no-store")
                replyJson(exchange, 200, result.toString())
            } catch (e: Exception) {
                if (e.message == null) {
                    System.err.println("Orchestrator $action failed: ${e.javaClass.simpleName}, ${e.stackTrace.take(4).joinToString()}")
                }
                val body = JSONObject().put("error", workspaceErrorMessage(e))
                val failure = sequenceOf(e, e.cause).filterIsInstance<McpInstallFailure>().firstOrNull()
                failure?.url?.let { body.put("url", it) }
                replyJson(exchange, 400, body.toString())
            }
        }
        val body = if (path == "/bridge/submitPictures" || path == "/bridge/submitVoice") {
            if (exchange.requestMethod != "POST") return replyJson(exchange,405,"{}")
            // Base64 expands original bytes; leave bounded room for the JSON envelope and text.
            val limit = (((com.mindtravel.reduction.runtime.api.workflow.OriginAttachment.MAX_BYTES + 2) / 3) * 4 + 1024 * 1024).toInt()
            exchange.requestBody.readNBytes(limit + 1).also { if (it.size > limit) return replyJson(exchange,413,"{}") }
        } else if (path == "/bridge/saveCardSource") {
            if (exchange.requestMethod != "POST") return replyJson(exchange, 405, "{}")
            val limit = 6 * 1_048_576 + 16384
            exchange.requestBody.readNBytes(limit + 1).also {
                if (it.size > limit) return replyJson(exchange, 413, "{}")
            }
        } else exchange.requestBody.readBytes()
        val query = exchange.requestURI.query.orEmpty()
        when {
            path.startsWith("/bridge/") -> bridge.handle(exchange, body)
            path == "/pet/interrupt" -> {
                val saved = conversation.interrupt()
                speech.stop(notify = true)
                if (saved) replyJson(exchange, 200, petState(null))
                else replyJson(exchange, 503, """{"error":"处理已中断，取消状态未能保存，请重试"}""")
            }
            path == "/sync" -> replyJson(exchange, 426, """{"error":"请升级两端 Reduction"}""")
            path == "/audio-done" -> {
                val session = query.takeIf { it.startsWith("session=") }?.substringAfter("=")?.toLongOrNull()?.takeIf { it > 0 } ?: return replyJson(exchange, 400, "Invalid playback session")
                pageSpeech.played(session)
                replyJson(exchange, 200, "{}")
            }
            path == "/audio-observed" -> {
                if (body.size > 4096) return replyJson(exchange, 413, "{}")
                val observed = runCatching { pageSpeech.observed(JSONObject(String(body, Charsets.UTF_8))) }.getOrDefault(false)
                replyJson(exchange, if (observed) 200 else 409, JSONObject().put("accepted", observed).toString())
            }
            path == "/stop-desktop" -> replyJson(exchange, 200, JSONObject().put("stopped", stopDesktop()).toString())
            path == "/approve" -> {
                val answer = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrElse { return replyJson(exchange, 400, "Invalid approval") }
                val id = answer.opt("id") as? String
                val allowed = answer.opt("allowed") as? Boolean
                if (id.isNullOrBlank() || allowed == null || answer.length() != 2) return replyJson(exchange, 400, "Invalid approval")
                replyJson(exchange, 200, answerApproval(id, allowed).toString())
            }
            else -> replyJson(exchange, 404, "{}")
        }
    }

}
