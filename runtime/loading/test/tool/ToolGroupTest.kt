package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ToolGroupTest {
    private class Named(
        name: String,
        provider: CapabilityProvider = CapabilityProvider.PLUGIN,
        risk: CapabilityRisk = CapabilityRisk.READ
    ) : ChatTool {
        override val spec = ToolSpec(name, "测试工具", "text", "输入")
        override val metadata = CapabilityMetadata(risk = risk, provider = provider)
        override fun execute(argumentsJson: String) = argumentsJson
    }

    @Test fun aGroupIdIsTheProviderAndTheReadOrWriteRisk() {
        assertEquals("card.read", ToolGroup.id(CapabilityProvider.CARD, CapabilityRisk.READ))
        assertEquals("card.mutate", ToolGroup.id(CapabilityProvider.CARD, CapabilityRisk.MUTATE))
        assertEquals("card.mutate", ToolGroup.id(CapabilityProvider.CARD, CapabilityRisk.IRREVERSIBLE))
    }

    @Test fun theSameProviderKeepsReadsAndWritesInDifferentGroups() {
        val read = ToolGroup.of(listOf(Named("search_cards", CapabilityProvider.CARD, CapabilityRisk.READ)))
        val write = ToolGroup.of(listOf(Named("card", CapabilityProvider.CARD, CapabilityRisk.MUTATE)))
        assertEquals("card.read", read.id)
        assertEquals("card.mutate", write.id)
        assert(read.id != write.id)
    }

    @Test fun membersComeFromTheToolsTheProviderHandsIn() {
        val group = ToolGroup.of(listOf(
            Named("search_cards", CapabilityProvider.CARD, CapabilityRisk.READ),
            Named("read_card", CapabilityProvider.CARD, CapabilityRisk.READ)
        ))
        assertEquals(setOf("search_cards", "read_card"), group.members)
        assertEquals(CapabilityProvider.CARD, group.provider)
        assertEquals(CapabilityRisk.READ, group.risk)
    }

    @Test fun oneGroupCannotMixProvidersOrRisks() {
        assertThrows(IllegalArgumentException::class.java) {
            ToolGroup.of(listOf(
                Named("a", CapabilityProvider.CARD, CapabilityRisk.READ),
                Named("b", CapabilityProvider.WORKSPACE, CapabilityRisk.READ)
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolGroup.of(listOf(
                Named("a", CapabilityProvider.CARD, CapabilityRisk.READ),
                Named("b", CapabilityProvider.CARD, CapabilityRisk.MUTATE)
            ))
        }
    }

    @Test fun harnessGroupsCarryTheRole() {
        val group = ToolGroup.of(listOf(Named("job_list", CapabilityProvider.HARNESS, CapabilityRisk.READ)), "worker")
        assertEquals("harness.worker.read", group.id)
        assertThrows(IllegalArgumentException::class.java) {
            ToolGroup.of(listOf(Named("job_list", CapabilityProvider.HARNESS, CapabilityRisk.READ)))
        }
    }

    @Test fun oneMcpServerIsOneGroupPerRisk() {
        val read = ToolGroup.of(listOf(Named("alphaxiv_discover", CapabilityProvider.MCP, CapabilityRisk.READ)), "alphaxiv")
        val write = ToolGroup.of(listOf(Named("alphaxiv_save", CapabilityProvider.MCP, CapabilityRisk.MUTATE)), "alphaxiv")
        val other = ToolGroup.of(listOf(Named("other_read", CapabilityProvider.MCP, CapabilityRisk.READ)), "other")
        assertEquals("mcp.alphaxiv.read", read.id)
        assertEquals("mcp.alphaxiv.mutate", write.id)
        assertEquals("mcp.other.read", other.id)
        assert(read.id != other.id)
        assertThrows(IllegalArgumentException::class.java) {
            ToolGroup.of(listOf(Named("alphaxiv_discover", CapabilityProvider.MCP, CapabilityRisk.READ)))
        }
    }

    @Test fun ordinaryProvidersRejectAScope() {
        assertThrows(IllegalArgumentException::class.java) {
            ToolGroup.of(listOf(Named("read", CapabilityProvider.WORKSPACE, CapabilityRisk.READ)), "extra")
        }
    }

    @Test fun theCatalogKeepsOneMembershipPerGroupId() {
        val catalog = ToolGroupCatalog()
        val plugin = ToolGroup.of(listOf(Named("web_search", CapabilityProvider.PLUGIN, CapabilityRisk.READ)))
        catalog.registerGroup(plugin)
        assertEquals(listOf(plugin), catalog.groups())
        assertEquals(plugin, catalog.group("plugin.read"))

        val conflicting = ToolGroup("plugin.read", CapabilityProvider.PLUGIN, CapabilityRisk.READ, setOf("other"))
        assertThrows(IllegalArgumentException::class.java) { catalog.registerGroup(conflicting) }
    }

    @Test fun anUnknownGroupIdIsAbsentFromTheCatalog() {
        assertNull(ToolGroupCatalog().group("mcp.none.read"))
    }
}
