package com.mindtravel.reduction.plugin.tool.support

import org.json.JSONArray
import org.json.JSONObject

/** The keys below already belong to the local integrations file. Secrets never enter the status payload. */
internal object SavedIntegrationFields {
    private data class Field(val key: String, val label: String, val type: String = "text")
    private val groups = mapOf(
        "email" to listOf(Field("EMAIL_API_URL","邮件 API 地址","url"), Field("EMAIL_API_TOKEN","邮件 API 凭据","secret"),
            Field("SMTP_HOST","SMTP 主机"), Field("SMTP_PORT","SMTP 端口","port"), Field("SMTP_SECURITY","SMTP 安全方式","security"),
            Field("SMTP_USER","SMTP 用户"), Field("SMTP_PASSWORD","SMTP 密码","secret"),
            Field("SMTP_FROM","发件地址"), Field("SMTP_TO","默认收件地址")),
        "wechat" to listOf(Field("WECHAT_WEBHOOK_URL","通知 Webhook（可能包含凭据）","secret-url"),
            Field("WECHAT_WEBHOOK_TOKEN","通知凭据","secret")),
        "zhihu" to listOf(Field("ZHIHU_FEED_URL","知乎内容源地址","url"), Field("ZHIHU_COOKIE","知乎凭据","secret"))
    )

    private fun fields(id: String) = groups[id] ?: error("未知插件连接")

    fun status(id: String, data: JSONObject): JSONObject {
        val values = JSONArray()
        for (f in fields(id)) {
            val value = data.optString(f.key)
            val row = JSONObject().put("key",f.key).put("label",f.label).put("type",f.type)
            if (f.type.startsWith("secret")) row.put("configured",value.isNotEmpty()) else row.put("value",value)
            values.put(row)
        }
        return JSONObject().put("ok",true).put("id",id).put("fields",values)
            .put("revision",data.optLong("integration-revision.v1."+id,0))
    }

    fun edit(id: String, request: JSONObject, data: JSONObject) {
        val schema=fields(id)
        val revision=data.optLong("integration-revision.v1."+id,0)
        val base=request.opt("revision")
        require((base is Int || base is Long) && (base as Number).toLong()==revision) { "配置已改变，请重新读取" }
        val changes=request.getJSONObject("changes")
        require(changes.keys().asSequence().all { key->schema.any { it.key==key } })
        val destinationsChanged=mutableSetOf<String>()
        for(f in schema) {
            if(!changes.has(f.key))continue
            val raw=changes.get(f.key) as? String ?: error("设置值必须是文本")
            val value=raw.trim()
            require(value.length<=MAX_INTEGRATION_VALUE_CHARS && value.none(Char::isISOControl)) { "设置值无效" }
            if(value.isNotEmpty())when(f.type){
                "url","secret-url" -> parseEndpoint(value)
                "port" -> require((value.toIntOrNull() ?: 0) in 1..65535) { "SMTP 端口无效" }
                "security" -> require(value in setOf("ssl","starttls","none")) { "SMTP 安全方式无效" }
            }
            if (((f.type=="url" || f.type=="secret-url") || f.key in setOf("SMTP_HOST","SMTP_PORT","SMTP_SECURITY","SMTP_USER")) &&
                data.optString(f.key)!=value)destinationsChanged.add(f.key)
        }
        val scopeFields=mapOf("EMAIL_API_TOKEN" to setOf("EMAIL_API_URL"), "SMTP_PASSWORD" to setOf("SMTP_HOST","SMTP_PORT","SMTP_SECURITY","SMTP_USER"),
            "WECHAT_WEBHOOK_TOKEN" to setOf("WECHAT_WEBHOOK_URL"), "ZHIHU_COOKIE" to setOf("ZHIHU_FEED_URL"))
        for((key,scope) in scopeFields)if(scope.any(destinationsChanged::contains)) {
            require(data.optString(key).isBlank() || changes.has(key)) { "更换地址或账户时请替换或清除对应凭据" }
        }
        for(key in changes.keys()){
            val value=changes.getString(key).trim()
            if(value.isEmpty())data.remove(key) else data.put(key,value)
        }
        data.put("integration-revision.v1."+id,revision+1)
    }
}
