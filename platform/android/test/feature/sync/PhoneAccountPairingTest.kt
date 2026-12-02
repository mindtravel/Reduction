package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.AccountComputerGateway
import com.mindtravel.reduction.platform.android.sync.PhoneSync
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId

import android.content.SharedPreferences
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.AccountResponse
import com.mindtravel.reduction.plugin.standard.settings.account.AccountSessionStore
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PhoneAccountPairingTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Choices {
        @Volatile var owner: String? = null
        @Volatile var failWrite = false
        var onCommit: (() -> Unit)? = null
        var writes = 0
        val preferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "contains" -> owner != null
                "getString" -> owner ?: args[1]
                "edit" -> {
                    var next: String? = owner
                    Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { editor, op, values ->
                        when (op.name) {
                            "putString" -> editor.also { next = values[1] as String? }
                            "remove" -> editor.also { next = null }
                            "commit" -> { owner = next; writes++; val action=onCommit;onCommit=null;action?.invoke();!failWrite }
                            else -> error("Unexpected preference edit ${op.name}")
                        }
                    }
                }
                else -> error("Unexpected preference read ${method.name}")
            }
        } as SharedPreferences
    }
    private class Fixture(folder: File) : AutoCloseable {
        @Volatile var failLibraryCommit = false
        val ledger = JdbcLedger(File(folder,"phone.db"))
        val phone = PersonalStore(object : LedgerConnection {
            override fun <T> transaction(work: (LedgerSql) -> T): T = ledger.transaction { sql ->
                val result=work(sql)
                if(failLibraryCommit){failLibraryCommit=false;error("fixture: SQLite commit boundary failed")}
                result
            }
        })
        val desktop = PersonalStore(JdbcLedger(File(folder,"desktop.db")))
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(desktop)
        val choices = Choices()
        val accountValue = AtomicReference(session(OWNER))
        val store = object : AccountSessionStore {
            override fun load() = accountValue.get()
            override fun save(value: String) { accountValue.set(value) }
            override fun clear() { accountValue.set(null) }
        }
        val routes = CopyOnWriteArrayList<String>()
        val selections = CopyOnWriteArrayList<String>()
        val grants = AtomicInteger()
        val sshCloses = AtomicInteger()
        val sshConnected = AtomicBoolean(true)
        @Volatile var beforeReply: (String, CancelSignal?) -> Unit = { _,_ -> }
        @Volatile var corrupt = false
        val account = AccountDeviceClient("android",store,{ route, packet, _, signal ->
            routes += route; selections += choices.owner ?: "SSH"
            val response = when(route) {
                "sync/health" -> server.health()
                "sync/join" -> server.acceptInvitation(checkNotNull(packet)) { grants.incrementAndGet() }
                else -> error("Pairing exceeded health/join scope: $route")
            }
            beforeReply(route,signal)
            if(corrupt && route=="sync/join") response.put("body","invalid")
            AccountResponse(200,response.toString())
        },{0L})
        val ssh = object : PcGateway {
            override fun isConnected() = sshConnected.get()
            override fun connect(profile: PcProfile) { sshConnected.set(true) }
            override fun info(profile: PcProfile) = PcInfo(hostname="fixture")
            override fun exec(profile: PcProfile,command: String) = error("Unexpected SSH exec")
            override fun send(profile: PcProfile,command: String,input: ByteArray) = error("Unexpected SSH send")
            override fun pairedHostKey(profile: PcProfile) = "fixture-ssh-pin"
            override fun publicKey() = "isolated-account-phone-public-key"
            override fun watchUpdates(profile: PcProfile,manifestUrl: String,onLine: (String)->Unit) = AutoCloseable {}
            override fun close() { sshCloses.incrementAndGet();sshConnected.set(false) }
        }
        val gateway = AccountComputerGateway(choices.preferences,ssh,account)
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val settings = object : SettingsGateway {override fun load()=AppSettings(pcHost="original.fixture",pcUser="original-user")}
        val sync = PhoneSync(client,gateway,settings,scope,accountComputer=gateway)
        val phoneId = BlobHash.of(gateway.publicKey().toByteArray()).value
        val originalLibrary = phone.libraryId
        val originalCard = Card(CardId("original-card"),"original card",document="original contents")
        init { phone.transaction { put(originalCard) } }
        fun assertOriginal() {
            assertEquals(originalLibrary,phone.libraryId)
            assertEquals(originalCard.document,phone.card(originalCard.id)?.document)
            assertNull(client.controlPairing(phoneId))
            phone.transaction {
                assertNull(meta("seal.desktopLibrary"));assertNull(meta("seal.ownPhone"));assertNull(meta("seal.desktopKey"))
            }
        }
        override fun close(){gateway.close();scope.cancel()}
    }

    @Test fun firstAccountJoinDoesNotRequireOrPersistAConnectionSelectionBeforeVerification() {
        Fixture(temporary.newFolder()).use { f ->
            assertFalse(f.gateway.selected);assertFalse(f.gateway.isConnectedTo(AccountComputerGateway.PROFILE))
            f.sync.joinWithCode(f.server.issueInvitation(),useAccount=true)
            assertEquals(listOf("sync/health","sync/join"),f.routes)
            assertEquals(listOf("SSH","SSH"),f.selections)
            assertEquals(OWNER,f.choices.owner)
            assertEquals(f.server.desktopControlIdentity(),f.client.controlPairing(f.phoneId)?.identity)
            assertEquals(f.originalLibrary,f.phone.libraryId)
            assertEquals(f.originalCard.document,f.phone.card(f.originalCard.id)?.document)
            assertFalse("pairing does not claim business readiness",f.gateway.isConnectedTo(AccountComputerGateway.PROFILE))
            assertEquals("only the current controller intent may retire SSH",0,f.sshCloses.get())
        }
    }

    @Test fun invalidSealedReplyPreservesBothOriginalSelectionAndPersonalLibrary() {
        for(existing in listOf(false,true)) Fixture(temporary.newFolder()).use { f ->
            if(existing){f.gateway.select(OWNER);f.gateway.connect(AccountComputerGateway.PROFILE)}
            val prior=f.choices.owner;val writes=f.choices.writes;f.corrupt=true
            assertThrows(IllegalStateException::class.java){f.sync.joinWithCode(f.server.issueInvitation(),true)}
            assertEquals(1,f.grants.get())
            assertEquals(prior,f.choices.owner);assertEquals(writes,f.choices.writes);f.assertOriginal()
        }
    }

    @Test fun stopRouteSwitchAndAccountChangeRejectLateNormalJoinReplies() {
        for(change in listOf("stop","ssh","account")) Fixture(temporary.newFolder()).use { f ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1);val signal=AtomicReference<CancelSignal?>()
            f.beforeReply={route,current -> if(route=="sync/join"){signal.set(current);entered.countDown();assertTrue(release.await(4,TimeUnit.SECONDS))}}
            val worker=Executors.newSingleThreadExecutor()
            try {
                val future=worker.submit{f.sync.joinWithCode(f.server.issueInvitation(),true)}
                assertTrue("normal join never reached the account relay",entered.await(2,TimeUnit.SECONDS))
                when(change){"stop"->f.gateway.close();"ssh"->f.gateway.selectSsh();else->f.accountValue.set(session("other-account"))}
                release.countDown()
                val failure=assertThrows(ExecutionException::class.java){future.get(2,TimeUnit.SECONDS)}
                assertTrue("late pairing was not cancelled for $change: ${failure.cause}",failure.cause is CancellationException)
                assertNull(f.choices.owner);f.assertOriginal()
                assertTrue(checkNotNull(signal.get()).isCancelled)
            }finally{release.countDown();worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS))}
        }
    }

    @Test fun selectionStorageFailureDoesNotCommitTheNewPairing() {
        Fixture(temporary.newFolder()).use { f ->
            f.choices.failWrite=true
            assertThrows(IllegalStateException::class.java){f.sync.joinWithCode(f.server.issueInvitation(),true)}
            assertEquals(1,f.grants.get());assertNull(f.choices.owner);f.assertOriginal()
        }
    }

    @Test fun stoppedOrSupersededIntentCannotBeginAnyPairingRequest() {
        Fixture(temporary.newFolder()).use { f ->
            val code=f.server.issueInvitation()
            assertThrows(CancellationException::class.java){f.sync.joinWithCode(code,true,stillCurrent={false})}
            val signal=CancelSignal().also{it.cancel()}
            assertThrows(CancellationException::class.java){f.sync.joinWithCode(code,true,cancellation=signal)}
            assertTrue(f.routes.isEmpty());assertNull(f.choices.owner);f.assertOriginal()
        }
    }

    @Test fun stopAtVerifiedSelectionBoundaryRollsBackBothStores() {
        Fixture(temporary.newFolder()).use { f ->
            f.choices.onCommit={f.gateway.close()}
            assertThrows(CancellationException::class.java){f.sync.joinWithCode(f.server.issueInvitation(),true)}
            assertEquals(1,f.grants.get());assertNull("Stop must not retain an uncommitted selection",f.choices.owner);f.assertOriginal()
        }
    }

    @Test fun newerSelectionAtCommitIsPreservedWhileTheOldLibraryTransactionRollsBack() {
        Fixture(temporary.newFolder()).use { f ->
            f.choices.onCommit={f.accountValue.set(session("other-account"));f.gateway.select("other-account")}
            assertThrows(CancellationException::class.java){f.sync.joinWithCode(f.server.issueInvitation(),true)}
            assertEquals("other-account",f.choices.owner);f.assertOriginal()
        }
    }

    @Test fun failedLibraryCommitRestoresSelectionAndTheSameInvitationCanBeRetried() {
        Fixture(temporary.newFolder()).use { f ->
            val code=f.server.issueInvitation()
            f.beforeReply={route,_->if(route=="sync/join")f.failLibraryCommit=true}
            assertThrows(IllegalStateException::class.java){f.sync.joinWithCode(code,true)}
            assertEquals(1,f.grants.get());assertNull(f.choices.owner);f.assertOriginal()
            f.beforeReply={_,_->}
            f.sync.joinWithCode(code,true)
            assertEquals("a lost local commit must not grant twice",1,f.grants.get())
            assertEquals(OWNER,f.choices.owner)
            assertEquals(f.server.desktopControlIdentity(),f.client.controlPairing(f.phoneId)?.identity)
        }
    }

    @Test fun oldSelectionCannotCloseTheNewSshConnectionCreatedDuringCancellation() {
        Fixture(temporary.newFolder()).use { f ->
            f.gateway.select(OWNER);f.gateway.connect(AccountComputerGateway.PROFILE)
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            f.beforeReply={_,signal ->
                val subscription=checkNotNull(signal).onCancel {
                    f.gateway.selectSsh();f.gateway.connect(PcProfile("new.fixture",22,"new-user"))
                }
                entered.countDown()
                try {assertTrue(release.await(4,TimeUnit.SECONDS))}finally{subscription.close()}
            }
            val executor=Executors.newSingleThreadExecutor()
            try {
                val old=executor.submit<String>{f.gateway.sendToPinnedHost(AccountComputerGateway.PROFILE,OWNER,"curl http://127.0.0.1:8780/personal/health",byteArrayOf(),null)}
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                f.gateway.select(OWNER)
                assertNull(f.choices.owner)
                assertTrue("older select closed the later SSH connection",f.sshConnected.get())
                release.countDown()
                val failure=assertThrows(ExecutionException::class.java){old.get(2,TimeUnit.SECONDS)}
                assertTrue(failure.cause is CancellationException)
            }finally{release.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS))}
        }
    }

    companion object {
        private const val OWNER="fixture-account"
        private fun session(owner:String)=JSONObject().put("owner",owner).put("token","fixture-token-"+owner+"-12345678901234567890").put("expiresAt",1_000_000L).toString()
    }
}
