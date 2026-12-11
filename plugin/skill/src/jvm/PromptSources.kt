package com.mindtravel.reduction.plugin.skill

import com.mindtravel.reduction.runtime.permissions.readWorkflowFile

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.prompt.PromptCardSources
import com.mindtravel.reduction.runtime.api.prompt.PromptKind
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import java.io.File

/** Existing user files and editable cards are inputs to the same resource resolver. */
object PromptSources : PromptCardSources {
    // Installed config files and synced cards can both contain a verbatim copy of a previous default.
    // Every default that was ever shipped is listed, so a copy of any of them is replaced by the
    // current one; when a default changes, the text it replaces is added here.
    private val retiredDefaults = mapOf(
        "workflow/assistant" to setOf(
            "4b7d8eae7d52a9bb00c3ca81006b006890fa2276b648feb25e11835f22836b6f",
            "ac4274639b19f81e27b28f9ae17404480fc53d17a0812df8a27b6fde966e295e"),
        "workflow/chat" to setOf("e6318a8430b15dfcf1e35cd531b62fcbe09adee6933705a26941555a24f528fa"),
        "workflow/assistant-dialogue" to setOf(
            "3cc29098dfbc8171f0912b20a2dcc86df3a537519f8bfb3b42da37f98e75624a",
            "e05ce6bdfde9ed900d21ea3c9c3405b3d5a5b6d54e12b90024581c721db6a925",
            "1fb59c6ff94cb74f13054581144dcf72d825f278cbd722696be7fbf829f07905",
            "58c5f3ba7d2f0dbf28f7573bff4f68b34c6308916c0b22b72c4973ab16f70532"),
        "workflow/consult" to setOf("601ee1a2f164e46a173bc7eb877c618e00377c419571da7b2a0a3611f3dd5bb2"),
        "workflow/report" to setOf("55f8023f67c33f3f57d5f6c620ae57385145aa98b93db98e593412aec7205aef"),
        "workflow/question-wording" to setOf("ce43e3ed0c421055e4daec585392a91cdfb055c19728268f4326a605c9c6d1e7")
    )

    override fun isRetiredDefault(resource: PromptResource, text: String): Boolean {
        val digests = retiredDefaults[resource.id] ?: return false
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        return BlobHash.of(normalized.toByteArray(Charsets.UTF_8)).value in digests
    }

    @Volatile private var configured: Map<String,String> = emptyMap()
    @Volatile private var cardText: ((PromptResource)->String?)? = null

    fun configure(configDir: File) {
        val prompts = File(configDir,"workflow/prompts")
        reportUnconverted(prompts, listOf("secretary","super"), "assistant")
        reportUnconverted(prompts, listOf("worker-skills"), "staff-skills")
        val loaded = PromptPack.definitions.filter { it.configPath != null }.associate { resource ->
            val path = requireNotNull(resource.configPath)
            val source = readWorkflowFile(File(configDir, path), "工作流提示词文件大小无效：$path") { resource.source }
            require(resource.kind != PromptKind.WORKFLOW || source.isNotBlank()) { "工作流提示词不能为空：${resource.id}" }
            resource.id to if (isRetiredDefault(resource, source)) resource.source else source
        }
        configured = loaded
        cardText = null
        install()
    }

    /** A retired file without its converted counterpart is ignored; the bundled prompt is used. */
    private fun reportUnconverted(prompts: File, retired: List<String>, current: String) {
        val ignored = retired.map { "$it.txt" }.filter { File(prompts, it).isFile }
        if (ignored.isEmpty() || File(prompts, "$current.txt").isFile) return
        Logs.add("旧提示词 ${ignored.joinToString("、")} 未转换，已使用内置 $current.txt；原文件未修改")
    }

    override fun bindCards(reader: (PromptResource)->String?) {
        cardText = reader
        install()
    }

    fun clear() {
        configured = emptyMap()
        cardText = null
        PromptPack.useSourceResolver(null)
    }

    private fun install() {
        PromptPack.useSourceResolver { resource -> cardText?.invoke(resource) ?: configured[resource.id] }
    }
}
