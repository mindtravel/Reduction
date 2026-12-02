package com.mindtravel.reduction.personal

import com.mindtravel.reduction.runtime.materials.BlobHash

import com.mindtravel.reduction.runtime.storage.LedgerSql
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

internal const val BLOB_CHUNK = 49152

/** A single ordered query also works on Android's bounded cursor window. */
internal fun LedgerSql.copyOriginal(hash: BlobHash, output: java.io.OutputStream? = null) {
    val size = rows("SELECT size FROM originals WHERE hash=?",hash.value).single().single().toLong()
    val digest = MessageDigest.getInstance("SHA-256")
    var received = 0L
    scan("SELECT part,encoded FROM original_parts WHERE hash=? ORDER BY part", hash.value) { row ->
        val bytes = Base64.getDecoder().decode(row[1])
        check(row[0].toLong() == received / BLOB_CHUNK && bytes.size.toLong() == minOf(BLOB_CHUNK.toLong(),size-received) && bytes.isNotEmpty()) {
            "Missing or invalid original part"
        }
        digest.update(bytes)
        output?.write(bytes)
        received += bytes.size
    }
    check(received==size && BlobHash.fromDigest(digest.digest())==hash) { "Incomplete or corrupt original" }
}

/** Stage successive chunks on the current SQLite connection until the final digest is known. */
internal fun LedgerSql.storeOriginal(input: InputStream): BlobHash {
    execute("CREATE TEMP TABLE IF NOT EXISTS incoming_original(part INTEGER PRIMARY KEY,encoded TEXT NOT NULL)")
    execute("DELETE FROM incoming_original")
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BLOB_CHUNK)
    var size = 0L
    var part = 0
    while (true) {
        var count = 0
        while (count < buffer.size) {
            val n = input.read(buffer, count, buffer.size - count)
            if (n < 0) break
            if (n == 0) {
                val next = input.read()
                if (next < 0) break
                buffer[count++] = next.toByte()
            } else count += n
        }
        if (count == 0) break
        digest.update(buffer, 0, count)
        size += count
        val encoded = Base64.getEncoder().encodeToString(if (count == buffer.size) buffer else buffer.copyOf(count))
        execute("INSERT INTO incoming_original(part,encoded) VALUES(?,?)", (part++).toString(), encoded)
        if (count < buffer.size) break
    }
    val hash = BlobHash.fromDigest(digest.digest())
    if (rows("SELECT size FROM originals WHERE hash=?", hash.value).isEmpty()) {
        execute("INSERT INTO originals(hash,size) VALUES(?,?)", hash.value, size.toString())
        execute("INSERT INTO original_parts SELECT ?,part,encoded FROM incoming_original", hash.value)
    }
    execute("DELETE FROM incoming_original")
    return hash
}

internal class OriginalInputStream(private val hash: BlobHash, private val part: (Int) -> ByteArray?) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var index = 0
    private var bytes = ByteArray(0)
    private var offset = 0
    private var done = false
    private var closed = false

    private fun availableChunk(): Boolean {
        check(!closed)
        if (offset < bytes.size) return true
        if (done) return false
        val next = part(index++)
        if (next == null) {
            if (BlobHash.fromDigest(digest.digest()) != hash) throw IOException("Incomplete or corrupt original")
            done = true
            return false
        }
        bytes = next
        check(bytes.isNotEmpty())
        digest.update(bytes)
        offset = 0
        return true
    }

    override fun read(): Int = if (availableChunk()) bytes[offset++].toInt() and 255 else -1
    override fun read(destination: ByteArray, off: Int, len: Int): Int {
        require(off >= 0 && len >= 0 && off <= destination.size - len)
        if (len == 0) return 0
        if (!availableChunk()) return -1
        val count = minOf(len, bytes.size - offset)
        bytes.copyInto(destination, off, offset, offset + count)
        offset += count
        return count
    }
    override fun close() {
        closed = true
        bytes = ByteArray(0)
    }
}
