package com.mindtravel.reduction.app.desktophost.pairing

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Execution identities are business receipts. Diagnostic availability never authorizes a replay. */
internal class PhoneModelRequestClaims(private val directory: File) {
    fun claim(owner: UUID, requestId: UUID, fingerprint: String): Claim {
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
        val folder = File(directory, "v1/$owner")
        privateDirectory(folder)
        val claim = File(folder, "$requestId.claim.json")
        val receipt = File(folder, "$requestId.receipt.json")
        val record = JSONObject().put("version", 1).put("authorizationGeneration", owner.toString())
            .put("transportRequestId", requestId.toString()).put("requestDigest", fingerprint)
            .put("claimedAtUtc", Instant.now().toString())
        try { create(claim, record) } catch (_: FileAlreadyExistsException) {
            // A partial claim is also retained and refused: it cannot prove the previous invocation did not start.
            val previous = runCatching { JSONObject(claim.readText()) }.getOrNull()
            require(previous?.optInt("version") == 1 && previous.optString("authorizationGeneration") == owner.toString() &&
                previous.optString("transportRequestId") == requestId.toString() && previous.optString("requestDigest") == fingerprint) {
                "手机模型请求登记已存在且身份或摘要不一致，请保留原件核对"
            }
            val ended = runCatching { JSONObject(receipt.readText()) }.getOrNull()
            error(if (ended?.optInt("version") == 1 && ended.optBoolean("localExecutionEnded"))
                "手机模型请求已有执行回执，不能重复执行同一请求" else "手机模型请求已登记但缺少结束回执，请先核对原执行")
        }
        return Claim(record, receipt)
    }

    class Claim internal constructor(private val record: JSONObject, private val receipt: File) {
        fun finish(outcome: String, result: String?, failure: Throwable?): JSONObject {
            require(outcome in setOf("returned", "failed", "cancelled"))
            val completed = JSONObject(record.toString()).put("outcome", outcome).put("localExecutionEnded", true)
                .put("observedAtUtc", Instant.now().toString()).putOpt("exceptionType", failure?.javaClass?.name)
                .putOpt("resultSha256", result?.let { digest(it.toByteArray(Charsets.UTF_8)) })
            create(receipt, completed)
            return JSONObject(completed.toString()).put("receiptPath", receipt.absolutePath)
        }
    }

    companion object {
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private fun privateDirectory(folder: File) {
            Files.createDirectories(folder.toPath())
            try { Files.setPosixFilePermissions(folder.toPath(), PosixFilePermissions.fromString("rwx------")) }
            catch (_: UnsupportedOperationException) { /* Windows inherits the host configuration ACL. */ }
        }
        private fun create(file: File, value: JSONObject) {
            FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                try { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
                catch (_: UnsupportedOperationException) { /* Windows inherits the host configuration ACL. */ }
                val bytes = ByteBuffer.wrap(value.toString().toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
        }
    }
}
