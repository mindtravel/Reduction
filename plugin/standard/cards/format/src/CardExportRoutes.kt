package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONArray
import org.json.JSONObject

object CardExportRoutes {
    enum class Host { WINDOWS, ANDROID }
    enum class Pipeline { ARCHIVE, VISUAL, MARKDOWN, HTML }
    enum class View { STATIC, INTERACTIVE }

    class Route internal constructor(val id: String, val label: String, val pipeline: Pipeline, val mime: String,
                                     val hosts: Set<Host>, val view: View?)

    private val catalog = requireNotNull(javaClass.getResourceAsStream("export-routes.json"))
        .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    private val routes = catalog.getJSONArray("formats").let { formats ->
        List(formats.length()) { index ->
            val row = formats.getJSONObject(index)
            val hosts = row.getJSONArray("hosts")
            val route = Route(row.getString("id"), row.getString("label"),
                Pipeline.valueOf(row.getString("pipeline").uppercase()), row.getString("mime"),
                buildSet { for (i in 0 until hosts.length()) add(Host.valueOf(hosts.getString(i).uppercase())) },
                if (row.has("view")) View.valueOf(row.getString("view").uppercase()) else null)
            require(route.id.matches(Regex("[a-z]+")) && route.label.isNotBlank() && route.hosts.isNotEmpty())
            require((route.pipeline == Pipeline.VISUAL) == (route.view != null))
            route
        }.also { require(it.isNotEmpty() && it.distinctBy(Route::id).size == it.size) }
    }
    private val profiles = readProfiles(catalog.getJSONArray("profiles"), routes)

    internal fun readProfiles(rows: JSONArray, formats: List<Route>): Map<String, Route> = buildMap {
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val id = row.getString("id")
            val format = row.getString("format")
            require(id.isNotBlank() && row.getString("label").isNotBlank())
            val route = requireNotNull(formats.singleOrNull { it.id == format }) { "导出模板 $id 引用了未知格式：$format" }
            require(route.pipeline == Pipeline.VISUAL && route.view == View.STATIC) { "导出模板 $id 需要静态视觉格式" }
            require(put(id, route) == null) { "导出模板 ID 重复：$id" }
        }
    }

    fun profile(id: String): Route = requireNotNull(profiles[id]) { "未知导出模板：$id" }

    fun formats(host: Host): List<String> = routes.filter { host in it.hosts }.map(Route::id)

    fun menu(host: Host): JSONArray = JSONArray(routes.filter { host in it.hosts }.map {
        JSONObject().put("format", it.id).put("label", it.label)
    })

    fun requireFor(format: String, host: Host): Route =
        requireNotNull(routes.singleOrNull { it.id == format && host in it.hosts }) { "不支持的导出格式：$format" }
}
