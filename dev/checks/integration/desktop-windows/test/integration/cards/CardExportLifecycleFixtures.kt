package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.checks.desktopwindows.support.deleteThroughEditor
import com.mindtravel.reduction.checks.desktopwindows.support.moveThroughEditor

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy



import com.mindtravel.reduction.plugin.standard.cards.tools.CardCommit
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipFile

/** Observe the ZIP tool's real projection, staged archive, commit callback and published directory. */
object CardExportLifecycleFixtures {
    @JvmStatic fun main(args: Array<String>) {
        val output = File(args.single()).absoluteFile
        val root = Files.createTempDirectory("card-export-lifecycle-").toFile()
        try {
            val cases = listOf("public", "draft-and-retry", "saved-body-edited", "original-added", "card-made-private",
                "permission-revoked", "projection-changed", "encoder-failed", "private-author")
            val observations = cases.map { name ->
                Scenario(File(root, name).apply { mkdir() }, name).run()
            }
            output.parentFile.mkdirs()
            output.writeText(JSONObject().put("schema", 1).put("scenarios", JSONArray(observations)).toString(2))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun archive(file: File, body: String): JSONObject = ZipFile(file).use { zip ->
        fun read(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val entries = zip.entries().asSequence().map { it.name }.toList()
        val attachments = entries.filter { it.startsWith("attachments/") }.associate { it.substringAfterLast('/') to read(it) }
        val pdf = zip.getInputStream(zip.getEntry("card.pdf")).use { it.readBytes() }
        JSONObject().put("body", body).put("pdf", Base64.getEncoder().encodeToString(pdf))
            .put("attachments", JSONObject(attachments))
            .put("entries", JSONArray(entries)).put("manifest", JSONArray(read("manifest.json")))
    }

    private class Scenario(val folder: File, val name: String) {
        val events = JSONArray()
        val cards = testCards(File(folder, "library"))
        val exports = File(folder, "exports")
        val title = if (name == "private-author") "个人/稿件" else "资料/稿件"
        val id = cards.create(title, "initial").value
        val visible = cards.attach(id, "public.txt", "text/plain", "visible bytes".byteInputStream())
        val privateImage = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAFklEQVR4nGMUibrDwMDAxMDAwMDAAAAO2gFO12e/OwAAAABJRU5ErkJggg=="
        val markdown = "Public derived excerpt\n\n![author-only image]($privateImage)"
        val hidden = cards.attach(id, "author-only.md", "text/markdown", markdown.byteInputStream())
        val hiddenAlias = cards.attach(id, "author-only-copy.md", "text/markdown", markdown.byteInputStream())
        init { check(hidden.id != hiddenAlias.id && hidden.content == hiddenAlias.content) }
        val imported = JSONObject(CardComponentBridge.prepare(JSONObject().put("attachment", JSONObject()
            .put("id", hidden.id.value).put("name", hidden.filename).put("type", hidden.mediaType).put("text", markdown)).toString())).getString("html")
        val privateDerived = org.jsoup.Jsoup.parseBodyFragment(imported).apply {
            outputSettings().prettyPrint(false)
            val image = requireNotNull(selectFirst("img"))
            val wrapper = org.jsoup.nodes.Element("card-private")
            image.before(wrapper)
            wrapper.appendChild(image)
        }.body().html()
        val saved = """<html><body><p>first edition</p><a href="media:${visible.id.value}">public</a><card-private>author-only note</card-private>
            <card-private><table><tr><td>author-only table</td></tr></table></card-private>
            $privateDerived$imported
            <a href="media:${hiddenAlias.id.value}">author-only duplicate</a></body></html>"""
        val settings = AppSettings()
        var grant = WorkspaceGrant(card = setOf("read", "export"), cardNames = setOf(title))
        val policy = WorkspaceCardPolicy(DesktopRuntime.company, "fixture", folder, { settings }, CardSources(File(folder, "mounts")), emptyList(), permissions = { grant })
        val operation = JSONObject().put("do", JSONObject().put("export", "zip"))
        var profile = "redact-private"
        val productionPrivacy = desktopPublicPrivacy(selected = { profile })
        var afterEncode: () -> Unit = {}

        // Observe one complete projection per snapshot capture/recheck while retaining the production privacy rules.
        val privacy = PublicCardPrivacy(
            { """[{"id":"trace","default":true,"exclusiveGroup":"public-card","projection":"observe"}]""" },
            mapOf("observe" to ::project)
        )
        val files = CardFiles(DesktopRuntime.company, cards, exports, privacy)
        val bodies = mutableMapOf<String, String>()

        fun record(event: String, vararg facts: Pair<String, Any>) {
            val row = JSONObject().put("event", event).put("deliveryFiles", exports.listFiles().orEmpty().size)
            for ((key, value) in facts) row.put(key, value)
            events.put(row)
        }

        fun staging() = folder.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(".card-export-") }

        var projected = ""
        fun project(source: String): String {
            val staged = staging().singleOrNull()
            val body = productionPrivacy.project(source)
            projected = body
            if (staged != null) {
                val artifact = staged.listFiles()!!.single()
                bodies[artifact.name] = body
                record("encode", "archive" to archive(artifact, body))
                afterEncode()
            }
            if (staged == null) {
                // Observe the complete production snapshot, including the attachment-hash
                // closure that the host applies after the textual privacy projection.
                val snapshot = cards.publicExportSnapshot(id, productionPrivacy::project, cards::pathOf,
                    draft = { _, _ -> source })
                record("snapshot", "body" to snapshot.body)
            }
            return body
        }

        fun authorize() {
            cards.requireShareable(id)
            policy.check(operation, cards.pathOf(id))
        }

        fun attempt() {
            record("authorize", "allowed" to runCatching { authorize() }.isSuccess)
            val commit = CardCommit(null, null, {}) { target ->
                // The exporter renders into the staging directory before asking to publish,
                // so this is the moment the encoded artifact exists.
                staging().singleOrNull()?.listFiles()?.singleOrNull()?.let { artifact ->
                    if (artifact.name !in bodies) bodies[artifact.name] = projected
                    record("encode", "archive" to archive(artifact, bodies.getValue(artifact.name)))
                }
                val permission = runCatching { policy.check(operation, cards.pathOf(target)) }
                record("checkCommit", "allowed" to permission.isSuccess)
                permission.getOrThrow()
            }
            val request = JSONObject().put("card", id).put("action", "export").put("format", "zip").put("author", true)
            val result = runCatching { files.tool(settings, commit).execute(request.toString()) }
            val published = exports.listFiles().orEmpty().map { archive(it, bodies[it.name].orEmpty()) }
            val returnedFile = result.getOrNull()?.let { File(JSONArray("[$it]").getString(0)) }
            record("finish", "error" to (result.exceptionOrNull()?.message ?: ""), "stagingDirs" to staging().size,
                "returnedPublishedFile" to (returnedFile != null && returnedFile == exports.listFiles().orEmpty().singleOrNull()),
                "published" to JSONArray(published))
        }

        fun run(): JSONObject {
            check(cards.save(title, saved))
            record("readAuthor", "body" to requireNotNull(cards.document(id)),
                "attachments" to JSONArray(cards.listAttachments(id).map { it.filename }))
            if (name == "encoder-failed") {
                val missing = saved.replace("</body>", """<img src="media:m0123456789ab.png"></body>""")
                check(files.draft(JSONArray(listOf(id, saved, missing))))
            }
            afterEncode = {
                when (name) {
                    "draft-and-retry" -> {
                        val edited = saved.replace("first edition", "second edition")
                        check(files.draft(JSONArray(listOf(id, saved, edited))))
                        record("editDraft", "changed" to files.pending(id, saved))
                    }
                    "saved-body-edited" -> {
                        check(cards.save(title, saved.replace("first edition", "revised body")))
                        record("saveBody", "savedBody" to requireNotNull(cards.document(id)))
                    }
                    "original-added" -> {
                        cards.attach(id, "added.txt", "text/plain", "new original".byteInputStream())
                        record("addOriginal", "attachments" to JSONArray(cards.listAttachments(id).map { it.filename }))
                    }
                    "card-made-private" -> {
                        check(cards.moveThroughEditor(id, "个人/稿件"))
                        record("makePrivate", "shareable" to runCatching { cards.requireShareable(id) }.isSuccess)
                    }
                    "permission-revoked" -> {
                        grant = grant.copy(card = setOf("read"))
                        record("revoke", "allowed" to runCatching { authorize() }.isSuccess)
                    }
                    "projection-changed" -> {
                        profile = "block-private"
                        record("changeProjection", "allowsAuthorBody" to runCatching { productionPrivacy.project(saved) }.isSuccess)
                    }
                }
            }
            attempt()
            if (name == "draft-and-retry") {
                afterEncode = {}
                attempt()
            }
            return JSONObject().put("name", name).put("events", events)
        }
    }
}
