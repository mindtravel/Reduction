package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import org.json.JSONObject
import java.io.File

fun main() {
    val call = JSONObject(System.`in`.bufferedReader().use { it.readText() })
    val plugins = ToolPlugins(File(System.getenv("REDUCTION_CONFIG_DIR")).apply { mkdirs() })
    val name = call.getString("tool")
    if (name == "set-enabled") {
        plugins.settings(JSONObject().put("id", "mika-phone").put("enabled", call.getBoolean("enabled")))
        println(JSONObject().put("permitted", plugins.permits("mika_phone_task")))
        return
    }
    require(name in setOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel"))
    val args = call.optJSONObject("args") ?: JSONObject()
    args.put("summary", "Verify the isolated Mika test phone")
    val result = ToolRegistry(plugins.nativeTools()).executeWithOutcome(name, args.toString())
    println(JSONObject().put("toolStatus", result.status.name).put("code", result.errorCode ?: JSONObject.NULL)
        .put("receipt", if (result.text.trimStart().startsWith("{")) JSONObject(result.text) else result.text))
}
