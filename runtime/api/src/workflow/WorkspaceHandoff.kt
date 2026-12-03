package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import org.json.JSONObject

/** Host-captured identity of an original belonging to the submitted user message. */
data class OriginAttachment(val id: String, val name: String, val mediaType: String, val sha256: String) {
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
        fun fromJson(value: JSONObject): OriginAttachment {
            require(value.keySet() == setOf("id","name","mediaType","sha256")) { "附件身份字段无效" }
            return OriginAttachment(value.getString("id"),value.getString("name"),value.getString("mediaType"),value.getString("sha256"))
        }
    }
}

/** Current personal libraries have one synchronized Assistant conversation. Diagnostic chats are not source identity. */
const val ASSISTANT_MAIN_CONVERSATION = "assistant-main"

/** Host-captured original message identity; the optional pair keeps earlier callers readable during replacement. */
data class DispatchOrigin(val messageId: String, val at: Long, val attachments: List<OriginAttachment> = emptyList(),
                               val libraryId: String? = null, val conversationId: String? = null) {
    init {
        require(attachments.size <= OriginAttachment.MAX_FILES && attachments.map { it.id }.distinct().size == attachments.size) {
            "消息附件最多四份，且身份不能重复"
        }
        require((libraryId==null)==(conversationId==null)) { "原库与会话身份必须同时提供" }
        for(identity in listOfNotNull(libraryId,conversationId))require(identity.isNotBlank()&&identity.none(Char::isISOControl)) {
            "原消息来源身份无效"
        }
    }
    fun attachmentsJson() = JSONArray(attachments.map(OriginAttachment::toJson))
}

/** Only intent for this project crosses the Assistant-to-workspace boundary. A quotation stays verbatim. */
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
