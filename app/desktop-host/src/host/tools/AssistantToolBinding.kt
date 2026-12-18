package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import java.security.MessageDigest

/** One selection supplies declarations, membership checks and the guarded executors. */
internal class AssistantToolBinding @JvmOverloads constructor(
    val tools: List<ChatTool>,
    private val packageVersions: List<Pair<String, String>>,
    private val onRelease: () -> Unit = {}
) {
    val registry by lazy { ToolRegistry(tools, onRelease = onRelease) }

    fun release() = onRelease()

    /** Names this exact tool selection, so a grant made for it lapses when the installed packages change. */
    fun scope(owner: String, turn: String): String {
        val input = JSONArray(listOf(owner, turn, JSONArray(packageVersions.map { (id, epoch) ->
            JSONArray(listOf(id, epoch))
        }))).toString()
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
