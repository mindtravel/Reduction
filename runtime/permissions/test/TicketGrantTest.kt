package com.mindtravel.reduction.runtime.permissions

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TicketGrantTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun grant(
        folders: List<TicketFolderGrant> = listOf(TicketFolderGrant("/work/a", writable = true)),
        card: WorkspaceGrant = WorkspaceGrant(card = setOf("read", "edit", "deliver"), cardNames = setOf("研究/结果")),
        capabilities: Set<String> = setOf("read", "card"),
        network: Boolean = false,
        irreversible: TicketConfirmation = TicketConfirmation.TICKET
    ) = TicketGrant(folders, card, capabilities, network, irreversible)

    @Test fun serializationRoundTripsExactly() {
        val original = grant()
        val restored = TicketGrant.fromJson(JSONObject(original.toJson().toString()))
        assertEquals(original, restored)
        assertEquals(original.toJson().toString(), restored.toJson().toString())
    }

    @Test fun anUnknownTopLevelFieldIsRefusedInsteadOfIgnored() {
        val json = grant().toJson().put("extra", true)
        val failure = runCatching { TicketGrant.fromJson(json) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun anUnknownFolderFieldIsRefused() {
        val json = grant().toJson()
        json.getJSONArray("folders").put(JSONObject().put("path", "/x").put("writable", true).put("mode", "rw"))
        val failure = runCatching { TicketGrant.fromJson(json) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun anUnknownWorkspaceFieldIsRefused() {
        val json = grant().toJson()
        json.getJSONObject("workspace").put("surprise", JSONArray())
        val failure = runCatching { TicketGrant.fromJson(json) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun emptyGrantDeniesEverything() {
        val empty = TicketGrant()
        assertFalse(empty.permitsFolder("/work/a"))
        assertFalse(empty.permitsFolder("/work/a", write = true))
        assertFalse(empty.permitsCapability("read"))
        assertFalse(empty.permitsCard("read", "研究/结果"))
        assertFalse(empty.permitsNetwork())
    }

    @Test fun anUnlistedFolderIsDeniedEvenBesideAWritableOne() {
        val current = grant()
        assertTrue(current.permitsFolder("/work/a/inside.txt", write = true))
        assertFalse(current.permitsFolder("/work/b"))
        assertFalse(current.permitsFolder("/work/ab"))
    }

    @Test fun aNestedFolderKeepsItsOwnWriteFlag() {
        val current = grant(folders = listOf(
            TicketFolderGrant("/work", writable = true),
            TicketFolderGrant("/work/readonly", writable = false)
        ))
        assertTrue(current.permitsFolder("/work/other", write = true))
        assertFalse(current.permitsFolder("/work/readonly", write = true))
        assertTrue(current.permitsFolder("/work/readonly", write = false))
    }

    @Test fun duplicateFoldersAreRefused() {
        val failure = runCatching {
            grant(folders = listOf(TicketFolderGrant("/work/a", true), TicketFolderGrant("/work/a/", false)))
        }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun unlistedCapabilitiesAndCardsAreDenied() {
        val current = grant()
        assertTrue(current.permitsCapability("read"))
        assertFalse(current.permitsCapability("shell"))
        assertTrue(current.permitsCard("read", "研究/结果"))
        assertFalse(current.permitsCard("read", "别的/卡"))
        assertFalse(current.permitsCard("export", "研究/结果"))
    }

    @Test fun theReadOnlyViewHasNoWriteAuthority() {
        val readOnly = grant().readOnly()
        assertFalse(readOnly.permitsFolder("/work/a", write = true))
        assertTrue(readOnly.permitsFolder("/work/a", write = false))
        assertTrue(readOnly.permitsCapability("read_card"))
        assertFalse(readOnly.permitsCapability("shell"))
        assertFalse(readOnly.permitsCapability("write_file"))
        assertFalse(readOnly.permitsCard("edit", "研究/结果"))
        assertTrue(readOnly.permitsCard("read", "研究/结果"))
        assertFalse(readOnly.permitsNetwork())
    }

    @Test fun theReadOnlyCompanionKeepsFolderReadAccess() {
        val readOnly = TicketGrant.readOnly(WorkspaceGrant(card = setOf("read", "edit", "deliver")),
            listOf(TicketFolderGrant("/work/a", writable = true)))
        assertTrue(readOnly.permitsFolder("/work/a", write = false))
        assertFalse(readOnly.permitsFolder("/work/a", write = true))
        assertTrue(readOnly.permitsCard("read", "任意"))
        assertFalse(readOnly.permitsCard("edit", "任意"))
    }

    @Test fun theReadOnlyViewIsDerivedFromTheGrantNotFromASeparateList() {
        val explicit = grant(capabilities = setOf("orchestrator_route", "read_card", "shell"))
        val readOnly = explicit.readOnly()
        assertTrue(readOnly.permitsCapability("orchestrator_route"))
        assertTrue(readOnly.permitsCapability("read_card"))
        assertFalse(readOnly.permitsCapability("shell"))
        // The main session's authority is now the same set for every grant, not the input list.
        assertEquals(TicketGrant.MAIN_SESSION_CAPABILITIES, readOnly.capabilities)
    }

    @Test fun theCapabilityAllowListUsesTheToolLayerWireNames() {
        val current = grant(capabilities = setOf(com.mindtravel.reduction.runtime.api.capability.CapabilityId.WEB_SEARCH.wire))
        assertTrue(current.permitsCapability(com.mindtravel.reduction.runtime.api.capability.CapabilityId.WEB_SEARCH))
        assertFalse(current.permitsCapability(com.mindtravel.reduction.runtime.api.capability.CapabilityId.WEB_SEARCH.wire + "_other"))
    }

    @Test fun aMigratedOldTicketKeepsTheOldGateExactly() {
        val workspace = WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"),
            cardNames = setOf("实验室/结果"), denyTools = setOf("subagent"))
        val current = TicketGrant.legacy(
            workspace,
            listOf(TicketFolderGrant("/work/a", writable = true), TicketFolderGrant("/work/b", writable = false))
        )
        assertEquals(workspace, current.workspace)
        assertTrue(current.permitsFolder("/work/a", write = true))
        assertFalse(current.permitsFolder("/work/b", write = true))
        // No capability list existed before, so the old workspace/tool gate is the whole gate.
        assertTrue(current.permitsCapability("shell"))
        assertTrue(current.permitsCapability("anything_installed_later"))
        assertFalse(current.permitsCapability("subagent"))
        assertTrue(current.permitsNetwork())
    }

    @Test fun aTicketCannotReachAnotherTicketsFolder() {
        val ticketA = grant(folders = listOf(TicketFolderGrant("/state/a", true)))
        val ticketB = grant(folders = listOf(TicketFolderGrant("/state/b", true)))
        assertTrue(ticketA.permitsFolder("/state/a/notes.md", write = true))
        assertFalse(ticketA.permitsFolder("/state/b/notes.md"))
        assertFalse(ticketB.permitsFolder("/state/a/notes.md"))
    }

    @Test fun migratingFromAWorkspacesFileKeepsTheSameCardScopeAndFolders() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val file = File(root, "dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/workspaces.json")
        val old = WorkspaceGrant.declaration.readEntriesStrict(file).getValue("实验室")

        val migrated = TicketGrant.legacy(old,
            listOf(TicketFolderGrant("/lab", writable = true), TicketFolderGrant("/lab/readonly", writable = false)))

        assertEquals(old, migrated.workspace)
        assertTrue(migrated.permitsCard("edit", "实验室/报销/硬盘报销核对"))
        assertFalse(migrated.permitsCard("read", "别的/卡"))
        assertTrue(migrated.permitsFolder("/lab/output", write = true))
        assertFalse(migrated.permitsFolder("/lab/readonly", write = true))
    }

    @Test fun theStoreWritesOnceAndReadsBackTheSameGrant() {
        val file = File(temporary.root, "ticket-grants.json")
        val store = TicketGrantStore(file)
        var derived = 0
        fun derive(): TicketGrant { derived++; return grant() }

        val first = store.ensure("ticket-a", ::derive)
        val second = store.ensure("ticket-a", ::derive)

        assertEquals(first, second)
        assertEquals(1, derived)
        assertEquals(first, store.read("ticket-a"))
        assertFalse(file.readText().contains("anything_installed_later"))
    }

    @Test fun theStoreRefusesAnUnknownFieldInsteadOfIgnoringTheRow() {
        val file = File(temporary.root, "ticket-grants.json")
        file.writeText(JSONObject().put("ticket-a", grant().toJson().put("extra", true)).toString())

        val failure = runCatching { TicketGrantStore(file).read("ticket-a") }

        assertTrue(failure.exceptionOrNull() != null)
    }

    @Test fun theStoreCanMigrateAnOldTicketOnceAndKeepsTheResult() {
        val file = File(temporary.root, "ticket-grants.json")
        val store = TicketGrantStore(file)
        val migrated = store.ensure("old-ticket") {
            TicketGrant.legacy(WorkspaceGrant(card = setOf("read")), listOf(TicketFolderGrant("/old", true)))
        }
        assertEquals(setOf(TicketGrant.LEGACY_ALL), migrated.capabilities)
        assertEquals(migrated, store.ensure("old-ticket") { grant() })
        assertEquals(migrated, store.read("old-ticket"))
    }
}
