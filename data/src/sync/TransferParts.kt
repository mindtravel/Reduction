package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.BLOB_CHUNK
import com.mindtravel.reduction.data.storage.library.copyOriginal
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Transfer staging is device-local. Only the receipt transaction publishes originals and record mounts. */
internal class TransferParts(private val db: LedgerSql) {
    fun wanted(scope: String): Set<BlobHash> =
        db.rows("SELECT hash FROM transfer_objects WHERE scope=?", scope).mapTo(mutableSetOf()) { BlobHash(it.single()) }

    fun prepare(scope: String, hashes: Set<BlobHash>): Map<BlobHash,Int> {
        val old = wanted(scope)
        for (hash in old - hashes) {
            db.execute("DELETE FROM transfer_parts WHERE scope=? AND hash=?",scope,hash.value)
            db.execute("DELETE FROM transfer_objects WHERE scope=? AND hash=?",scope,hash.value)
        }
        for (hash in hashes - old)
            db.execute("INSERT INTO transfer_objects(scope,hash) VALUES(?,?)",scope,hash.value)
        // Keep the last durable offset, including when the process or SSH connection restarted.
        return db.rows("""SELECT t.hash,t.next FROM transfer_objects t LEFT JOIN originals o ON o.hash=t.hash
            WHERE t.scope=? AND t.verified=0 AND o.hash IS NULL""",scope).associate { BlobHash(it[0]) to it[1].toInt() }
    }

    /** Includes verified staging from an earlier attempt and excludes already installed originals. */
    fun pendingOriginals(scope: String): Int = db.rows("""
        SELECT COUNT(*) FROM transfer_objects t
        WHERE t.scope=? AND NOT EXISTS (SELECT 1 FROM originals o WHERE o.hash=t.hash)
    """,scope).single().single().toInt()

    fun permits(scope: String, hash: BlobHash) =
        db.rows("SELECT 1 FROM transfer_objects WHERE scope=? AND hash=?",scope,hash.value).isNotEmpty()

    fun page(hash: BlobHash, first: Int): JSONObject {
        val size = db.rows("SELECT size FROM originals WHERE hash=?", hash.value).single().single().toLong()
        val count = (size + BLOB_CHUNK - 1) / BLOB_CHUNK
        require(first >= 0 && (first < count || first == 0 && count == 0L))
        val rows = db.rows("SELECT part,encoded FROM original_parts WHERE hash=? AND part>=? ORDER BY part LIMIT 16",hash.value,first.toString())
        check(rows.size.toLong() == minOf(16L,count-first))
        val parts = JSONArray()
        rows.forEachIndexed { i,row ->
            check(row[0].toInt() == first+i)
            // Avoid platform-specific JSON slash escaping for arbitrary binary input.
            parts.put(row[1].replace('/','_'))
        }
        return JSONObject().put("first",first).put("parts",parts).put("end",first+rows.size.toLong()==count)
    }

    fun stage(scope: String, hash: BlobHash, page: JSONObject): Boolean {
        PersonalWire.fields(page,"first","parts","end")
        val first = page.getInt("first")
        val end = page.get("end") as Boolean
        val parts = page.getJSONArray("parts")
        require(first >= 0 && parts.length() in 0..16 && (parts.length()>0 || first==0 && end))
        val state = db.rows("SELECT next,verified FROM transfer_objects WHERE scope=? AND hash=?",scope,hash.value).single()
        require(state[0].toInt()==first && state[1]=="0") { "Unexpected original offset" }
        for (i in 0 until parts.length()) {
            val encoded = (parts.get(i) as String).replace('_','/')
            require(encoded.length in 4..(BLOB_CHUNK/3*4))
            val length = Base64.getDecoder().decode(encoded).size
            require(length == BLOB_CHUNK || end && i==parts.length()-1 && length in 1..BLOB_CHUNK)
            db.execute("INSERT INTO transfer_parts VALUES(?,?,?,?)",scope,hash.value,Math.addExact(first,i).toString(),encoded)
        }
        val next = Math.addExact(first,parts.length())
        if (end) {
            val digest = MessageDigest.getInstance("SHA-256")
            db.scan("SELECT encoded FROM transfer_parts WHERE scope=? AND hash=? ORDER BY part",scope,hash.value) {
                digest.update(Base64.getDecoder().decode(it.single()))
            }
            if (BlobHash.fromDigest(digest.digest())!=hash) {
                // Commit this reset so a repaired source can retry from byte zero.
                db.execute("DELETE FROM transfer_parts WHERE scope=? AND hash=?",scope,hash.value)
                db.execute("UPDATE transfer_objects SET next=0,verified=0 WHERE scope=? AND hash=?",scope,hash.value)
                return false
            }
        }
        db.execute("UPDATE transfer_objects SET next=?,verified=? WHERE scope=? AND hash=?",next.toString(),if (end) "1" else "0",scope,hash.value)
        return true
    }

    fun verify(hashes: Set<BlobHash>) {
        hashes.forEach { db.copyOriginal(it) }
    }

    fun install(scope: String, hashes: Set<BlobHash>) {
        require(wanted(scope)==hashes) { "Original manifest changed" }
        for (hash in hashes) {
            if (db.rows("SELECT 1 FROM originals WHERE hash=?",hash.value).isNotEmpty()) {
                // Corrupt local bytes cannot satisfy a manifest, even if their original index row survived.
                db.copyOriginal(hash)
                continue
            }
            val state = db.rows("SELECT next,verified FROM transfer_objects WHERE scope=? AND hash=?",scope,hash.value).single()
            require(state[1]=="1") { "Missing verified original" }
            val count = state[0].toInt()
            val size = if (count==0) 0L else {
                val last = db.rows("SELECT encoded FROM transfer_parts WHERE scope=? AND hash=? AND part=?",scope,hash.value,(count-1).toString()).single().single()
                (count-1).toLong()*BLOB_CHUNK + Base64.getDecoder().decode(last).size
            }
            db.execute("INSERT INTO originals VALUES(?,?)",hash.value,size.toString())
            db.execute("INSERT INTO original_parts SELECT hash,part,encoded FROM transfer_parts WHERE scope=? AND hash=?",scope,hash.value)
            db.copyOriginal(hash)
        }
        db.execute("DELETE FROM transfer_parts WHERE scope=?",scope)
        db.execute("UPDATE transfer_objects SET next=0,verified=0 WHERE scope=?",scope)
    }

}
