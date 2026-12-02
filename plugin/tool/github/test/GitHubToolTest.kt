package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.plugin.standard.cards.testCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitHubToolTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun tool() = GitHubTool(testCards(temporaryFolder.newFolder()))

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
