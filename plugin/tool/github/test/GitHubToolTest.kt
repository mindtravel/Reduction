package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.runtime.loading.tool.MaintainedCard
import com.mindtravel.reduction.runtime.loading.tool.MaintainedCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubToolTest {
    // These tests stop at argument checks, before any card is opened.
    private val untouched = object : MaintainedCards {
        override fun open(name: String): MaintainedCard = error("no card should be opened")
        override fun requireShareable(name: String) = error("no card should be checked")
    }

    private fun tool() = GitHubTool(untouched)

    @Test
    fun specDeclaresTheGithubToolAndItsKinds() {
        val tool = tool()
        assertEquals("github", tool.spec.name)
        val kind = tool.spec.parameters.first { it.name == "kind" }
        assertEquals(
            listOf("issues", "pulls", "releases", "sync", "create_issue", "update_issue", "comment", "publish_card"),
            kind.choices
        )
    }

    @Test
    fun rejectsARepositoryThatIsNotOwnerSlashName() {
        assertThrows(IllegalArgumentException::class.java) {
            tool().execute("""{"kind":"issues","repo":"not-a-repo"}""")
        }
    }

    @Test
    fun rejectsATraversalRepositoryName() {
        assertThrows(IllegalArgumentException::class.java) {
            tool().execute("""{"kind":"issues","repo":"owner/.."}""")
        }
    }
}
