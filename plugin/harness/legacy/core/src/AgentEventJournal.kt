package com.mindtravel.reduction.plugin.harness.legacy.core

import com.mindtravel.reduction.runtime.api.workflow.StaffExecutionReceipt
import com.mindtravel.reduction.runtime.api.model.ChatImage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/**
 * Sequence tracks stdout line order, then terminal diagnostics, receipt, attachments and outcome.
 * Buffered stderr cannot establish the wall-clock order between the two process streams.
 * The programmatic consumer ACKs independently of delivery of the summary to the conversation.
 */
class AgentEventJournal(private val directory: File?) {
    private val memory = mutableMapOf<Int, JSONObject>()
    companion object { private val lock = Any() }

    fun observe(number: Int, progress: StaffExecutionReceipt.Progress) = access(number) { state ->
        val entries = state.getJSONArray("events")
        var count = 0
        fun event(kind: String, value: String, image: ChatImage? = null) {
            val seq = ++count
            if (seq <= entries.length()) {
                val prior = entries.getJSONObject(seq - 1)
                check(prior.getString("kind") == kind && prior.getString("value") == value &&
                    (image == null || prior.getString("data") == image.base64)) { "Executor rewrote event $number/$seq" }
                return
            }
            check(!state.optBoolean("terminal")) { "Events appended after terminal event" }
            val item = JSONObject().put("seq", seq).put("kind", kind).put("value", value)
            if (image != null) item.put("data", image.base64).put("name", image.name).put("mediaType", image.mediaType)
            entries.put(item)
        }
        val before = entries.length()
        progress.sourceEvents.forEach { event("stdout", it) }
        if (progress.state != StaffExecutionReceipt.State.RUNNING) {
            progress.diagnostics.forEach { event("stderr", it) }
            progress.mountWarnings.forEach { event("warning", it) }
            progress.errors.filterNot { it in progress.sourceEvents }.forEach { event("error", it) }
            if (progress.resultFile.isNotEmpty()) event("receipt", progress.resultFile)
            progress.images.sortedBy { it.name }.forEach { image ->
                val digest = MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(image.base64))
                event("artifact", "sha256/" + digest.joinToString("") { "%02x".format(it) }, image)
            }
            progress.skippedImages.sorted().forEach { event("artifact_skipped", it) }
            event("terminal", progress.exitCode?.toString() ?: progress.state.name)
            check(count == entries.length()) { "Terminal snapshot lost recorded events" }
            state.put("terminal", true)
        }
        before != entries.length()
    }

    /** Only the oldest unacknowledged event is offered, with an immutable run/sequence ID. */
    fun next(number: Int): JSONObject {
        lateinit var result: JSONObject
        access(number) { state ->
            val cursor = state.optInt("cursor")
            val entries = state.getJSONArray("events")
            result = JSONObject().put("run", number).put("cursor", cursor).put("terminal", state.optBoolean("terminal"))
            entries.optJSONObject(cursor)?.let { item ->
                val copy = JSONObject(item.toString())
                copy.remove("data")
                result.put("event", copy.put("id", "$number/${cursor + 1}"))
            }
            false
        }
        return result
    }

    fun acknowledge(number: Int, sequence: Int) = access(number) { state ->
        val cursor = state.optInt("cursor")
        require(sequence > 0 && sequence <= cursor + 1 && sequence <= state.getJSONArray("events").length()) {
            "Out-of-order acknowledgement of $number/$sequence after $cursor"
        }
        if (sequence > cursor) state.put("cursor", sequence)
        sequence > cursor
    }

    /** A read-only transcript of saved events. Binary attachments stay in the artifact store. */
    fun transcript(number:Int):JSONObject {
        val result=JSONObject()
        access(number) { state ->
            val entries=state.getJSONArray("events")
            val text=JSONArray()
            for(i in 0 until entries.length()){
                val item=entries.getJSONObject(i)
                val copy=JSONObject()
                for(key in item.keys())if(key!="data")copy.put(key,item.get(key))
                if(item.has("data"))copy.put("encodedChars",item.getString("data").length)
                text.put(copy)
            }
            result.put("events",text).put("terminal",state.optBoolean("terminal")).put("cursor",state.optInt("cursor"))
            false
        }
        return result
    }

    fun artifact(number: Int, sequence: Int): ChatImage {
        lateinit var image: ChatImage
        access(number) { state ->
            val item = state.getJSONArray("events").getJSONObject(sequence - 1)
            require(item.getString("kind") == "artifact") { "Event has no image" }
            image = ChatImage(item.getString("name"), item.getString("mediaType"), item.getString("data"))
            false
        }
        return image
    }

    private fun empty() = JSONObject().put("cursor", 0).put("events", JSONArray())

    private fun access(number: Int, change: (JSONObject) -> Boolean) {
        require(number > 0)
        synchronized(lock) {
            if (directory == null) {
                val state = JSONObject((memory[number] ?: empty()).toString())
                if (change(state)) memory[number] = state
                return
            }
            Files.createDirectories(directory.toPath())
            RandomAccessFile(File(directory, "$number.lock"), "rw").use { guard ->
                guard.channel.lock().use {
                    val file = File(directory, "$number.json")
                    val state = if (file.exists()) JSONObject(file.readText()) else empty()
                    if (change(state)) {
                        val tmp = File.createTempFile("event-", ".tmp", directory)
                        try {
                            FileOutputStream(tmp).use { out ->
                                out.write(state.toString().toByteArray(Charsets.UTF_8))
                                out.fd.sync()
                            }
                            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } finally { tmp.delete() }
                    }
                }
            }
        }
    }
}
