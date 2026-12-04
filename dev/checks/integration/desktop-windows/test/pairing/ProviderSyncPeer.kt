package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** A separate installation for the desktop browser's live provider-revocation contract. */
object ProviderSyncPeer {
    @JvmStatic fun main(args: Array<String>) {
        val (directory, base, action) = args.toList()
        val endpoint = URI(base)
        require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1")
        val http = HttpClient.newHttpClient()
        fun send(route: String, body: JSONObject? = null): JSONObject {
            val request = HttpRequest.newBuilder(endpoint.resolve(route)).header("X-Reduction","1")
            if (body != null) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            val response = http.send(request.build(),HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "$route returned ${response.statusCode()}" }
            return JSONObject(response.body())
        }
        val store = PersonalStore(JdbcLedger(File(directory,"peer.sqlite3")))
        val exchange = SealedPersonalExchange(store)
        val library = LibraryId(send("/personal/health").getString("library"))
        val phone = BlobHash.of("synthetic-provider-peer".toByteArray()).value
        val pair = exchange.pairing(library,phone) ?: exchange.saveDirectPairing(
            send("/personal/pair",JSONObject().put("library",library.value).put("phone",phone)),library,phone) { true }
        val settings = LibrarySettings(store)
        val packages = CapabilityPackages(File(directory,"plugins")).also { it.bindLibrary(settings) }
        fun publish(manifest: JSONObject, action: String = "install") =
            packages.manage(JSONObject().put("action",action).put("manifest",manifest))
        fun activate(manifest: JSONObject) =
            packages.manage(JSONObject().put("id",manifest.getString("id")).put("enabled",true))
        fun gaze() = settings.sharedPackages().single { it.getString("id") == "ext-sync-gaze" }
        when (action) {
            "baseline" -> Unit
            "update" -> {
                val original = gaze()
                publish(original)
                publish(original.put("version",2),"update")
                settings.select("public-card","block-private")
            }
            "revoke" -> {
                val other = gaze().put("id","ext-peer-gaze").put("version",1)
                publish(other)
                activate(other)
                val privacy = JSONObject().put("apiVersion",1).put("id","ext-peer-privacy").put("kind","privacy")
                    .put("version",1).put("name","Peer privacy").put("description","Fixture")
                    .put("provider",JSONObject().put("redact",JSONArray().put("internal")))
                publish(privacy)
                activate(privacy)
            }
            else -> error("Unknown test action")
        }
        exchange.transfer(pair,{true}) { packet, part -> send(if (part) "/personal/parts" else "/personal/exchange",packet) }
        if (action == "baseline") check(settings.selection("gaze") == gaze().getString("id") && gaze().getInt("version") == 1)
    }
}
