package com.mindtravel.reduction.runtime.loading.settings

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** The configuration owner calls this under its existing writer lock. Recovery never rewrites configuration. */
class PluginConfigurationReceipts(private val owner: File, private val storeId: String,
    private val diagnosticLog: () -> DiagnosticLog? = { DiagnosticLog.current },
    private val boundary: (String) -> Unit = {}) {
    private val directory=File(owner,"plugin-configuration-receipts/v1/$storeId")
    init { require(storeId.matches(Regex("[a-z][a-z0-9-]{0,63}"))) }

    fun write(observed: PluginDiagnostics, action: String, target: ByteArray, state: JSONObject,
                       read: () -> ByteArray?, persist: () -> Unit) {
        recover(read)
        val metadata=observed.metadata(action,state)
        val folder=File(directory,observed.operationId).apply { mkdirs() }
        val intent=JSONObject().put("formatVersion",1).put("storeId",storeId).put("operationId",observed.operationId)
            .put("identity",metadata.getString("identity")).put("action",action).put("preparedAtUtc",Instant.now().toString())
            .put("previousSha256",read()?.let(::digest) ?: "absent").put("configurationSha256",digest(target))
        immutable(File(folder,"diagnostic-intent.json"),metadata.toString().toByteArray())
        immutable(File(folder,"intent.json"),intent.toString().toByteArray())
        observed.pendingRegistered=true
        boundary("pending")
        var applied=false
        try {
            persist();applied=true
            boundary("committed")
            val actual=read()
            check(actual!=null && digest(actual)==intent.getString("configurationSha256")) { "Plugin configuration readback does not match committed bytes" }
            val receipt=receipt(folder,intent,digest(actual),"readback_after_atomic_replace",true)
            boundary("receipt")
            deliver(folder,intent,receipt)
        } catch(error:Exception) {
            observed.context?.failure("plugin.configuration.interrupted",error,JSONObject().put("operationId",observed.operationId).put("configurationWriteReturned",applied))
            // The immutable intent remains available. A receipt/logging failure does not roll back an already applied setting.
            if(!applied) throw error
        }
    }

    /** Must run before another owner write can replace the pending operation's current version. */
    fun recover(read: () -> ByteArray?): Int {
        if(!directory.isDirectory)return 0
        var count=0
        for(folder in directory.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }) {
            val intentFile=File(folder,"intent.json")
            if(!intentFile.isFile)continue
            try {
                val intent=JSONObject(intentFile.readText());check(intent.getInt("formatVersion")==1 && intent.getString("storeId")==storeId)
                val previous=receipts(folder).firstOrNull()
                val saved=previous ?: run {
                    val hash=read()?.let(::digest) ?: "absent"
                    val matched=hash==intent.getString("configurationSha256")
                    receipt(folder,intent,hash,if(matched) "recovered_target_readback" else "pending_target_not_observed",matched)
                }
                if(deliver(folder,intent,saved))count++
            } catch(error:Exception) {
                System.err.println("Plugin configuration recovery incomplete for "+folder.name+": "+error.javaClass.simpleName)
            }
        }
        return count
    }

    private fun receipt(folder: File, intent: JSONObject, actual: String, observation: String, committed: Boolean): JSONObject {
        val record=JSONObject(intent.toString()).put("receiptId",UUID.randomUUID().toString()).put("readbackAtUtc",Instant.now().toString())
            .put("readbackSha256",actual).put("committedReadback",committed).put("observation",observation)
            .put("writeObserved",observation=="readback_after_atomic_replace").put("originalCommitTime","not_observed")
        val bytes=canonical(record).toByteArray(Charsets.UTF_8)
        immutable(File(folder,"receipts/${digest(bytes)}.json"),bytes)
        return record
    }
    private fun receipts(folder: File): List<JSONObject> = File(folder,"receipts").listFiles().orEmpty().filter { it.extension=="json" }.sortedBy { it.name }.mapNotNull { file ->
        runCatching { val bytes=file.readBytes();check(digest(bytes)==file.nameWithoutExtension);JSONObject(bytes.toString(Charsets.UTF_8)).also { check(it.getInt("formatVersion")==1) } }.getOrNull()
    }
    private fun deliver(folder: File, intent: JSONObject, record: JSONObject): Boolean {
        if(File(folder,"delivered.json").isFile)return false
        val log=diagnosticLog() ?: return false
        val metadata=JSONObject(File(folder,"diagnostic-intent.json").readText())
        val requestEvents=metadata.getJSONArray("requests")
        for(i in 0 until requestEvents.length()) if(log.publish(requestEvents.getJSONObject(i))==null)return false
        val delivery=File(folder,"delivery.json")
        val prepared=if(delivery.isFile) JSONObject(delivery.readText()) else {
            val observer=PluginDiagnostics.restore(log,metadata)
            val reference=reference(record)
            val event=if(record.getBoolean("committedReadback")) {
                val stateRef=metadata.optJSONObject("stateRef")
                val state=try { checkNotNull(stateRef);JSONObject(log.readEvidence(stateRef).toString(Charsets.UTF_8)) }
                    catch(_:Exception) { JSONObject().put("representation","original_state_evidence_unavailable").putOpt("missingEvidence",stateRef) }
                observer.savedEvent(intent.getString("action"),state,record,reference)
            } else observer.unknownEvent(intent.getString("action"),record,reference)
            checkNotNull(event).also { immutable(delivery,it.toString().toByteArray(Charsets.UTF_8)) }
        }
        boundary("event_prepared")
        if(log.publish(prepared)==null)return false
        boundary("event_published")
        val delivered=File(folder,"delivered.json")
        if(!delivered.exists()) immutable(delivered,JSONObject().put("eventId",prepared.getString("eventId"))
            .put("dataSha256",prepared.getJSONObject("dataRef").getString("sha256")).toString().toByteArray())
        return true
    }
    private fun reference(record: JSONObject): JSONObject = JSONObject().put("kind","plugin_configuration_owner_receipt")
        .put("formatVersion",1).put("storeId",storeId).put("operationId",record.getString("operationId"))
        .put("receiptDigest",digest(canonical(record).toByteArray(Charsets.UTF_8)))

    companion object {
        /** Reads an immutable owner receipt, never compares an old event with the newer live configuration. */
        fun businessEvidence(owner: File, request: JSONObject): JSONObject {
            if(request.optString("eventType")!="plugin.configuration.saved")return JSONObject().put("verified",false)
            return runCatching {
                val data=request.getJSONObject("data");val ref=data.getJSONObject("businessReceipt")
                val store=ref.getString("storeId");val operation=ref.getString("operationId");val hash=ref.getString("receiptDigest")
                require(ref.getString("kind")=="plugin_configuration_owner_receipt" && ref.getInt("formatVersion")==1)
                require(store.matches(Regex("[a-z][a-z0-9-]{0,63}")) && UUID.fromString(operation).toString()==operation && hash.matches(Regex("[a-f0-9]{64}")))
                val folder=File(owner,"plugin-configuration-receipts/v1/$store/$operation")
                val bytes=File(folder,"receipts/$hash.json").readBytes();check(digest(bytes)==hash)
                val record=JSONObject(bytes.toString(Charsets.UTF_8));val delivery=JSONObject(File(folder,"delivery.json").readText())
                check(record.getInt("formatVersion")==1 && record.getBoolean("committedReadback"))
                check(record.getString("storeId")==store && record.getString("operationId")==operation)
                check(request.getJSONObject("businessRefs").getString("operationId")==operation)
                check(record.getString("configurationSha256")==data.getString("configurationSha256") && record.getString("configurationSha256")==record.getString("readbackSha256"))
                check(delivery.getString("eventId")==request.getString("eventId") && delivery.getJSONObject("dataRef").getString("sha256")==request.getJSONObject("dataRef").getString("sha256"))
                JSONObject().put("verified",true).put("evidence",JSONObject(record.toString()).put("source","immutable_owner_receipt").put("receiptDigest",hash).put("historicalVersion",true))
            }.getOrElse { JSONObject().put("verified",false).put("reason",it.javaClass.simpleName) }
        }
        fun digest(bytes: ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fun canonical(value: Any?): String = when(value) {
            null,JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",","{","}") { JSONObject.quote(it)+":"+canonical(value.get(it)) }
            is org.json.JSONArray -> (0 until value.length()).joinToString(",","[","]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
        private fun immutable(file: File, bytes: ByteArray) {
            file.parentFile.mkdirs()
            if(file.exists()) { check(file.readBytes().contentEquals(bytes)) { "Immutable plugin configuration record conflict" };return }
            val temporary=File.createTempFile(".pending-",".tmp",file.parentFile)
            RandomAccessFile(temporary,"rw").use { it.write(bytes);it.fd.sync() }
            Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
