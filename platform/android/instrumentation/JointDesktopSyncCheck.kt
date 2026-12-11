package com.mindtravel.reduction.platform.android

import android.content.Context
import android.os.Bundle
import com.mindtravel.reduction.platform.android.app.AndroidLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.UUID

/** Uses the shipped sync codec, card repository and Android SQLite with a new private fixture library. */
internal fun checkJointDesktopSync(context: Context, args: Bundle): JSONObject {
    check(context.packageName == "com.mindtravel.deepseekassistant.debug")
    val port = requireNotNull(args.getString("port")).toInt().also { require(it in 1..65535) }
    val run = UUID.fromString(args.getString("run")).toString()
    val code = requireNotNull(args.getString("invitation"))
    val directory = Files.createTempDirectory(context.cacheDir.toPath(), "joint-sync-").toFile()
    var phase = "join"
    class InterruptedReply : IOException()
    fun request(route: String, body: JSONObject? = null): JSONObject {
        val endpoint = if (route == "control") "control/exchange" else "personal/$route"
        val connection = URL("http://127.0.0.1:$port/$run/$endpoint").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-Reduction", "1")
            connection.setRequestProperty("X-Test-Phase", phase)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            if (connection.responseCode == 503 && connection.getHeaderField("X-Test-Interruption") == "once")
                throw InterruptedReply()
            check(connection.responseCode == 200) { "Desktop $route returned HTTP ${connection.responseCode}" }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }
    try {
        val database = File(directory, "personal.sqlite3")
        val store = PersonalStore(AndroidLedger(database))
        val cards = CardRepository(store, File(directory, "cards"))
        val sync = SealedPersonalExchange(store)
        val health = request("health")
        check(health.getString("protocol") == PersonalWire.PROTOCOL)
        val library = LibraryId(health.getString("library"))
        val peer = BlobHash.of(run.toByteArray()).value
        val join = sync.requestInvitation(code, library, peer)
        val pairing = sync.finishInvitation(join, request("join", join.packet)) { true }
        fun exchange(client: SealedPersonalExchange) {
            repeat(16) {
                val applied = client.transfer(pairing, { true }) { packet, part ->
                    request(if (part) "parts" else "exchange", packet)
                }
                if (!applied.more) return
            }
            error("The fixture did not converge within 16 exchanges")
        }
        phase = "receive"
        exchange(sync)
        val desktopCard = cards.idOf("Desktop-$run")
        check(cards.read(desktopCard.value)?.contains("from-desktop-$run") == true)
        val desktopAttachment = cards.listAttachments(desktopCard.value).single()
        val incoming = cards.openOriginal(desktopAttachment.id).use { it.readBytes() }
        check(incoming.contentEquals(ByteArray(320137) { (it * 37 + 11).toByte() }))

        val renamed = "Renamed-$run"
        check(cards.moveThroughEditor(desktopCard.value, renamed))
        val phoneCard = cards.create("Phone-$run", "<p>from-phone-$run</p>")
        val outgoing = ByteArray(210071) { (it * 19 + 7).toByte() }
        val phoneAttachment = cards.attach(phoneCard.value, "phone.bin", "application/octet-stream", outgoing.inputStream())
        phase = "phone-edit"
        try {
            exchange(sync)
            error("The configured lost response was not observed")
        } catch (_: InterruptedReply) {
            // The server received the request. Reopen the local library before retrying.
        }
        phase = "retry"
        val reopened = PersonalStore(AndroidLedger(database))
        val restored = SealedPersonalExchange(reopened)
        check(restored.pairing(library, peer) == pairing)
        exchange(restored)
        exchange(restored)
        check(reopened.findByTitle(renamed).single().id == desktopCard)
        check(reopened.findByTitle("Phone-$run").single().id == phoneCard)
        fun task(action: String, args: JSONObject): Any {
            val query = JSONObject().put("protocol","workspace-control-v1").put("operation","task")
                .put("credential",pairing.identity).put("action",action).put("args",args)
            val call = restored.controlRequest(pairing,query)
            val reply = restored.controlReply(call,request("control",call.packet))
            return reply.get("value")
        }
        val workspaces = task("directory",JSONObject()) as org.json.JSONArray
        val workspace = (0 until workspaces.length()).map(workspaces::getJSONObject).single { it.getString("id") == "joint-workspace" }
        val scope = JSONObject().put("project",workspace.getString("id")).put("scope",workspace.getString("scope"))
        val tasks = (task("tasks",JSONObject(scope.toString()).put("overview",false)) as JSONObject).getJSONArray("items")
        val completed = (0 until tasks.length()).map(tasks::getJSONObject).single { it.getInt("number") == 41 }
        val detail = task("record",JSONObject(scope.toString()).put("kind","task").put("number",completed.getInt("number"))) as JSONObject
        check(detail.getString("result") == "delivered-$run")
        return JSONObject().put("status", "passed").put("run", run)
            .put("workspace",workspace.getString("id")).put("taskNumber",completed.getInt("number")).put("taskResult",detail.getString("result"))
            .put("desktopCard", desktopCard.value).put("phoneCard", phoneCard.value)
            .put("phoneAttachment", phoneAttachment.id.value)
            .put("desktopAttachmentSha256", BlobHash.of(incoming).value)
            .put("phoneAttachmentSha256", BlobHash.of(outgoing).value)
            .put("retriedAfterLostReply", true).put("pairingRestored", true)
    } finally {
        directory.deleteRecursively()
    }
}

private fun CardRepository.moveThroughEditor(id: String, target: String): Boolean {
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "move").put("cardId", id)
        .put("revision", snapshot.getString("revision")).put("path", target)
    return JSONObject(submitCardWrite(request.toString())).getString("status") == "moved"
}
