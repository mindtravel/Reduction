package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.*
import org.json.JSONArray
import org.json.JSONObject

/** The public selection and the send path use the same bounded contract. */
data class ModelCapabilities(
    val inputs: Set<ModelContent>,
    val outputs: Set<ModelContent>,
    val tools: Boolean,
    val source: String
) {
    fun intersect(other: ModelCapabilities) = ModelCapabilities(
        inputs intersect other.inputs, outputs intersect other.outputs, tools && other.tools, other.source
    )

    fun toJson() = JSONObject().put("inputs",JSONArray(inputs.map { it.name.lowercase() }))
        .put("outputs",JSONArray(outputs.map { it.name.lowercase() })).put("tools",tools).put("source",source)

    fun check(input: ModelInput) {
        input.cancellation.ensureActive()
        fun unsupported(message: String): Nothing = throw ModelFailure(ModelFailureKind.UNSUPPORTED,message)
        if (ModelContent.TEXT !in inputs) unsupported("当前接入无法接收文字")
        if (input.requiredOutput !in outputs) unsupported("当前接入无法返回所需类型，请保留草稿并更换模型")
        if (input.requirement == ToolRequirement.REQUIRED) {
            if (!tools) unsupported("当前接入不支持工具调用")
            if (input.tools.isEmpty()) throw ModelFailure(ModelFailureKind.INVALID_INPUT,"必需工具调用没有声明工具")
        }
        for (message in input.messages) for (image in message.images) {
            if (ModelContent.IMAGE !in inputs) unsupported(if (source=="unknown")
                "尚未确认当前模型能接收图片，请保留原图并刷新模型状态" else "当前接入无法接收图片，请保留原图并更换模型")
            if (image.mediaType !in ChatImage.KINDS || image.base64.isBlank() || image.base64.length > ChatImage.MAX_BASE64_CHARS)
                throw ModelFailure(ModelFailureKind.INVALID_INPUT,"图片格式或大小无效，请重新选择图片")
        }
    }

    companion object {
        /** Share the capability contract, never arbitrary adapter metadata, with a paired device. */
        fun publicView(caps: JSONObject): JSONObject {
            fun types(key: String): Set<ModelContent> {
                val values = caps.optJSONArray(key) ?: return emptySet()
                return ModelContent.entries.filterTo(linkedSetOf()) { type ->
                    (0 until values.length()).any { values.opt(it) == type.name.lowercase() }
                }
            }
            val source = (caps.opt("source") as? String)?.takeIf { it in setOf("preset","discovered","host") } ?: "unknown"
            return ModelCapabilities(types("inputs"),types("outputs"),caps.opt("tools") == true,source).toJson()
        }

        /** Only modalities with a message representation and an output event on this host. */
        val host = ModelCapabilities(setOf(ModelContent.TEXT,ModelContent.IMAGE),setOf(ModelContent.TEXT),true,"host")
        fun received(types: Collection<String>, source: String): ModelCapabilities {
            val known = ModelContent.entries.filterTo(linkedSetOf()) { it.name.lowercase() in types }
            return host.intersect(host.copy(inputs=known,source=source))
        }
        val unknown = received(listOf("text"),"unknown")
    }
}
