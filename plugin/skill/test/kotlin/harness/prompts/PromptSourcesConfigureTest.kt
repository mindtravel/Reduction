package com.mindtravel.reduction.plugin.skill.harness.prompts

import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.skill.PromptSources
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PromptSourcesConfigureTest {
    @AfterTest fun clearSources() = PromptSources.clear()

    private fun repositoryRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private fun previousReleasePrompts(): File =
        File(repositoryRoot(), "dev/checks/integration/desktop-wsl/test/resources/" +
            "previous-release-config/1.0.159/workflow/prompts").also {
            assertTrue(it.isDirectory, "Missing committed previous-release prompts: $it")
        }

    @Test fun thePreviousReleasePromptsConfigureWithoutConversion() {
        val fixture = previousReleasePrompts()
        val config = File(repositoryRoot(), "plugin/skill/build/tmp/prompt-sources-fixture")
        config.deleteRecursively()
        val prompts = File(config, "workflow/prompts")
        assertNotNull(prompts.parentFile).mkdirs()
        assertTrue(fixture.copyRecursively(prompts))

        val fixtureAssistant = File(fixture, "assistant.txt").readText()

        PromptSources.configure(config)

        val assistant = PromptPack.definitions.single { it.id == "workflow/assistant" }
        assertTrue(PromptSources.isRetiredDefault(assistant, fixtureAssistant))
        assertEquals(assistant.body, PromptPack.resource("workflow/assistant").body)
        assertEquals(fixtureAssistant, File(prompts, "assistant.txt").readText())
        assertEquals(File(fixture, "staff-skills.txt").readText().trim(), PromptPack.resource("workflow/staff-skills").body)
        assertTrue(File(prompts, "super.txt").isFile)
        assertTrue(File(prompts, "assistant-legacy.txt").isFile)
    }

    @Test fun anUnconvertedOldPromptIsIgnoredAndTheBundledTextIsUsed() {
        PromptSources.clear()
        val bundled = PromptPack.resource("workflow/assistant").body
        val config = File(repositoryRoot(), "plugin/skill/build/tmp/prompt-sources-super-only")
        config.deleteRecursively()
        val prompts = File(config, "workflow/prompts")
        assertNotNull(prompts.parentFile).mkdirs()
        assertTrue(prompts.mkdirs())
        File(prompts, "super.txt").writeText("旧助手提示词")

        PromptSources.configure(config)

        assertEquals(bundled, PromptPack.resource("workflow/assistant").body)
        assertEquals("旧助手提示词", File(prompts, "super.txt").readText())
        assertFalse(File(prompts, "assistant.txt").exists())
    }

    @Test fun retiredAssistantAndSkillPromptsWithoutConvertedFilesDoNotThrow() {
        PromptSources.clear()
        val bundledAssistant = PromptPack.resource("workflow/assistant").body
        val bundledSkills = PromptPack.resource("workflow/staff-skills").body
        val config = File(repositoryRoot(), "plugin/skill/build/tmp/prompt-sources-retired-names")
        config.deleteRecursively()
        val prompts = File(config, "workflow/prompts")
        assertNotNull(prompts.parentFile).mkdirs()
        assertTrue(prompts.mkdirs())
        File(prompts, "secretary.txt").writeText("旧秘书提示词")
        File(prompts, "worker-skills.txt").writeText("旧技能提示词")

        PromptSources.configure(config)

        assertEquals(bundledAssistant, PromptPack.resource("workflow/assistant").body)
        assertEquals(bundledSkills, PromptPack.resource("workflow/staff-skills").body)
        assertFalse(File(prompts, "assistant.txt").exists())
        assertFalse(File(prompts, "staff-skills.txt").exists())
    }
}
