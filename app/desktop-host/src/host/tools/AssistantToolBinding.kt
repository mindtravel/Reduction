package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import java.security.MessageDigest

/** Transport exposure is intentional: classpath tools remain local to the desktop. */
internal enum class AssistantToolExposure { LOCAL, PAIRED_PHONE }

/** One selection supplies declarations, membership checks and the guarded executors. */
internal class AssistantToolBinding @JvmOverloads constructor(
    val tools: List<ChatTool>,
    private val packageVersions: List<Pair<String, String>>,
    private val onRelease: () -> Unit = {}
) {
    val registry by lazy { ToolRegistry(tools, onRelease = onRelease) }

    fun release() = onRelease()

    fun scope(owner: String, turn: String): String {
        val input = JSONArray(listOf(owner, turn, JSONArray(packageVersions.map { (id, epoch) ->
            JSONArray(listOf(id, epoch))
        }))).toString()
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    // These shared façade functions execute on the calling Assistant client; the model proxy
    // may describe them without gaining a desktop executor for them. Registered tools must have
    // both a declaration and an executor, not merely a name.
    fun permitsInferenceTool(name: String): Boolean =
        name in ConversationToolProtocol.names ||
            (name in registry && registry.specs().any { it.name == name })
}

