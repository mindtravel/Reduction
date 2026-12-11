package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PairingKeysTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun credentialIsTheContractHmacAndIsNotStored() {
        val store = PersonalStore(JdbcLedger(File(temporary.newFolder(), "phone.db")))
        val key = ByteArray(32) { (it * 5 + 1).toByte() }
        val library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
        val phone = "0123456789abcdef0123456789abcdef"
        store.transaction {
            setMeta("seal.desktopLibrary", library)
            setMeta("seal.ownPhone", phone)
            setMeta("seal.desktopKey", java.util.Base64.getEncoder().encodeToString(key))
        }
        val identity = PairingKeys(store).current()!!
        assertEquals(library, identity.library)
        assertEquals(phone, identity.phone)
        val material = ("reduction-relay-v2\u0000" + library + "\u0000" + phone).toByteArray(Charsets.UTF_8)
        val expected = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256")); doFinal(material)
        }.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expected, identity.credential)
        // The credential is derived every time; only the key is stored.
        assertEquals(identity.credential, PairingKeys(store).current()!!.credential)
        assertEquals(false, store.transaction { meta("seal.credential") != null })
        PairingKeys(store).clear()
        assertNull(PairingKeys(store).current())
    }

    @Test fun damagedOrMissingKeysAreNotReportedAsPaired() {
        val store = PersonalStore(JdbcLedger(File(temporary.newFolder(), "phone.db")))
        store.transaction {
            setMeta("seal.desktopLibrary", "2bc35c29-e3c1-4356-816f-f350c9cf6729")
            setMeta("seal.ownPhone", "0123456789abcdef0123456789abcdef")
            setMeta("seal.desktopKey", "not-base64")
        }
        assertNull(PairingKeys(store).current())
    }
}
