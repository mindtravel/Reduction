package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.card.CardExportRoutes
import org.json.JSONObject

// The renderer and the desktop reader use resources from the same running distribution.
private val rendererModules by lazy {
    val paths = org.json.JSONArray(CompanyHost.platform.cardProgramDirectory.resolve("render/modules.json").readText())
    buildMap {
        for (i in 0 until paths.length()) {
            val path = paths.getString(i)
            val stream = requireNotNull(CardFiles::class.java.getResourceAsStream(path)) { "缺少渲染资源：$path" }
            put(path, stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        }
    }
}

internal fun runCardScript(script: String, request: JSONObject): String {
    val route = if (script == "files.py" && request.optString("action") in setOf("preview", "export"))
        CardExportRoutes.requireFor(request.getString("format"), CardExportRoutes.Host.WINDOWS) else null
    if (route != null) {
        request.put("pipeline", route.pipeline.name.lowercase())
        request.put("view", route.view?.name?.lowercase())
    }
    if (route?.pipeline == CardExportRoutes.Pipeline.VISUAL) {
        request.put("modules", JSONObject(rendererModules))
    }
    val process = CompanyHost.platform.python("desktop/card/$script", useConfiguredReader = request.optString("action") == "read")
    process.outputStream.bufferedWriter().use { it.write(request.toString()) }
    val result = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { result.takeLast(1500) }
    return result
}
