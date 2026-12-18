package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.ModelEndpoint
import java.io.IOException

/** A custom entry as the user filled it in: the only address a probe may contact. */
data class EndpointTarget(val baseUrl: String, val key: String, val model: String,
                          val headers: Map<String, String> = emptyMap(), val sessionHeader: String = "") {
    // The key and header values are credentials, so they are never rendered.
    override fun toString() = "EndpointTarget(model=$model)"
}

/** Why an address did not answer an adapter's smallest request. It carries no server text, so it cannot carry a key. */
enum class ProbeFailure { REFUSED_KEY, NOT_FOUND, REJECTED }

/** One adapter's finding: whether the address speaks its protocol, and how it refused when it does not. */
data class EndpointAnswer(val speaks: Boolean, val failure: ProbeFailure? = null, val status: Int = 0)

/**
 * An adapter's knowledge of its own protocol, used to recognise a custom address. Requests go to
 * the target's address only; a connection that cannot be made is thrown as [IOException].
 */
interface EndpointProbe {
    /** The protocol's name as the user sees it. */
    val label: String

    /** Protocol names the address's own model list gives for the target's model; empty when it gives none. Not billed. */
    fun listed(target: EndpointTarget): List<String>

    /** Whether [protocol], as a model list spells it, is this adapter's protocol. */
    fun names(protocol: String): Boolean

    /** Sends the smallest real request, with the smallest output limit. */
    fun speak(target: EndpointTarget): EndpointAnswer
}

/** What detection settled on. [endpoint] is null when no adapter got an answer; [message] then says what to do. */
data class DetectedEndpoint(val endpoint: ModelEndpoint?, val label: String = "", val message: String = "")

/**
 * Finds the installed adapter a custom address speaks, so the user never chooses a protocol.
 * It only asks the adapters in turn; everything protocol-specific stays in their plugins.
 */
class EndpointDetector(plugins: List<ModelPlugin>) {
    // The default protocol is asked first, so an address that speaks several keeps today's behaviour.
    private val probes: List<Pair<String, EndpointProbe>> = plugins
        .flatMap { plugin -> plugin.adapters.sorted().mapNotNull { adapter -> plugin.probe(adapter)?.let { adapter to it } } }
        .distinctBy { it.first }
        .sortedByDescending { it.first == ModelEndpoint.DEFAULT_PROTOCOL }

    fun detect(target: EndpointTarget): DetectedEndpoint {
        if (target.baseUrl.isBlank() || target.model.isBlank()) return DetectedEndpoint(null, message = "请先填写 API 地址和模型 ID。")
        return try {
            ModelApi.validateBase(target.baseUrl)
            // What the address says about this model costs nothing and outranks trying each protocol.
            val listed = probes.firstNotNullOfOrNull { (_, probe) -> probe.listed(target).takeIf { it.isNotEmpty() } }
            val candidates = if (listed == null) probes else probes.filter { (_, probe) -> listed.any(probe::names) }
            if (candidates.isEmpty()) return DetectedEndpoint(null,
                message = "这个地址为该模型提供的接口暂不支持（" + listed.orEmpty().joinToString("、").take(60) + "）。")
            val failures = mutableListOf<EndpointAnswer>()
            for ((adapter, probe) in candidates) {
                val answer = probe.speak(target)
                if (answer.speaks) return DetectedEndpoint(ModelEndpoint(adapter, target.headers, target.sessionHeader), probe.label)
                failures += answer
            }
            DetectedEndpoint(null, message = explain(failures))
        } catch (_: IOException) {
            DetectedEndpoint(null, message = "连接不上这个地址，请检查 API 地址和网络。")
        } catch (_: java.net.URISyntaxException) {
            DetectedEndpoint(null, message = "API 地址或请求头无效，请检查后重试。")
        } catch (_: IllegalArgumentException) {
            DetectedEndpoint(null, message = "API 地址或请求头无效，请检查后重试。")
        }
    }

    // A missing path says the least, so any other refusal is reported first.
    private fun explain(failures: List<EndpointAnswer>): String {
        val answer = failures.firstOrNull { it.failure != ProbeFailure.NOT_FOUND } ?: failures.firstOrNull()
        return when (answer?.failure) {
            ProbeFailure.REFUSED_KEY -> "密钥被拒绝，请检查 API 密钥。"
            ProbeFailure.REJECTED -> "接口拒绝了试探请求（HTTP ${answer.status}），请检查模型 ID 或稍后再试。"
            else -> "没有识别出接口类型，请检查地址的版本路径（如 /v1）和模型 ID。"
        }
    }
}
