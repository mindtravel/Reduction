package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.workflow.PhoneTaskOperations
import com.mindtravel.reduction.runtime.model.TaskModelRoles
import org.json.JSONObject

/**
 * The phone's sealed window onto the computer's tasks: a connection check and the task page's
 * reads and controls. The conversation does not pass through here; it travels with the
 * personal library and is answered on the computer.
 */
internal class PhoneWorkspaceControl(
    private val exchange: SealedPersonalExchange,
    private val pcGateway: PcGateway,
    private val configuredProfile: () -> PcProfile,
    private val connectionGeneration: (PcProfile) -> Long = { 0L },
    private val connectionFailed: (PcProfile, Long, Throwable) -> Unit = { _, _, _ -> },
    private val taskModelsChanged: () -> Unit = {},
) {
    private data class ModelCatalog(val profile: PcProfile, val hostKey: String, val peer: String,
                                    val generation: Long, val taskRoles: String?)
    @Volatile private var modelCatalog: ModelCatalog? = null

    private fun rememberModels(profile: PcProfile, key: String, peer: String, generation: Long, value: JSONObject?) {
        if (generation < 0 || generation != connectionGeneration(profile)) return
        val next = value?.let { ModelCatalog(profile, key, peer, generation, TaskModelRoles.parse(it.optJSONObject("taskRoles"))?.toString()) }
        val previous = modelCatalog
        modelCatalog = next
        if (previous != next && (previous?.taskRoles != null || next?.taskRoles != null)) taskModelsChanged()
    }

    fun verifyConnection(profile: PcProfile, cancellation: CancelSignal): ComputerAccess {
        cancellation.ensureActive()
        check(configuredProfile() == profile) { "电脑连接已变化" }
        val key = pcGateway.pairedHostKey(profile) ?: return ComputerAccess.PAIRING_REQUIRED
        val pair = library(profile, key)
        if (pair == null) {
            val endpoint = endpoints.select(profile, key, cancellation).endpoint
            val raw = pcGateway.sendToPinnedHost(profile, key, endpoint.command(PhoneBackendRoute.HEALTH), byteArrayOf(), cancellation)
            val health = JSONObject(raw)
            require(health.optString("protocol") == PersonalWire.PROTOCOL &&
                health.optString("library").isNotBlank()) { "电脑没有返回有效的个人库健康回执" }
            return ComputerAccess.PAIRING_REQUIRED
        }
        val request = JSONObject().put("protocol", PROTOCOL).put("operation", "check").put("credential", pair.identity)
        val generation = connectionGeneration(profile)
        val reply = send(profile, request, key, cancellation, expectedPeer = pair.identity)
            ?: throw NetworkException("电脑没有返回连接检查回执")
        require(reply.optString("protocol") == PROTOCOL) { "电脑连接协议不兼容" }
        if (reply.has("error")) throw ApiException(reply.getString("error"))
        val value = reply.getJSONObject("value")
        if (value.optBoolean("authorized") != true) {
            rememberModels(profile, key, pair.identity, generation, null)
            return ComputerAccess.AUTHORIZATION_REQUIRED
        }
        cancellation.ensureActive()
        rememberModels(profile, key, pair.identity, generation, value)
        return ComputerAccess.READY
    }

    /** Settings read the last sealed check locally. Typing never contacts the desktop. */
    fun modelAvailability(): JSONObject? {
        val profile = configuredProfile()
        val hostKey = pcGateway.pairedHostKey(profile) ?: return null
        val peer = library(profile, hostKey)?.identity ?: return null
        val known = modelCatalog?.takeIf { it.profile == profile && it.hostKey == hostKey && it.peer == peer &&
            it.generation == connectionGeneration(profile) && pcGateway.isConnectedTo(profile) }
        return JSONObject().apply {
            known?.taskRoles?.let { TaskModelRoles.parse(JSONObject(it))?.let { roles -> put("taskRoles", roles) } }
        }
    }

    val endpoints = PhoneBackendSelection(pcGateway) { profile, key ->
        val pair = library(profile, key)
        PhoneBackendSelection.Binding(connectionGeneration(profile), pair?.library?.value, pair?.identity, localLibraryId())
    }

    private fun library(profile: PcProfile, hostKey: String): SealedPersonalExchange.Pairing? {
        require(configuredProfile() == profile && pcGateway.pairedHostKey(profile) == hostKey) { "工作区控制连接已变化" }
        return exchange.controlPairing(BlobHash.of(pcGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value)
    }

    private fun localLibraryId() = exchange.health().getString("library")

    fun readTasks(operation: String, args: JSONObject): Any {
        val profile = configuredProfile()
        require(pcGateway.isConnectedTo(profile)) { "请先连接电脑" }
        require(operation in PhoneTaskOperations.phoneSends)
        return taskView(profile, operation, args)
    }

    private fun taskView(profile: PcProfile, operation: String, args: JSONObject): Any {
        val hostKey = requireNotNull(pcGateway.pairedHostKey(profile)) { "请先核对电脑连接" }
        val credential = library(profile, hostKey)?.identity ?: error("请先在电脑授权手机工作区控制")
        val generation = connectionGeneration(profile)
        val sourceLibrary = localLibraryId()
        require(generation >= 0) { "电脑连接已停止，请重新连接" }
        val query = JSONObject().put("protocol", PROTOCOL).put("operation", "task")
            .put("credential", credential).put("action", operation).put("args", JSONObject(args.toString()))
        val response = send(profile, query, hostKey, expectedPeer = credential) ?: error("未收到工作区控制回执")
        require(connectionGeneration(profile) == generation && configuredProfile() == profile &&
            localLibraryId() == sourceLibrary && library(profile, hostKey)?.identity == credential) { "工作区控制回执的连接或个人库已变化" }
        if (response.has("error")) error(response.getString("error"))
        return response.get("value")
    }

    private fun send(profile: PcProfile, payload: JSONObject, hostKey: String, cancellation: CancelSignal? = null,
                     expectedPeer: String? = null): JSONObject? {
        val generation = connectionGeneration(profile)
        if (generation < 0) throw ApiException("电脑连接已停止，请重新连接")
        return try {
            sendPacket(profile, payload, hostKey, cancellation, expectedPeer)
        } catch (error: Exception) {
            endpoints.invalidate()
            val failure = when (error) {
                is org.json.JSONException -> ApiException("电脑返回了无效的控制回执", error)
                is java.io.IOException -> NetworkException("电脑连接传输中断", error)
                else -> error
            }
            connectionFailed(profile, generation, failure)
            throw failure
        }
    }

    private fun sendPacket(profile: PcProfile, payload: JSONObject, hostKey: String, cancellation: CancelSignal?,
                           expectedPeer: String?): JSONObject? {
        require(configuredProfile() == profile && pcGateway.isConnectedTo(profile)) { "电脑连接已变化" }
        val pair = library(profile, hostKey) ?: error("请先完成个人库直连配对")
        require(expectedPeer == null || pair.identity == expectedPeer) { "个人库配对已变化" }
        val request = exchange.controlRequest(pair, payload)
        val selected = endpoints.select(profile, hostKey, cancellation)
        require(selected.binding.peer == pair.identity) { "个人库配对已变化" }
        val raw = pcGateway.sendToPinnedHost(profile, hostKey, selected.endpoint.command(PhoneBackendRoute.CONTROL),
            request.packet.toString().toByteArray(Charsets.UTF_8), cancellation)
        require(configuredProfile() == profile && pcGateway.isConnectedTo(profile) && pcGateway.pairedHostKey(profile) == hostKey &&
            connectionGeneration(profile) == selected.binding.generation) { "控制回执的连接已变化" }
        require(library(profile, hostKey)?.identity == pair.identity && localLibraryId() == selected.binding.local) { "控制回执的个人库配对已变化" }
        if (raw.isBlank()) throw NetworkException("电脑没有返回控制回执")
        return exchange.controlReply(request, JSONObject(raw))
    }

    companion object {
        const val PROTOCOL = "workspace-control-v1"
        val COMMAND get() = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.CONTROL)
    }
}
