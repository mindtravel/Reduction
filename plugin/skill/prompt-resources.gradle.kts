val sourceRoot = rootProject.layout.projectDirectory
val generatedPromptDirectory = layout.buildDirectory.dir("generated/promptPack")
val promptManifest = sourceRoot.file("plugin/skill/prompt-pack.json")
val promptPack = groovy.json.JsonSlurper().parse(promptManifest.asFile) as Map<*, *>
val sharedPromptSources = (promptPack["promptSources"] as Map<*, *>).values.map { sourceRoot.file(it as String) }
val workflowPromptSources = (promptPack["workflowPrompts"] as List<*>).map { it as Map<*, *> }

tasks.register<Exec>("generatePromptPack") {
    workingDir(sourceRoot.asFile)
    inputs.file(promptManifest)
    inputs.files(sharedPromptSources)
    inputs.files(workflowPromptSources.map { sourceRoot.file(it["source"] as String) })
    inputs.files(rootProject.fileTree("plugin/skill") { include("*/SKILL.md") })
    inputs.file(sourceRoot.file("dev/build/prompts/build-prompt-pack.mjs"))
    outputs.dir(generatedPromptDirectory)
    commandLine("node", "dev/build/prompts/build-prompt-pack.mjs", sourceRoot.asFile, generatedPromptDirectory.get().asFile)
}

tasks.register<Sync>("bundleWorkflowDefaults") {
    inputs.file(promptManifest)
    workflowPromptSources.forEach { entry ->
        from(sourceRoot.file(entry["source"] as String)) { into("workflow/prompts") }
    }
    from(sourceRoot.dir("plugin/skill/alphaxiv-research")) {
        include("SKILL.md")
        into("workflow/skills/alphaxiv-research")
    }
    into(layout.buildDirectory.dir("generated/workflowResources"))
}
