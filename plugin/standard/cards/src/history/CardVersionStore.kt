package com.mindtravel.reduction.plugin.standard.cards.history

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local, recoverable card history. Git objects are written from a single SQLite snapshot. */
class CardVersionStore(data: File, private val store: PersonalStore) {
    private val repo = File(data, "card-history.git")
    private val empty = File(data, "card-history-empty")
    private val executable = System.getenv("REDUCTION_GIT")?.takeIf { File(it).isAbsolute } ?: "git"
    private val queued = AtomicBoolean()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "card-version-writer").apply { isDaemon = true }
    }
    private var ready = false
    private fun git(vararg args: String, input: ByteArray? = null, write: ((java.io.OutputStream) -> Unit)? = null, allowMissing: Boolean = false): ByteArray {
        val location = if (args.first() == "init") emptyList() else listOf("--git-dir=" + repo.absolutePath)
        val builder = ProcessBuilder(listOf(executable) + location + listOf("-c", "core.hooksPath=" + empty.absolutePath,
            "-c", "commit.gpgSign=false", "-c", "user.name=Reduction", "-c", "user.email=cards@localhost") + args)
            .directory(empty).redirectErrorStream(true)
        builder.environment().apply {
            keys.filter { it.startsWith("GIT_",true) }.forEach(::remove)
            put("GIT_CONFIG_NOSYSTEM","1")
            put("GIT_CONFIG_GLOBAL",File(empty,"config").absolutePath)
            put("GIT_TERMINAL_PROMPT","0")
        }
        val process = builder.start()
        try {
            process.outputStream.use { stdin -> input?.let(stdin::write); write?.invoke(stdin) }
            val result = process.inputStream.use { it.readBytes() }
            val exit = process.waitFor()
            if (allowMissing && exit == 1 && result.isEmpty()) return result
            check(exit == 0) { "卡片历史读取或保存失败，Git 退出码 " + exit }
            return result
        } finally { process.destroy() }
    }
    private fun text(vararg args: String, input: ByteArray? = null, allowMissing: Boolean = false) =
        git(*args, input=input,allowMissing=allowMissing).toString(Charsets.UTF_8).trim()
    private fun init() {
        if (ready) return
        empty.mkdirs()
        if (!File(repo,"HEAD").isFile) text("init","--bare","--initial-branch=cards","--template=" + empty.absolutePath,repo.absolutePath)
        ready = true
    }

    @Synchronized fun checkpoint(reason: String): String {
        init()
        val library = store.transaction { catalog() }
        val catalog = PersonalSnapshot(library.libraryId, cards=library.cards, suggestions=library.suggestions,
            sharingPolicy=library.sharingPolicy,conflicts=library.conflicts.filterValues { it.kind == "card" || it.kind == "suggestion" })
        val metadata = PersonalWire.encodeCatalog(catalog)
        val originals = catalog.referencedBlobs().map { it.value }.sorted()
        metadata.put("blobs",JSONArray(originals))
        val index = buildString {
            fun entry(name: String, write: (java.io.OutputStream) -> Unit) {
                val objectId = git("hash-object","-w","--stdin",write=write).toString(Charsets.UTF_8).trim()
                append("100644 blob ").append(objectId).append('\t').append(name).append('\n')
            }
            entry("snapshot.json") { it.write(metadata.toString().toByteArray(Charsets.UTF_8)) }
            for (hash in originals) entry(hash) { store.copyOriginal(BlobHash(hash),it) }
        }
        val tree = text("mktree",input=index.toByteArray())
        val branch = "refs/heads/cards"
        val prior = text("rev-parse","--verify","--quiet",branch,allowMissing=true)
        if (prior.isNotEmpty() && text("rev-parse","$prior^{tree}") == tree) return prior
        val args = mutableListOf("commit-tree",tree,"-m",reason)
        if (prior.isNotEmpty()) args.addAll(listOf("-p",prior))
        val revision = text(*args.toTypedArray())
        text("update-ref",branch,revision,prior.ifEmpty { "0".repeat(revision.length) })
        return revision
    }

    @Synchronized fun readCheckpoint(revision: String): PersonalSnapshot {
        require(revision.matches(Regex("(?:[a-f0-9]{40}|[a-f0-9]{64})")))
        init()
        val catalog = JSONObject(text("cat-file","blob","$revision:snapshot.json"))
        val originals = catalog.getJSONArray("blobs")
        val blobs = JSONObject()
        for (i in 0 until originals.length()) {
            val hash = BlobHash(originals.getString(i))
            val bytes = git("cat-file","blob","$revision:" + hash.value)
            require(BlobHash.of(bytes) == hash) { "卡片历史原件校验失败" }
            blobs.put(hash.value,Base64.getEncoder().encodeToString(bytes))
        }
        return PersonalWire.decode(catalog.put("blobs",blobs))
    }

    fun changed() {
        if (!queued.compareAndSet(false,true)) return
        executor.schedule({
            queued.set(false)
            runCatching { checkpoint("Save cards") }.onFailure {
                System.err.println("Card version checkpoint failed: " + it.javaClass.simpleName)
                executor.schedule(::changed,20,TimeUnit.SECONDS)
            }
        },1,TimeUnit.SECONDS)
    }
}
