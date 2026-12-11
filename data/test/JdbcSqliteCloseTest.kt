package com.mindtravel.reduction.data

import com.mindtravel.reduction.runtime.api.storage.SqliteDriver

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.data.storage.sqlite.ManagedSqliteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The wrapper injects only before close; all SQL and resource release use the production JDBC driver. */
class JdbcSqliteCloseTest {
    @get:Rule val directory=TemporaryFolder()

    @Test fun failedCloseRetainsTheOriginalConnectionAndCanBeRetriedWithoutReopeningAccess() = Fixture(directory.root,failFirst=true).use { f ->
        val failure=runCatching {f.db.close()}.exceptionOrNull()
        f.observe("DC01",JSONObject().put("attempts",f.attempts.get()))
        f.observe("DC02",f.proof().put("failure",failure?.toString()))
        assertSame(f.injected,failure);assertFalse(f.connection.isClosed)
        val refused=f.refusals()
        f.observe("DC03",f.proof().put("refused",refused))
        assertEquals(3,refused)
        val retried=runCatching {f.db.close()}.exceptionOrNull()
        f.observe("DC04",JSONObject().put("attempts",f.attempts.get()))
        f.observe("DC05",f.proof().put("failure",retried?.toString()?:JSONObject.NULL))
        f.save("retry")
        assertNull(retried);assertTrue("DC05: the original native connection must really be closed",f.connection.isClosed)
        assertEquals(2,f.attempts.get())
        f.db.close()
        f.observe("DC06",f.proof());f.save("retry")
        assertEquals(2,f.attempts.get());assertEquals("committed",f.readIndependently())
    }

    @Test fun concurrentClosesWaitForOneActualNativeClose() = concurrent(false)
    @Test fun concurrentFailedClosesShareTheFailureBeforeAnExplicitRetry() = concurrent(true)

    private fun concurrent(fail:Boolean) = Fixture(directory.root,failFirst=fail,hold=true).use { f ->
        val first=f.closeOnThread("sqlite-close-first")
        assertTrue(f.entered.await(3,TimeUnit.SECONDS))
        f.observe("DC01",f.proof())
        val second=f.closeOnThread("sqlite-close-second")
        awaitWaiting(second.first)
        f.observe("DC07",f.proof().put("firstDone",first.second.isDone).put("secondDone",second.second.isDone))
        assertFalse(first.second.isDone);assertFalse(second.second.isDone);assertEquals(1,f.attempts.get())
        val access=CompletableFuture.supplyAsync {f.refusals()}
        val refusedWhileClosing=runCatching {access.get(500,TimeUnit.MILLISECONDS)}.getOrNull()
        f.release.countDown()
        val left=first.second.get(3,TimeUnit.SECONDS);val right=second.second.get(3,TimeUnit.SECONDS)
        val refused=access.get(3,TimeUnit.SECONDS)
        f.observe("DC08",JSONObject().put("refused",refused).put("refusedBeforeRelease",refusedWhileClosing==3))
        f.observe(if(fail)"DC02" else "DC05",f.proof().put("firstFailure",left?.toString()?:JSONObject.NULL)
            .put("secondFailure",right?.toString()?:JSONObject.NULL).put("sharedFailure",left===right))
        f.save(if(fail)"concurrent-failure" else "concurrent-success")
        assertEquals(3,refused)
        assertEquals("DC07: concurrent callers must observe one driver attempt",1,f.attempts.get())
        if(fail) {
            assertSame(f.injected,left);assertSame("DC02: concurrent close must not falsely succeed",left,right)
            assertFalse(f.connection.isClosed)
            f.db.close()
            f.observe("DC04",JSONObject().put("attempts",f.attempts.get()))
            f.observe("DC05",f.proof().put("failure",JSONObject.NULL))
            f.save("concurrent-failure")
            assertTrue(f.connection.isClosed);assertEquals(2,f.attempts.get())
        } else {assertNull(left);assertNull(right);assertTrue(f.connection.isClosed)}
    }
    private fun awaitWaiting(thread:Thread) {
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
        while(thread.state !in setOf(Thread.State.BLOCKED,Thread.State.WAITING,Thread.State.TIMED_WAITING) && thread.isAlive && System.nanoTime()<until)Thread.yield()
        assertTrue("Second close did not wait on the actual in-flight close",thread.state in setOf(Thread.State.BLOCKED,Thread.State.WAITING,Thread.State.TIMED_WAITING))
    }
    private class Fixture(root:File,val failFirst:Boolean,val hold:Boolean=false):AutoCloseable {
        private val file=File(root,"close.sqlite")
        val db=JdbcSqliteDatabase(file)
        val injected=IllegalStateException("Injected before physical JDBC close")
        val attempts=AtomicInteger()
        val entered=CountDownLatch(1);val release=CountDownLatch(if(hold)1 else 0)
        private val trace=mutableListOf<JSONObject>()
        val connection:Connection
        init {
            db.transaction {it.execute("CREATE TABLE record(value TEXT)");it.execute("INSERT INTO record VALUES(?)","committed")}
            // No production test seam: retain the driver's real connection, and wrap disposal only.
            val field=ManagedSqliteDatabase::class.java.getDeclaredField("driver").apply{isAccessible=true}
            val actual=field.get(db) as SqliteDriver
            val native=actual.javaClass.declaredFields.single {Connection::class.java.isAssignableFrom(it.type)}.apply{isAccessible=true}
            connection=native.get(actual) as Connection
            field.set(db,object:SqliteDriver by actual {
                override fun close() {
                    val attempt=attempts.incrementAndGet()
                    entered.countDown();check(release.await(3,TimeUnit.SECONDS))
                    if(failFirst&&attempt==1)throw injected
                    actual.close()
                }
            })
        }
        fun readIndependently():String=DriverManager.getConnection("jdbc:sqlite:"+file.absolutePath).use { other->
            other.createStatement().use {statement->statement.executeQuery("SELECT value FROM record").use {result->check(result.next());result.getString(1)}}
        }
        fun refusals():Int {
            val calls=listOf<()->Unit>(
                {db.withSession {it.execute("INSERT INTO record VALUES('unexpected')")}},
                {db.transaction {it.execute("INSERT INTO record VALUES('unexpected')")}},
                {db.afterCommit {error("Callback was admitted after close")}})
            return calls.count {runCatching(it).exceptionOrNull()?.let {e->e is IllegalStateException&&e.message=="SQLite database is closed"}==true}
        }
        fun proof()=JSONObject().put("connectionClosed",connection.isClosed).put("attempts",attempts.get()).put("stored",readIndependently())
        fun observe(event:String,proof:JSONObject){trace+=JSONObject().put("event",event).put("proof",proof)}
        fun save(name:String) {
            evidenceDirectory.mkdirs()
            File(evidenceDirectory,"$name.json").writeText(JSONObject().put("case",name).put("backend","jdbc").put("trace",JSONArray(trace)).toString(2))
        }
        fun closeOnThread(name:String):Pair<Thread,CompletableFuture<Throwable?>> {
            val result=CompletableFuture<Throwable?>()
            val thread=Thread({result.complete(runCatching {db.close()}.exceptionOrNull())},name).apply{start()}
            return thread to result
        }
        override fun close() {release.countDown();runCatching{db.close()};connection.close()}
    }

    companion object {
        private val evidenceDirectory: File = Files.createTempDirectory("sqlite-close-evidence").toFile()

        // Verify the documented close state machine here instead of leaving traces for a
        // second Gradle task to read.
        @JvmStatic @AfterClass fun verifyEvidence() {
            try {
                val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
                val repository = assets.parentFile.parentFile.parent
                val process = ProcessBuilder("node",
                    File(repository, "dev/checks/data/src/storage/sqlite/verify-state-traces.mjs").path,
                    "--close-traces", evidenceDirectory.path,
                    File(evidenceDirectory, "verified.json").path).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) fail("SQLite close state machine check failed:\n$output")
            } finally {
                evidenceDirectory.deleteRecursively()
            }
        }
    }
}
