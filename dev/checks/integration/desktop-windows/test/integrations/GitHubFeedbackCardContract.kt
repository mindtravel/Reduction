package com.mindtravel.reduction.checks.desktopwindows.integrations

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.managed

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.plugin.tool.github.PublicRepositoryTool

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File

internal fun verifyGitHubFeedbackCards(temp: File) {
    val folder = File(temp, "github-feedback").apply { mkdirs() }
    val root = File(folder, "workspace").apply { mkdirs() }
    val cards = testCards(File(folder, "cards"))
    val settings = AppSettings(agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.READ, projectId = "personal")))
    val grant = WorkspaceGrant(card = setOf("read","edit","deliver"))
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", root, { settings }, CardSources(File(folder, "mounts")), emptyList(), permissions = { grant })
    val catalog = WorkspaceTools({ grant }) {}
    val target = "Project/Community"
    var elsewhere = ""
    var issueTitle = "A <tag> & a title"
    var failAtPulls = false
    var githubEnabled = true
    var calls = 0
    var duringFetch: (() -> Unit)? = null
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        calls++
        val request = chain.request()
        check(request.method == "GET" && request.url.host == "api.github.com" && request.header("Authorization") == null)
        val pull = request.url.encodedPath.endsWith("/pulls")
        val number = if (pull) 5 else 3
        val row = JSONObject().put("number", number).put("title", if (pull) "PR title" else issueTitle)
            .put("user", JSONObject().put("login", if (pull) "author-p" else "author-i")).put("state", "closed")
            .put("html_url","https://github.com/example/project/" + (if (pull) "pull/" else "issues/") + number)
        if (pull) row.put("merged_at", "2026-11-01T01:02:03Z")
        if (elsewhere.isNotEmpty() && pull) {
            cards.save(target, cards.read(target)!!.replace("manual note", elsewhere))
            elsewhere = ""
        }
        if (pull) duringFetch?.also { duringFetch = null; it() }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (pull && failAtPulls) 503 else 200).message("fixture")
            .body(JSONArray().put(row).toString().toResponseBody()).build()
    }.build()
    catalog.register(PublicRepositoryTool(CancelSignal(), http), "github") { githubEnabled }
    val edit = CardTool(cards, CardFiles(DesktopRuntime.company, cards, File(folder, "exports")), settings, prompts = com.mindtravel.reduction.plugin.skill.PromptPack, libraryRoot = root)
    val delivered = mutableListOf<String>()
    edit.managed(policy).register(catalog, { edit }, { "fixture" }, { id, _ -> delivered += id }, { _, _ -> })
    fun refresh(ref: String) = catalog.invokeWithOutcome("card", JSONObject().put("card", ref)
        .put("do", JSONObject().put("githubActivity", "example/project")))
    val first = refresh(target)
    val id = JSONObject(first.text).getString("id")
    check(cards.list().count { it.name == target } == 1 && delivered == listOf(id))
    check(first.receipts.size == 2 && first.receipts.all { it.kind == "source" && it.revision.length == 64 })
    val initial = cards.read(id)!!
    val doc = Jsoup.parse(initial)
    check(doc.select("tbody tr").size == 2 && doc.select("tbody a")[0].text() == issueTitle &&
        doc.select("tbody a")[0].attr("href") == "https://github.com/example/project/issues/3" &&
        doc.select("tbody tr")[1].children().last()!!.text() == "已合并" && !initial.contains("<tag>"))
    check(JSONObject(refresh(id).text).getString("id") == id && cards.read(id) == initial)

    val handwritten = "<aside>  manual note  </aside>\n"
    cards.save(id, initial.replace("<body>", "<body>$handwritten"), "user purpose")
    issueTitle = "updated"
    elsewhere = "typed during the fetch"
    refresh(id)
    val changed = cards.read(id)!!
    check(changed.contains(handwritten.replace("manual note", "typed during the fetch")) &&
        changed.contains("updated") && !changed.contains("A &lt;tag&gt;") && cards.resolve(id)!!.purpose == "user purpose")
    check(cards.list().count { it.name == target } == 1 && delivered.all { it == id })
    val manual = "<!doctype html><html><body><p>untouched</p></body></html>"
    val other = cards.create("Project/Existing", manual).value
    refresh(other)
    check(cards.read(other)!!.substringBefore("<!-- reduction-github:begin -->") == manual.substringBefore("</body>"))
    val occupied = "Project/Created during fetch"
    duringFetch = { cards.create(occupied,manual) }
    check(runCatching { refresh(occupied) }.isFailure && cards.read(occupied) == manual)
    check(cards.list().count { it.name == occupied } == 1)
    failAtPulls = true
    val beforeFailure = cards.read(id)
    check(runCatching { refresh(id) }.isFailure && cards.read(id) == beforeFailure)
    check(runCatching { refresh("Project/Not created") }.isFailure && cards.resolve("Project/Not created") == null)
    failAtPulls = false
    val edited = changed.replace(">updated</a>", ">edited by hand</a>")
    check(edited != changed)
    duringFetch = { cards.save(id, edited) }
    check(runCatching { refresh(id) }.isFailure && cards.read(id) == edited)
    githubEnabled = false
    val oldCalls = calls
    check(runCatching { refresh(other) }.isFailure && calls == oldCalls)
    println("PASS registered GitHub pages to managed card, stable refresh, concurrent notes, conflicts, failure and revocation")
}
