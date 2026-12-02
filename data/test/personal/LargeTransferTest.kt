package com.mindtravel.reduction.personal

import com.mindtravel.reduction.runtime.materials.Card
import com.mindtravel.reduction.runtime.materials.BlobHash
import com.mindtravel.reduction.runtime.materials.CardId

import com.mindtravel.reduction.core.journal.JdbcLedger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class LargeTransferTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun store(name: String) = PersonalStore(JdbcLedger(File(temporary.root,name)))
    private val phone by lazy { store("phone.sqlite") }
    private val desktop by lazy { store("desktop.sqlite") }
    private val phoneId = BlobHash.of("test phone".toByteArray()).value

    private fun pair(client: SealedPersonalExchange, server: SealedPersonalExchange): SealedPersonalExchange.Pairing {
        val library = desktop.libraryId
        val direct = server.pairDirect(JSONObject().put("phone",phoneId).put("library",library.value))
        return client.saveDirectPairing(direct,library,phoneId) { true }
    }

    private fun fixture(seed: Int, size: Int) = object : InputStream() {
        var at = 0
        fun byte(i: Int) = (i * 17 + (i ushr 12) + seed * 31).toByte()
        override fun read(): Int = if (at == size) -1 else byte(at++).toInt() and 255
        override fun read(dest: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (at == size) return -1
            val count = minOf(len,size-at)
            for (i in 0 until count) dest[off+i] = byte(at+i)
            at += count
            return count
        }
    }

    private fun digest(input: InputStream): BlobHash = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(65536)
        while (true) {
            val count = it.read(bytes)
            if (count < 0) break
            hash.update(bytes,0,count)
        }
        BlobHash.fromDigest(hash.digest())
    }

    @Test fun sixDistinctOriginalsSurviveInterruptedSealedUploadDownloadAndConcurrentEdit() {
        assertTrue("run with the bounded Gradle test heap", Runtime.getRuntime().maxMemory() <= 256L*1024*1024)
        val size = 15*1024*1024
        val client = SealedPersonalExchange(phone)
        var server = SealedPersonalExchange(desktop)
        val pair = pair(client,server)
        val refs = (0 until 6).map { n ->
            val source = if (n<3) phone else desktop
            val id = CardId("record-$n")
            source.transaction { put(Card(id,"file-$n",document="before transfer")) }
            val ref = fixture(n,size).use { source.attach(id,"file-$n.pdf","application/pdf",it) }
            assertEquals(digest(fixture(n,size)),ref.content)
            id to ref
        }
        assertEquals(6,refs.map { it.second.content }.toSet().size)
        var uploads = 0
        var downloads = 0
        var count = 0
        fun deliver(packet: JSONObject, part: Boolean): JSONObject {
            val body = packet.toString()
            assertFalse(body.contains("file-0.pdf"))
            val reply = server.acceptTransfer(JSONObject(body),part).payload.toString()
            if (part) {
                assertTrue(maxOf(body.length,reply.length) < SealedPersonalExchange.MAX_PART_PACKET)
                if (body.length>reply.length) uploads++ else downloads++
            }
            return JSONObject(reply)
        }
        assertThrows(IOException::class.java) {
            client.transfer(pair,{ true }) { packet,part ->
                deliver(packet,part).also { if (part && ++count==3) throw IOException("cut upload") }
            }
        }
        assertEquals(3,desktop.cards().size)
        assertNull(desktop.transaction { meta("sync.received") })
        assertNull(phone.transaction { meta("sync.ack") })
        server = SealedPersonalExchange(store("desktop.sqlite"))
        var sawCommit = false
        count = 0
        assertThrows(IOException::class.java) {
            client.transfer(pair,{ true }) { packet,part ->
                deliver(packet,part).also {
                    if (!part && desktop.transaction { meta("sync.received") } != null) sawCommit = true
                    if (sawCommit && part && ++count==3) throw IOException("cut download")
                }
            }
        }
        assertTrue(sawCommit)
        assertEquals(6,desktop.cards().size)
        assertEquals(3,phone.cards().size)
        assertNull(phone.transaction { meta("sync.ack") })
        val restarted = SealedPersonalExchange(store("phone.sqlite"))
        var edited = false
        val applied = restarted.transfer(pair,{ true }) { packet,part ->
            deliver(packet,part).also {
                if (part && !edited) {
                    phone.renameCard(refs[0].first,"edited during download")
                    edited = true
                }
            }
        }
        assertTrue(edited && applied.more)
        var resentParts = 0
        restarted.transfer(pair,{ true }) { packet,part ->
            if (part) resentParts++
            deliver(packet,part)
        }
        assertEquals(0,resentParts)
        assertEquals(60,uploads)
        assertEquals(61,downloads) // One response was cut after the sender had served the part.
        for (repo in listOf(store("phone.sqlite"),store("desktop.sqlite"))) {
            assertEquals("edited during download",repo.card(refs[0].first)!!.title)
            assertEquals(6,repo.cards().size)
            for ((id,ref) in refs) {
                assertEquals(ref, repo.listAttachments(id).single())
                assertEquals(ref.content,digest(repo.openOriginal(ref.id)))
            }
        }
    }

    @Test fun corruptSourceCanRetryAfterRepairAndTamperedPartCannotCreateAReceipt() {
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(desktop)
        val pair = pair(client,server)
        val id = CardId("upload")
        phone.transaction { put(Card(id,"upload")) }
        val bytes = byteArrayOf(-1,-1,-1,1)
        val ref = phone.attach(id,"fixture.bin","application/octet-stream",bytes.inputStream())
        fun replaceSource(value: ByteArray) = JdbcLedger(File(temporary.root,"phone.sqlite")).transaction {
            it.execute("UPDATE original_parts SET encoded=? WHERE hash=? AND part=0",
                java.util.Base64.getEncoder().encodeToString(value),ref.content.value)
        }
        replaceSource(byteArrayOf(-1,-1,-1,2))
        assertThrows(IllegalArgumentException::class.java) {
            client.transfer(pair,{true}) { packet,part -> server.acceptTransfer(packet,part).payload }
        }
        assertNull(desktop.card(id))
        assertNull(desktop.transaction { meta("sync.received") })
        replaceSource(bytes)
        assertThrows(javax.crypto.AEADBadTagException::class.java) {
            client.transfer(pair,{true}) { packet,part ->
                if (part) {
                    val cipher = java.util.Base64.getUrlDecoder().decode(packet.getString("body"))
                    cipher[0] = (cipher[0].toInt() xor 1).toByte()
                    packet.put("body",java.util.Base64.getUrlEncoder().encodeToString(cipher))
                }
                server.acceptTransfer(packet,part).payload
            }
        }
        assertNull(desktop.card(id))
        assertNull(phone.transaction { meta("sync.ack") })
        client.transfer(pair,{true}) { packet,part -> server.acceptTransfer(packet,part).payload }
        assertArrayEquals(bytes,desktop.openOriginal(ref.id).use { it.readBytes() })

        val local = CardId("desktop-only")
        desktop.transaction { put(Card(local,"server-only file")) }
        val broken = desktop.attach(local,"only.txt","text/plain","missing bytes".byteInputStream())
        JdbcLedger(File(temporary.root,"desktop.sqlite")).transaction {
            it.execute("DELETE FROM original_parts WHERE hash=?",broken.content.value)
        }
        val newCard = CardId("pending-edit")
        phone.transaction { put(Card(newCard,"pending edit")) }
        val receipt = desktop.transaction { meta("sync.received") }
        assertThrows(IllegalStateException::class.java) {
            client.transfer(pair,{true}) { packet,part -> server.acceptTransfer(packet,part).payload }
        }
        assertNull(desktop.card(newCard))
        assertEquals(receipt,desktop.transaction { meta("sync.received") })
    }

    @Test fun changedPairingBeforeFinalCommitLeavesReceiptAndOriginalsUnpublished() {
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(desktop)
        val pair = pair(client,server)
        val id = CardId("desktop-file")
        desktop.transaction { put(Card(id,"original")) }
        val ref = desktop.attach(id,"original.txt","text/plain","paired-only".byteInputStream())
        var connected = true
        assertThrows(IllegalArgumentException::class.java) {
            client.transfer(pair,{ connected }) { packet,part ->
                server.acceptTransfer(packet,part).payload.also { if (part) connected=false }
            }
        }
        assertNull(phone.card(id))
        assertNull(phone.transaction { meta("sync.ack") })
        assertNull(phone.attachment(ref.id))
        client.transfer(pair,{ true }) { packet,part -> server.acceptTransfer(packet,part).payload }
        assertEquals(ref,phone.attachment(ref.id))
    }
}
