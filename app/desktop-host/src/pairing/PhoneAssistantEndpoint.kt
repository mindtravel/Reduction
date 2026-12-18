package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.runtime.api.workflow.PhoneTaskOperations
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.TaskModelRoles
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * The paired phone's grant to read and steer this computer's tasks. The conversation itself is
 * not here: the phone saves what it is told into the personal library and the computer answers
 * it as one conversation (see Conversation.answersArrivals).
 */
internal class PhoneAssistantEndpoint @JvmOverloads constructor(
    config: File,
    private val settings: () -> AppSettings,
    private val workspaceScope: (String) -> String,
    private val libraryIdentity: () -> String?,
    private val sourceLibraryId: () -> String,
    private val taskView: (String, JSONObject) -> Any,
    private val taskControl: ((String, JSONObject, WorkspaceAuthorization) -> Any)? = null,
    private val harnessActivation: () -> String = { "" },
    private val workspaceAccess: (AppSettings) -> AssistantWorkspaceAccess = { AssistantWorkspaceAccess.resolve(it, workspaceScope) },
    private val taskRoles: () -> JSONObject? = { null },
) {
    private val digestFile = File(config, "workspace-control.sha256")
    private data class PairedPhone(val digest: String, val generation: UUID, val identity: String) {
        val source get() = "phone/$generation"
    }
    @Volatile private var pairedPhone = runCatching {
        val lines = digestFile.readText().trim().lines()
        val hash = lines.first().takeIf(CREDENTIAL::matches) ?: return@runCatching null
        require(lines.size == 3)
        val generation=UUID.fromString(lines[1])
        val identity = lines[2].also { require(CREDENTIAL.matches(it)) }
        PairedPhone(hash, generation, identity)
    }.getOrNull()

    @Synchronized
    fun manage(action: String, peer: String? = null): JSONObject = when (action) {
        "status" -> status()
        "grant" -> {
            val identity = requireNotNull(libraryIdentity()) { "请先连接并配对手机的个人库" }
            require(peer == digest(identity)) { "已配对手机发生变化，请重新查看授权状态" }
            authorizeLibraryPeer(identity)
            status()
        }
        "revoke" -> {
            writePrivateText(digestFile.toPath(), "")
            pairedPhone = null
            status()
        }
        else -> error("未知的手机授权操作")
    }

    private fun status(): JSONObject {
        val identity = libraryIdentity()
        val grant = pairedPhone
        return JSONObject().put("peer", identity?.let(::digest))
            .put("paired", identity != null && grant != null && grant.identity == identity)
    }

    fun activeSource(): String? = pairedPhone?.takeIf { it.identity == libraryIdentity() }?.source

    /** Short authorization lease for the delivery Hub; action must not await runtime work. */
    @Synchronized
    internal fun <T> withCurrentPeer(action: (String?) -> T): T = action(activeSource())

    private fun saveGrant(phone: PairedPhone) {
        val record = listOf(phone.digest, phone.generation.toString(), requireNotNull(phone.identity))
        writePrivateText(digestFile.toPath(), record.joinToString("\n", postfix = "\n"))
        pairedPhone = phone
    }

    /** Only the local desktop settings or a completed owner-approved bootstrap can call this. */
    @Synchronized
    fun authorizeLibraryPeer(identity: String) {
        require(CREDENTIAL.matches(identity) && identity == libraryIdentity()) { "当前配对的手机已经变化" }
        if (pairedPhone?.identity == identity) return
        saveGrant(PairedPhone(digest(identity), UUID.randomUUID(), identity))
    }

    @Synchronized
    private fun authorized(identity: String, payload: JSONObject): PairedPhone? {
        val grant = pairedPhone ?: return null
        if (identity != libraryIdentity()) return null
        return grant.takeIf { it.identity == identity && payload.optString("credential") == identity }
    }

    @Synchronized
    private fun <T> withAuthorization(phone: PairedPhone, action: () -> T): T {
        require(phone == pairedPhone && phone.identity == libraryIdentity()) { "手机授权已撤销" }
        return action()
    }


    private fun taskAuthorization(phone: PairedPhone, controlArgs: JSONObject? = null): WorkspaceAuthorization {
        val (library, version, activation) = withAuthorization(phone) {
            val activation = harnessActivation()
            val access = workspaceAccess(settings())
            if (controlArgs != null) {
                val project = controlArgs.getString("project")
                val expected = access.bindings.singleOrNull { it.first.projectId == project }?.second
                require(!expected.isNullOrEmpty() && controlArgs.opt("scope") == expected) { "工作区绑定或授权已变化" }
            }
            require(activation == harnessActivation()) { "任务 Harness 已变化" }
            Triple(sourceLibraryId(), access.version().toString(), activation)
        }
        return object : WorkspaceAuthorization {
            override fun <T> withCurrent(action: () -> T): T = withAuthorization(phone) {
                require(sourceLibraryId() == library) { "个人库已变化" }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                require(workspaceAccess(settings()).version().toString() == version) {
                    "工作区绑定或授权已变化"
                }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                action()
            }
        }
    }


    /** A refusal travels back sealed, so it is also said here: otherwise nothing outside the phone shows why a request failed. */
    fun handle(identity: String, payload: JSONObject, size: Int): JSONObject = answer(identity, payload, size).also { reply ->
        val refusal = reply.optString("error")
        if (refusal.isNotEmpty()) {
            val name = listOf(payload.opt("operation"), payload.opt("action")).filterIsInstance<String>().joinToString("/").take(60)
            System.err.println("Phone request $name refused: $refusal")
        }
    }

    private fun answer(identity: String, payload: JSONObject, size: Int): JSONObject {
        val response = JSONObject().put("protocol", PROTOCOL)
        val operation = payload.opt("operation")
        val limit = if (operation == "task" && payload.optString("action") == "panel") WorkspacePanelRequest.MAX_CARRIER_BYTES
            else MAX_REQUEST_BYTES
        if (size > limit) return response.put("error", "手机请求过长")
        return try {
            val phone = authorized(identity, payload) ?: return if (operation == "check") response.put("value", JSONObject())
                else response.put("error", "请在电脑的「手机委派授权」中授权这台手机，再重试")
            when (operation) {
                // The connection check: an authorized phone learns the computer's task roles for display.
                "check" -> {
                    val roles = TaskModelRoles.parse(try { taskRoles() } catch (_: Exception) { null })
                    withAuthorization(phone) { response.put("value", JSONObject().put("authorized", true).putOpt("taskRoles", roles)) }
                }
                "task" -> task(phone, payload, response)
                else -> response.put("error", "未知的手机操作")
            }
        } catch (e: com.mindtravel.reduction.runtime.api.NetworkException) {
            response.put("error", e.message?.take(240) ?: "电脑暂时无法连接")
        } catch (_: JSONException) {
            response.put("error", "手机请求参数格式有误")
        } catch (e: IllegalArgumentException) {
            response.put("error", e.message?.take(240) ?: "手机请求参数无效")
        } catch (e: IllegalStateException) {
            response.put("error", e.message?.take(240) ?: "电脑暂时无法处理")
        } catch (_: Exception) {
            response.put("error", "电脑暂时无法处理，请稍后重试")
        }
    }

    private fun task(phone: PairedPhone, payload: JSONObject, response: JSONObject): JSONObject {
        val action = payload.getString("action")
        val args = payload.getJSONObject("args")
        val control = taskControl
        if (action == "panel") {
            requireNotNull(control) { "电脑未接入工作区控制" }
            val request = WorkspacePanelRequest.parse(args)
            val authority = taskAuthorization(phone, JSONObject().put("project", request.project).put("scope", request.authorizationId))
            val result = control(action, args, authority)
            return authority.withCurrent { response.put("value", result) }
        }
        if (action in PhoneTaskOperations.desktopRead) {
            val authority = taskAuthorization(phone)
            val value = taskView(action, args)
            return authority.withCurrent { response.put("value", value) }
        }
        if (action in PhoneTaskOperations.desktopControl || action == "answer" && control != null) {
            requireNotNull(control) { "电脑未接入工作区控制" }
            val authority = taskAuthorization(phone, args.takeIf { action != "answer" })
            authority.withCurrent { Unit }
            val value = control(action, args, authority)
            return authority.withCurrent { response.put("value", value) }
        }
        return withAuthorization(phone) { response.put("value", taskView(action, args)) }
    }

    companion object {
        const val PROTOCOL = "workspace-control-v1"
        private const val MAX_REQUEST_BYTES = 256 * 1024
        private val CREDENTIAL = Regex("[0-9a-f]{64}")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
