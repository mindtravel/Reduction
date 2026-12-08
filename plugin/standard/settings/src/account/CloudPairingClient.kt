package com.mindtravel.reduction.plugin.standard.settings.account

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject

/** The unauthenticated cloud leg of a phone/desktop pairing. It never carries an account session. */
class CloudPairingClient(
    private val transport: (String, JSONObject?, String?, CancelSignal?) -> AccountResponse = ::accountRequest
) {
    data class Grant(val token: String, val library: String, val expiresIn: Long)

    fun redeem(code: String, signal: CancelSignal? = null): Grant {
        require(code.matches(Regex("[0-9a-f]{32}"))) { "请输入完整的电脑连接码" }
        val reply = transport("pair/redeem", JSONObject().put("code", code), null, signal)
        check(reply.status == 200) {
            when (reply.status) {
                400, 409 -> "连接码无效、已使用或已过期"
                429 -> "连接尝试过多，请稍后再试"
                else -> "暂时无法兑换电脑连接码"
            }
        }
        val body = reply.json()
        val token = body.getString("token")
        val library = body.getString("library")
        val expires = body.getLong("expires_in")
        require(token.matches(Regex("[A-Za-z0-9_-]{43}"))) { "云端配对回执无效" }
        require(library.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))) { "云端配对库标识无效" }
        require(expires in 60..31_536_000L) { "云端配对有效期无效" }
        return Grant(token, library, expires)
    }

    fun relay(route: String, token: String, packet: JSONObject?, signal: CancelSignal? = null): JSONObject {
        require(route in setOf("health", "join", "exchange", "parts", "control"))
        require((route == "health") == (packet == null))
        val reply = transport("sync/$route", packet, token, signal)
        check(reply.status == 200) {
            when (reply.status) {
                401 -> "电脑配对已失效，请重新扫码"
                403 -> "这台电脑没有可用的配对"
                409 -> "电脑个人库已变化，请重新扫码"
                else -> "暂时无法连接已配对的电脑"
            }
        }
        return reply.json()
    }
}
