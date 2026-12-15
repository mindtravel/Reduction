package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.runtime.http.ModelHttp

import com.mindtravel.reduction.runtime.model.RoutingChatGateway

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.chat.TestChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun verifyPairedApiModels(temp: File) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    val seen = CopyOnWriteArrayList<Pair<String,JSONObject>>()
    val gotText = CountDownLatch(1)
    val held = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    server.createContext("/v1/chat/completions") { exchange ->
        val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
        val key = exchange.requestHeaders.getFirst("Authorization")
        seen += key to body
        exchange.responseHeaders.set("Content-Type","text/event-stream")
        exchange.sendResponseHeaders(200,0)
        exchange.responseBody.bufferedWriter().use { out ->
            fun frame(delta: JSONObject, reason: String? = null) {
                val choice = JSONObject().put("index",0).put("delta",delta).put("finish_reason",reason)
                out.write("data: " + JSONObject().put("choices",JSONArray().put(choice)) + "\n\n")
                out.flush()
            }
            val last = body.getJSONArray("messages").objects().last()
            when {
                last.optString("content") == "hold" -> {
                    frame(JSONObject().put("content","held"))
                    held.countDown()
                    cancelled.await(10,TimeUnit.SECONDS)
                }
                body.optJSONArray("tools") != null && last.getString("role") == "user" -> {
                    frame(JSONObject().put("content","前段"))
                    check(gotText.await(8,TimeUnit.SECONDS))
                    frame(JSONObject().put("reasoning_content","continuation-fixture"))
                    val tool = JSONObject().put("index",0).put("id","read-one").put("type","function")
                        .put("function",JSONObject().put("name","read_card").put("arguments","{}"))
                    frame(JSONObject().put("tool_calls",JSONArray().put(tool)),"tool_calls")
                }
                else -> frame(JSONObject().put("content","完成"),"stop")
            }
            runCatching { out.write("data: [DONE]\n\n"); out.flush() }
        }
    }
    server.start()
    try {
        val base = "http://127.0.0.1:" + server.address.port + "/v1"
        val model = "deepseek-flash"
        fun role(key:String) = RoleModelProfile("deepseek",mapOf("deepseek" to ModelApi("https://api.deepseek.com",model,key,
            ModelPluginOptions("deepseek",JSONObject().put("max_tokens",101)))))
        var cfg = AppSettings(roleModels=RoleModels(role("desk-assistant"),role("desk-orchestrator"),role("desk-worker")))
        fun peer(name:String) = com.mindtravel.reduction.data.sync.SealedPersonalExchange(
            com.mindtravel.reduction.data.storage.library.PersonalStore(com.mindtravel.reduction.data.storage.JdbcLedger(File(temp,"paired-api-$name.sqlite3"))))
        val desk = peer("desktop")
        val phone = peer("phone")
        val publicKeyHash = "b".repeat(64)
        val library = desk.health().getString("library")
        val invitation = desk.pairDirect(JSONObject().put("phone",publicKeyHash).put("library",library))
        val pair = phone.saveDirectPairing(invitation,com.mindtravel.reduction.data.storage.library.LibraryId(library),publicKeyHash) { true }
        val sender = pair.identity
        val routing = RoutingChatGateway.installed(http = ModelHttp(baseUrl = base))
        val gateway = object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                if (request.messages.last().content == "hold")
                    request.cancellation.onCancel { cancelled.countDown() }.use { routing.stream(request,onEvent) }
                else routing.stream(request,onEvent)
            }
        }
        val endpoint = PhoneAssistantEndpoint(File(temp,"paired-api").apply { mkdirs() },{cfg},{""},{sender},{library},apiGateway=gateway,
            assistantTools={AssistantToolBinding(emptyList(), emptyList())},
            taskView={ _,_ -> error("host management reached") }) { _,_,_ -> error("Workspace factory is unused in model forwarding") }
        fun packet(op:String,id:String) = JSONObject().put("protocol",PhoneAssistantEndpoint.PROTOCOL)
            .put("operation","api-" + op).put("id",id).put("credential",sender)
        fun send(packet:JSONObject, identity:String=sender): JSONObject {
            if (identity != sender) return endpoint.handle(identity,packet,packet.toString().toByteArray().size)
            val outbound = phone.controlRequest(pair,packet)
            val reply = desk.acceptControl(outbound.packet) { peer, clear ->
                check(peer == sender)
                endpoint.handle(peer,clear,clear.toString().toByteArray().size)
            }
            return phone.controlReply(outbound,reply)
        }
        fun inference(role:String, text:String) = JSONObject().put("profile","deepseek").put("model",model)
            .put("inference",JSONObject().put("version",1).put("role",role).put("messages",JSONArray().put(
                JSONObject().put("role","user").put("content",text))))
        fun start(body: JSONObject,id:String = UUID.randomUUID().toString()) = packet("start",id).put("request",body)
        val sample = inference("assistant","fixture prompt")
        check(send(start(sample)).has("error"))
        endpoint.manage("grant",endpoint.manage("status").getString("peer"))
        val publicCatalog = send(JSONObject().put("protocol",PhoneAssistantEndpoint.PROTOCOL).put("operation","notifications")
            .put("credential",sender)).getJSONObject("apiModels")
        check(publicCatalog.keySet() == setOf("assistant","orchestrator") && publicCatalog.keySet().all {
            val entry = publicCatalog.getJSONObject(it)
            val caps = entry.getJSONObject("capabilities")
            entry.keySet() == setOf("profile","model","capabilities") && entry.getString("model") == model &&
                entry.getString("profile") == "deepseek" && caps.getString("source") == "preset" &&
                caps.getJSONArray("inputs").toList() == listOf("text","image") && caps.getJSONArray("outputs").toList() == listOf("text")
        })
        check(send(start(sample),"c".repeat(64)).has("error"))
        for (body in listOf(inference("worker","rejected"),inference("orchestrator","rejected").put("model","other"),
            JSONObject(sample.toString()).put("baseUrl",base),JSONObject(sample.toString()).put("key","foreign"),
            JSONObject(sample.toString()).apply { getJSONObject("inference").put("extensions",JSONObject()) },
            JSONObject(sample.toString()).apply { getJSONObject("inference").put("tools",JSONArray().put(
                ToolSpec("manage_settings","",emptyList()).toJson())) })) check(send(start(body)).has("error"))
        check(seen.isEmpty())
        for (name in listOf("card", "send_request", "manage_settings")) {
            val denied = inference("orchestrator", "rejected")
            denied.getJSONObject("inference").put("tools", JSONArray().put(ToolSpec(name, "", emptyList()).toJson()))
            check(send(start(denied)).has("error"))
        }
        check(seen.isEmpty())

        var lastModelRequestBytes = 0
        fun client(role:PairedModelRole) = PairedApiModel(role,"deepseek",model,
            ModelCapabilities.parse(publicCatalog.getJSONObject(role.wire).getJSONObject("capabilities"))).gateway { bytes, _:CancelSignal, _, emit ->
            val id=UUID.randomUUID().toString()
            val request=start(JSONObject(String(bytes,Charsets.UTF_8)),id)
            lastModelRequestBytes = request.toString().toByteArray(Charsets.UTF_8).size
            repeat(2) { check(!send(request).has("error")) }
            var offset=0
            var result:String?=null
            while (result == null) {
                val page=send(packet("read",id).put("offset",offset)).getJSONObject("value")
                check(!page.has("error")) { page.optString("error") }
                page.getString("delta").takeIf(String::isNotEmpty)?.let { delta ->
                    emit(delta); offset += delta.length
                }
                result=page.opt("result") as? String
            }
            check(!send(packet("close",id)).has("error"))
            check(!result.contains("desk-assistant") && !result.contains("desk-orchestrator") && !result.contains(base))
            result
        }
        var calls=0
        val readCard = object: ChatTool {
            override val spec=ToolSpec("read_card","fixture",emptyList())
            override fun execute(argumentsJson:String):String { calls++; return "phone-only tool result" }
        }
        val tools = ToolRegistry(listOf(readCard))
        val request = ChatRequest("ignored-phone-key",model,listOf(ChatMessage(Role.USER,"ordinary")),emptyList(),
            modelPlugin="deepseek",apiBase="https://phone.invalid")
        var reply=""
        ChatSession(client(PairedModelRole.ASSISTANT),networkAttempts=1).run(request,tools,object:TestChatCallbacks() {
            override fun onToken(text:String) { if (text.contains("前段")) gotText.countDown() }
            override fun onCompleted(text:String) { reply=text }
            override fun onFailed(message:String) = error(message)
        })
        check(calls == 1 && reply.contains("完成") && seen.size == 2)
        check(seen.all { it.first == "Bearer desk-assistant" && it.second.getInt("max_tokens") == 101 })
        val continuation = seen.last().second.getJSONArray("messages").objects()
        check(continuation.last().getString("content") == "phone-only tool result")
        check(continuation.single { it.optString("role") == "assistant" }.getString("reasoning_content") == "continuation-fixture")
        client(PairedModelRole.ORCHESTRATOR).stream(request) {}
        check(seen.last().first == "Bearer desk-orchestrator")
        val orchestratorReads = ToolRegistry(listOf(readCard, object : ChatTool {
            override val spec = ToolSpec("search_cards", "fixture search", emptyList())
            override fun execute(argumentsJson: String) = "fixture metadata"
        }))
        val beforeOrchestrator = seen.size
        reply = ""
        ChatSession(client(PairedModelRole.ORCHESTRATOR), networkAttempts = 1).run(request, orchestratorReads, object : TestChatCallbacks() {
            override fun onCompleted(text: String) { reply = text }
            override fun onFailed(message: String) = error(message)
        })
        check(calls == 2 && reply.contains("完成") && seen.size == beforeOrchestrator + 2)
        check(seen.drop(beforeOrchestrator).all { it.first == "Bearer desk-orchestrator" })
        check(seen.last().second.getJSONArray("messages").objects().last().getString("content") == "phone-only tool result")
        // Three 3-MiB originals exceed the paired 12-MiB request limit if all are inlined.
        val imageStore = com.mindtravel.reduction.data.storage.library.PersonalStore(
            com.mindtravel.reduction.data.storage.JdbcLedger(File(temp,"paired-large-image-originals.sqlite3")))
        val imageHistory = com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository(imageStore,File(temp,"paired-large-image-context"))
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==")
        val imageBytes = (1..3).map { index -> png + ByteArray(3 * 1024 * 1024 - png.size) { index.toByte() } }
        val originalFiles = imageBytes.mapIndexed { index, bytes ->
            com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.Original("image-$index.png","image/png",bytes)
        }
        check(imageHistory.load {}.save(com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.Snapshot(listOf(
            com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.Entry("paired-images","user","inspect originals",1,originals=originalFiles)),0,emptySet()),false) ==
            com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.SaveResult.SAVED)
        val manifest = imageHistory.attachmentManifest(imageHistory.dispatchOrigin("paired-images",1)).value
        val originalImageMessages = listOf(ChatMessage(Role.USER,
            "inspect originals\n" + manifest, images=imageBytes.mapIndexed { index, bytes ->
                ChatImage("image-$index.png","image/png",java.util.Base64.getEncoder().encodeToString(bytes))
            }))
        val beforeImages = seen.size
        check(runCatching { client(PairedModelRole.ASSISTANT).stream(request.copy(messages=originalImageMessages)) {} }.isFailure)
        check(seen.size == beforeImages) { "The paired size guard must reject the oversized request before upstream inference" }
        val imageMessages = com.mindtravel.reduction.plugin.standard.chat.context.InlineImageBudget.messages(originalImageMessages)
        check(imageMessages.single().images.size == 1)
        client(PairedModelRole.ASSISTANT).stream(request.copy(messages=imageMessages)) {}
        check(lastModelRequestBytes < 12 * 1024 * 1024)
        check(seen.size == beforeImages + 1 && seen.last().first == "Bearer desk-assistant")
        val upstreamImages = seen.last().second.getJSONArray("messages").objects().last().getJSONArray("content").objects()
        check(upstreamImages.count { it.getString("type") == "image_url" } == 1)
        val savedImages = imageStore.messages().single().attachments
        check(savedImages.size == 3 && savedImages.map { it.id }.toSet().size == 3)
        savedImages.forEachIndexed { index, attachment ->
            check(manifest.contains(attachment.id.value) && manifest.contains(attachment.content.value))
            check(imageHistory.original("paired-images",attachment.id.value)!!.second.use { it.readBytes() }.contentEquals(imageBytes[index]))
        }

        val changed=UUID.randomUUID().toString()
        check(!send(start(inference("orchestrator","scope"),changed)).has("error"))
        var position=0
        do {
            val frame=send(packet("read",changed).put("offset",position)).getJSONObject("value")
            position += frame.getString("delta").length
            check(!frame.has("error"))
        } while (!frame.has("result"))
        cfg=cfg.copy(roleModels=cfg.roleModels.copy(orchestrator=role("changed-key")))
        check(send(packet("read",changed).put("offset",0)).has("error"))
        val run=UUID.randomUUID().toString()
        val oldScope = send(start(inference("assistant","hold"),run)).getJSONObject("value").getString("scope")
        check(held.await(8,TimeUnit.SECONDS))
        endpoint.manage("revoke")
        check(cancelled.await(5,TimeUnit.SECONDS) && send(packet("read",run).put("offset",0)).has("error"))
        check(send(start(sample)).has("error"))
        endpoint.manage("grant",endpoint.manage("status").getString("peer"))
        check(send(start(JSONObject(sample.toString()).put("scope",oldScope))).has("error"))
        println("PASS paired API role, local HTTP credentials, incremental text, tool continuation, restricted fields, model replacement and revocation")
    } finally { gotText.countDown(); cancelled.countDown(); server.stop(0) }
}
