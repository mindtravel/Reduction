package com.mindtravel.reduction.core.workflow

import org.json.JSONObject

/** The persisted user message that should receive a Chief's eventual result. */
data class ChiefDispatchOrigin(val messageId: String, val at: Long)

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
