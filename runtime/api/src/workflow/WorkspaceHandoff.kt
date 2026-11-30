package com.mindtravel.reduction.core.workflow

import org.json.JSONArray
import org.json.JSONObject

/** Host-captured identity of an original belonging to the submitted user message. */
data class ChiefAttachment(val id: String, val name: String, val mediaType: String, val sha256: String) {
    init {
        require(id.isNotBlank() && id.length <= 128 && id.none(Char::isISOControl)) { "附件身份无效" }
        require(name.isNotBlank() && name !in setOf(".", "..") && name.length <= 255 &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件文件名无效" }
        require(mediaType.isNotBlank() && mediaType.length <= 255 && mediaType.none(Char::isISOControl)) { "附件类型无效" }
        require(sha256.matches(Regex("[a-f0-9]{64}"))) { "附件摘要无效" }
    }
    fun toJson() = JSONObject().put("id",id).put("name",name).put("mediaType",mediaType).put("sha256",sha256)
    companion object {
        const val MAX_FILES = 4
        const val MAX_BYTES = 100L * 1024 * 1024
        fun fromJson(value: JSONObject): ChiefAttachment {
            require(value.keySet() == setOf("id","name","mediaType","sha256")) { "附件身份字段无效" }
            return ChiefAttachment(value.getString("id"),value.getString("name"),value.getString("mediaType"),value.getString("sha256"))
        }
    }
}

/** The persisted user message that should receive a Chief's eventual result. */
data class ChiefDispatchOrigin(val messageId: String, val at: Long, val attachments: List<ChiefAttachment> = emptyList()) {
    init {
        require(attachments.size <= ChiefAttachment.MAX_FILES && attachments.map { it.id }.distinct().size == attachments.size) {
            "消息附件最多四份，且身份不能重复"
        }
    }
    fun attachmentsJson() = JSONArray(attachments.map(ChiefAttachment::toJson))
}

/** Only intent for this project crosses the Assistant-to-Chief boundary. A quotation stays verbatim. */
data class WorkspaceHandoff(val intentQuote:String, val acceptance:String, val constraints:String) {
    fun toJson()=JSONObject().apply {
        if(intentQuote.isNotEmpty())put("intentQuote",intentQuote)
        if(acceptance.isNotEmpty())put("acceptance",acceptance)
        if(constraints.isNotEmpty())put("constraints",constraints)
    }

    companion object {
        fun from(input:JSONObject,userText:String?=null):WorkspaceHandoff {
            fun field(name:String):String {
                if(!input.has(name))return ""
                val value=input.opt(name) as? String ?: throw IllegalArgumentException("交接字段需要文本")
                return value.trim().also { require(it.length<=2000) { "交接字段最多 2000 字" } }
            }
            val quote=field("intentQuote")
            require(userText==null || userText.contains(quote)) { "请摘录本轮用户原话" }
            return WorkspaceHandoff(quote,field("acceptance"),field("constraints"))
        }
    }
}
