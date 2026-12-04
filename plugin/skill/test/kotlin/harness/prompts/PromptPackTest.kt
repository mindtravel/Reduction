package com.mindtravel.reduction.plugin.skill.harness.prompts

import com.mindtravel.reduction.runtime.api.prompt.PromptKind
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.plugin.skill.PromptRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PromptPackTest {
    @Test fun reviewLoadsOnlyItsOwnSkillsInOrder() {
        val result = PromptPack.compose(PromptRole.REVIEWER, listOf("reduction-evidence"))
        assertEquals(listOf("shared", "roles/reviewer", "handoff/review", "team/delivery",
            "skill/reduction-evidence"), result.map { it.id })
        assertFalse(PromptPack.render(result).contains("description:"))
        assertTrue(result.all { it.sha256.matches(Regex("[a-f0-9]{64}")) })
    }

    @Test fun unrecognizedSkillsCannotSelectArbitraryFiles() {
        assertFailsWith<IllegalArgumentException> { PromptPack.skill("../somewhere") }
        assertFailsWith<IllegalArgumentException> { PromptPack.skill("alphaxiv-research") }
        assertEquals(listOf("skill/reduction-workspace"), PromptPack.compose(PromptRole.STAFF, listOf("reduction-workspace"))
            .filter { it.isSkill }.map { it.id })
    }

    @Test fun resourceKindControlsParsingAndSelectedTextStaysLiteral() {
        val text = "第一段\n---\n不能截掉第一段\n"
        val selected = PromptResource.text("assistant/supplement/v1",text).copy(description="仅用于显示的说明")
        assertFalse(selected.isSkill)
        assertEquals(text,selected.body)
        val edited = selected.withSource(text + "用户编辑")
        assertTrue(edited.reference != selected.reference)
        assertEquals(text + "用户编辑",edited.body)
        assertEquals(PromptKind.WORKFLOW,PromptPack.resource("workflow/plan").kind)
        assertTrue(PromptPack.resource("skill/alphaxiv-research").source.trimStart().startsWith("---"))
        assertFailsWith<IllegalArgumentException> { PromptPack.resource("workflow/absent") }
    }
}
