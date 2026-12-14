package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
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
        private val sources = setOf("preset","discovered","host","unknown")

        /** Only modalities with a message representation and an output event on this host. */
        val host = ModelCapabilities(setOf(ModelContent.TEXT,ModelContent.IMAGE),setOf(ModelContent.TEXT),true,"host")

        /**
         * The single capability parse. Both transport input and the public projection intersect
         * the declared or discovered modalities with what this host can actually carry.
         */
        private fun intersect(
            inputs: Collection<ModelContent>, outputs: Collection<ModelContent>, tools: Boolean, source: String
        ): ModelCapabilities = host.intersect(ModelCapabilities(
            inputs.toCollection(linkedSetOf()), outputs.toCollection(linkedSetOf()), tools,
            source.takeIf { it in sources } ?: "unknown"
        ))

        private fun types(values: JSONArray?): Set<ModelContent> {
            if (values == null) return emptySet()
            val names = (0 until values.length()).mapNotNull { values.opt(it) as? String }.toSet()
            return ModelContent.entries.filterTo(linkedSetOf()) { it.name.lowercase() in names }
        }

        fun parse(caps: JSONObject): ModelCapabilities = intersect(
            types(caps.optJSONArray("inputs")), types(caps.optJSONArray("outputs")),
            caps.opt("tools") == true, caps.opt("source") as? String ?: "unknown"
        )

        /** Share the same bounded contract, never arbitrary adapter metadata, with a paired device. */
        fun publicView(caps: JSONObject): JSONObject = parse(caps).toJson()

        fun received(types: Collection<String>, source: String): ModelCapabilities = intersect(
            ModelContent.entries.filterTo(linkedSetOf()) { it.name.lowercase() in types },
            setOf(ModelContent.TEXT), true, source
        )

        /**
         * Resolve one provider + model + endpoint. UI, negotiate, send and paired forwarding
         * all consume this result. Local discovery supplies the capabilities it last verified.
         */
        fun resolve(provider: String, model: String, base: String, local: ModelCapabilities? = null): ModelCapabilities {
            if (local != null) return intersect(local.inputs, local.outputs, local.tools, local.source)
            val declared = ModelPlugins.provider(provider) ?: return unknown
            if (declared.inputs.isEmpty() || declared.defaultModel != model ||
                base.trimEnd('/') !in declared.officialBaseUrls) return unknown
            return received(declared.inputs, "preset")
        }

        val unknown = received(listOf("text"),"unknown")
    }
}
