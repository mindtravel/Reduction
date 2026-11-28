package com.mindtravel.reduction.core.tool

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** An opaque destination identity, independent of model selection and credentials. */
@JvmInline
value class StaffExecutorRoute(val wire: String) {
    companion object {
        fun bind(kind: String, vararg destination: String): StaffExecutorRoute {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(JSONArray(destination.toList()).toString().toByteArray(Charsets.UTF_8))
            return StaffExecutorRoute("$kind/${bytes.joinToString("") { "%02x".format(it) }}")
        }
    }
}

/** Operations on existing legacy executions and their receipts. */
interface StaffExecutor {
    val route: StaffExecutorRoute
    val isConfigured: Boolean get() = true
    val capturesFinalReceipt: Boolean get() = false
    fun checkReady() {}
    fun progress(folder: String, id: String): AgentHarness.Progress
    /** True only for a confirmed stop. False means the attempt had already ended. */
    fun stop(folder: String, id: String): Boolean
    fun changes(folder: String): String = ""
    fun projectWorkspace(script: String, request: JSONObject): String
}
