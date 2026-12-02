package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults

import java.net.URI
import org.json.JSONObject

/** Desktop-owned endpoints and credential references, read atomically at request admission. */
class LocalApiConnection private constructor(val id: String, val endpoint: String, val credential: String,
    val revision: Long) {
    internal fun status() = JSONObject().put("ok",true).put("id",id).put("endpoint",endpoint)
        .put("credentialSet",credential.isNotEmpty()).put("revision",revision)

    internal fun update(input: JSONObject, values: JSONObject, seal: ((String)->String)?) {
        val next = (input.get("endpoint") as? String ?: error("请输入服务地址")).trim()
        val action = input.getString("credentialAction")
        require(action in setOf("keep","clear","replace") && input.has("credential") == (action == "replace"))
        if (next.isNotEmpty()) {
            val uri = runCatching { URI(next) }.getOrElse { error("服务地址格式无效") }
            require(uri.scheme in (if(id=="realtime") setOf("wss","https") else setOf("http","https")) &&
                uri.host != null && uri.userInfo == null && uri.rawFragment == null && uri.rawQuery == null &&
                uri.port in -1..65535 && uri.port != 0) { "服务地址格式无效" }
        }
        require(id == "mika" || next.isNotEmpty()) { "请输入服务地址" }
        require(id !in setOf("dot") || action == "keep") { "本机中继无需独立凭据" }
        require(credential.isEmpty() || next == endpoint || action != "keep") { "更换地址时须替换或清除凭据" }
        val secret = when(action) {
            "replace" -> (input.get("credential") as? String)?.trim()?.takeIf { it.isNotEmpty() &&
                it.length <= 8192 && it.none(Char::isISOControl) } ?: error("凭据无效")
            "clear" -> ""
            else -> credential
        }
        if(id=="mika" && secret.isNotEmpty())require(java.io.File(secret).isAbsolute) { "请选择令牌文件的绝对路径" }
        if(id=="mika")require(next.isEmpty() == secret.isEmpty()) { "网络连接须同时保存地址与令牌文件；清空两项恢复 USB" }
        val record=JSONObject().put("endpoint",next).put("revision",revision+1)
        if(secret.isNotEmpty()) {
            if(id in setOf("realtime","search","asr","tts"))record.put("sealedCredential",requireNotNull(seal)(secret))
            else record.put("credential",secret)
        }
        values.put("local-api.v1."+id,record)
    }

    companion object {
        fun read(id: String, values: JSONObject, open: ((String)->String)?): LocalApiConnection {
            val endpoint = DesktopDefaults.localApi(id)
            val key="local-api.v1."+id
            val record=if(values.has(key))values.getJSONObject(key) else null
            return LocalApiConnection(id,record?.getString("endpoint") ?: endpoint,if(id in setOf("realtime","search","asr","tts")){
                    if(record?.has("sealedCredential")==true)requireNotNull(open)(record.getString("sealedCredential")) else ""
                } else record?.optString("credential").orEmpty(),
                record?.getLong("revision") ?: 0)
        }
    }
}
