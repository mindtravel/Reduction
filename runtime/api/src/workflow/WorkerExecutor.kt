package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** An opaque destination identity, independent of model selection and credentials. */
@JvmInline
value class WorkerExecutorRoute(val wire: String) {
    companion object {
        fun bind(kind: String, vararg destination: String): WorkerExecutorRoute {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(JSONArray(destination.toList()).toString().toByteArray(Charsets.UTF_8))
            return WorkerExecutorRoute("$kind/${bytes.joinToString("") { "%02x".format(it) }}")
        }
    }
}

/** Operations on existing legacy executions and their receipts. */
interface WorkerExecutor {
    val route: WorkerExecutorRoute
    val isConfigured: Boolean get() = true
    val capturesFinalReceipt: Boolean get() = false
    fun checkReady() {}
    fun progress(folder: String, id: String): WorkerExecutionReceipt.Progress
    /** True only for a confirmed stop. False means the attempt had already ended. */
    fun stop(folder: String, id: String): Boolean
    fun changes(folder: String): String = ""
    fun projectWorkspace(script: String, request: JSONObject): String
}
