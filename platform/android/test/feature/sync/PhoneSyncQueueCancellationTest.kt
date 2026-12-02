package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.PhoneSync
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PhoneSyncQueueCancellationTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Fixture(folder: File) {
        val profile = PcProfile("fixture",22,"reduction-sync")
        val phone = PersonalStore(JdbcLedger(File(folder,"phone.sqlite3")))
        val desktop = PersonalStore(JdbcLedger(File(folder,"desktop.sqlite3")))
        val server = SealedPersonalExchange(desktop)
        val client = SealedPersonalExchange(phone)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held = AtomicBoolean()
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val routes = CopyOnWriteArrayList<String>()
        val card = Card(CardId("queue-sample"),"queue sample",document="healthy exchange survives")
        val gateway = object : PcGateway {
            override fun isConnected() = true
            override fun pairedHostKey(profile: PcProfile) = "fixture-pin"
            override fun publicKey() = "queue-fixture-phone"
            override fun connect(profile: PcProfile) = Unit
            override fun close() = Unit
            override fun info(profile: PcProfile) = error("unused")
            override fun exec(profile: PcProfile,command:String) = error("unused")
            override fun send(profile: PcProfile,command:String,input:ByteArray) = error("unpinned")
            override fun watchUpdates(profile: PcProfile,manifestUrl:String,onLine:(String)->Unit) = AutoCloseable {}
            override fun sendToPinnedHost(profile:PcProfile,hostKey:String,command:String,input:ByteArray,cancellation:CancelSignal?):String {
                assertEquals(this@Fixture.profile,profile);assertEquals("fixture-pin",hostKey)
                val route=command.substringAfterLast('/');routes+=route
                maximum.accumulateAndGet(active.incrementAndGet(),::maxOf)
                try {
                    if(route=="health")return server.health().toString()
                    if(route=="exchange" && held.compareAndSet(false,true)){
                        entered.countDown();assertTrue("healthy exchange was never released",release.await(5,TimeUnit.SECONDS))
                    }
                    cancellation?.ensureActive()
                    val packet=JSONObject(input.toString(Charsets.UTF_8))
                    return when(route){
                        "exchange","parts" -> server.acceptTransfer(packet,route=="parts").payload
                        "join" -> server.acceptInvitation(packet) {}
                        else -> error("Unexpected route $route")
                    }.toString()
                }finally{active.decrementAndGet()}
            }
        }
        val sync=PhoneSync(client,gateway,object:SettingsGateway{
            override fun load()=AppSettings(pcHost=profile.host,pcPort=profile.port,pcUser=profile.user)
        },CoroutineScope(Dispatchers.Unconfined))
        init {
            desktop.transaction{put(card)}
            val phoneId=BlobHash.of(gateway.publicKey().toByteArray()).value
            val reply=server.pairDirect(JSONObject().put("phone",phoneId).put("library",desktop.libraryId.value))
            client.saveDirectPairing(reply,desktop.libraryId,phoneId){true}
        }
    }

    @Test fun queuedJoinCancellationDoesNotWaitForOrCancelTheHealthyExchange() {
        for(mode in listOf("signal","intent")){
            val f=Fixture(temporary.newFolder());val executor=Executors.newFixedThreadPool(2)
            val background=executor.submit<Boolean>{f.sync.exchangeWith(f.profile)}
            try {
                assertTrue(f.entered.await(2,TimeUnit.SECONDS))
                val before=f.routes.toList();val caller=CancelSignal();val current=AtomicBoolean(true);val started=CountDownLatch(1)
                val join=executor.submit{started.countDown();f.sync.joinWithCode(f.server.issueInvitation(),cancellation=caller,stillCurrent=current::get)}
                assertTrue(started.await(1,TimeUnit.SECONDS));assertFalse(join.isDone)
                if(mode=="signal")caller.cancel() else current.set(false)
                val failure=assertThrows(ExecutionException::class.java){join.get(1,TimeUnit.SECONDS)}
                assertTrue("queued join did not report cancellation for $mode",failure.cause is CancellationException)
                assertFalse("join cancellation ended the healthy exchange",background.isDone)
                assertEquals("cancelled queue entry emitted an HTTP request",before,f.routes.toList())
                assertEquals(1,f.active.get())
            }finally{
                f.release.countDown()
                assertFalse(background.get(3,TimeUnit.SECONDS))
                executor.shutdownNow();assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS))
                assertEquals(f.card.document,f.phone.card(f.card.id)?.document)
                assertEquals(1,f.maximum.get())
            }
        }
    }

    @Test fun aValidQueuedJoinRemainsSerializedAndRunsAfterTheExchange() {
        val f=Fixture(temporary.newFolder());val executor=Executors.newFixedThreadPool(2)
        val background=executor.submit<Boolean>{f.sync.exchangeWith(f.profile)}
        try {
            assertTrue(f.entered.await(2,TimeUnit.SECONDS))
            val started=CountDownLatch(1)
            val join=executor.submit{started.countDown();f.sync.joinWithCode(f.server.issueInvitation())}
            assertTrue(started.await(1,TimeUnit.SECONDS));assertFalse(join.isDone)
            assertFalse(f.routes.contains("join"))
            f.release.countDown();assertFalse(background.get(3,TimeUnit.SECONDS));join.get(3,TimeUnit.SECONDS)
            assertEquals(1,f.maximum.get());assertEquals(1,f.routes.count{it=="join"})
            assertEquals(f.card.document,f.phone.card(f.card.id)?.document)
        }finally{f.release.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS))}
    }

    @Test fun cancelledAttachmentBarrierDoesNotWaitForOrInterruptAnotherExchange() {
        val f=Fixture(temporary.newFolder());val executor=Executors.newFixedThreadPool(2)
        val background=executor.submit<Boolean>{f.sync.exchangeWith(f.profile)}
        try {
            assertTrue(f.entered.await(2,TimeUnit.SECONDS))
            val before=f.routes.toList();val signal=CancelSignal();val started=CountDownLatch(1)
            val phoneId=BlobHash.of(f.gateway.publicKey().toByteArray()).value
            val peer=requireNotNull(f.client.controlPairing(phoneId)).identity
            val barrier=executor.submit {
                started.countDown()
                f.sync.synchronizeAttachments(f.profile,"fixture-pin",peer,signal)
            }
            assertTrue(started.await(1,TimeUnit.SECONDS));assertFalse(barrier.isDone)
            signal.cancel()
            val failure=assertThrows(ExecutionException::class.java){barrier.get(1,TimeUnit.SECONDS)}
            assertTrue(failure.cause is CancellationException)
            assertFalse(background.isDone)
            assertEquals(before,f.routes.toList())
        } finally {
            f.release.countDown();assertFalse(background.get(3,TimeUnit.SECONDS))
            executor.shutdownNow();assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS))
            assertEquals(f.card.document,f.phone.card(f.card.id)?.document)
        }
    }
}
