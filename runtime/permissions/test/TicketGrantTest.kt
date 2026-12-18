package com.mindtravel.reduction.runtime.permissions

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TicketGrantTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun grant(
        card: WorkspaceGrant = WorkspaceGrant(card = setOf("read", "edit", "deliver"), cardNames = setOf("研究/结果")),
        capabilities: Set<String> = setOf("read", "card")
    ) = TicketGrant(card, capabilities)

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

    @Test fun retiredPermissionFieldsAreIgnoredSoAnOldTicketStillOpens() {
        val json = grant().toJson()
            .put("folders", JSONArray().put(JSONObject().put("path", "/work/a").put("writable", true)))
            .put("network", true)
            .put("irreversible", "ticket")
        assertEquals(grant(), TicketGrant.fromJson(json))
    }

    @Test fun anUnknownWorkspaceFieldIsRefused() {
        val json = grant().toJson()
        json.getJSONObject("workspace").put("surprise", JSONArray())
        val failure = runCatching { TicketGrant.fromJson(json) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun aFreshTicketWritesAndReadsItsGroups() {
        val original = TicketGrant(
            workspace = WorkspaceGrant(card = setOf("read")),
            groups = setOf("card.read", "workspace.read")
        )
        val json = original.toJson()
        assertEquals(setOf("card.read", "workspace.read"),
            (0 until json.getJSONArray("groups").length()).map { json.getJSONArray("groups").getString(it) }.toSet())
        assertEquals(original, TicketGrant.fromJson(JSONObject(json.toString())))
        assertEquals(json.toString(), TicketGrant.fromJson(JSONObject(json.toString())).toJson().toString())
    }

    @Test fun anOldRowWithoutGroupsStillOpensWithNoGroups() {
        val json = grant().toJson().also { it.remove("groups") }
        val read = TicketGrant.fromJson(json)
        assertEquals(grant().capabilities, read.capabilities)
        assertEquals(emptySet<String>(), read.groups)
    }

    @Test fun aBlankGroupNameIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { TicketGrant(groups = setOf(" ")) }
        val json = grant().toJson().put("groups", JSONArray().put(""))
        assertThrows(IllegalArgumentException::class.java) { TicketGrant.fromJson(json) }
    }

    @Test fun groupsAreGrantedOnlyWhenListed() {
        val current = TicketGrant(groups = setOf("card.read"))
        assertTrue(current.permitsGroup("card.read"))
        assertFalse(current.permitsGroup("card.mutate"))
    }

    @Test fun theReadOnlyViewDropsAnyWriteGroup() {
        val write = TicketGrant(groups = setOf("card.mutate", "workspace.mutate"))
        assertFalse(write.readOnly().permitsGroup("card.mutate"))
        assertFalse(write.readOnly().permitsGroup("workspace.mutate"))
        assertEquals(TicketGrant.READ_ONLY_GROUPS, write.readOnly().groups)
    }

    @Test fun theMainSessionKeepsMcpGroupsForPerCallConfirmation() {
        val readOnly = TicketGrant(groups = setOf("mcp.cua.read", "mcp.cua.mutate", "plugin.mutate")).readOnly()
        assertTrue(readOnly.permitsGroup("mcp.cua.read"))
        assertTrue(readOnly.permitsGroup("mcp.cua.mutate"))
        assertFalse(readOnly.permitsGroup("plugin.mutate"))
    }

    @Test fun emptyGrantDeniesEverything() {
        val empty = TicketGrant()
        assertFalse(empty.permitsCapability("read"))
        assertFalse(empty.permitsCard("read", "研究/结果"))
    }

    @Test fun unlistedCapabilitiesAndCardsAreDenied() {
        val current = grant()
        assertTrue(current.permitsCapability("read"))
        assertFalse(current.permitsCapability("shell"))
        assertTrue(current.permitsCard("read", "研究/结果"))
        assertFalse(current.permitsCard("read", "别的/卡"))
        assertFalse(current.permitsCard("export", "研究/结果"))
    }

    @Test fun theReadOnlyViewCarriesOnlyTheMainGroupsAndNoWriteAuthority() {
        val readOnly = grant().readOnly()
        assertEquals(TicketGrant.READ_ONLY_GROUPS, readOnly.groups)
        assertTrue(readOnly.permitsGroup("card.read"))
        assertTrue(readOnly.permitsGroup("workspace.read"))
        assertFalse(readOnly.permitsGroup("card.mutate"))
        assertFalse(readOnly.permitsCapability("shell"))
        assertFalse(readOnly.permitsCard("edit", "研究/结果"))
        assertTrue(readOnly.permitsCard("read", "研究/结果"))
    }

    @Test fun theReadOnlyCompanionKeepsCardReadAccess() {
        val readOnly = TicketGrant.readOnly(WorkspaceGrant(card = setOf("read", "edit", "deliver")))
        assertTrue(readOnly.permitsCard("read", "任意"))
        assertFalse(readOnly.permitsCard("edit", "任意"))
    }

    @Test fun theReadOnlyViewIsTheMainGroupsNotTheInputGroups() {
        val explicit = grant(capabilities = setOf("orchestrator_route", "read_card", "shell"))
        val readOnly = explicit.readOnly()
        assertEquals(emptySet<String>(), readOnly.capabilities)
        // The main session's authority is the same read-only groups for every grant.
        assertEquals(TicketGrant.READ_ONLY_GROUPS, readOnly.groups)
        assertFalse(readOnly.permitsGroup("workspace.mutate"))
    }

    @Test fun aMigratedOldTicketKeepsTheOldGateExactly() {
        val workspace = WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"),
            cardNames = setOf("实验室/结果"), denyTools = setOf("subagent"))
        val current = TicketGrant.legacy(workspace)
        assertEquals(workspace, current.workspace)
        // No capability list existed before, so the old workspace/tool gate is the whole gate.
        assertTrue(current.permitsCapability("shell"))
        assertTrue(current.permitsCapability("anything_installed_later"))
        assertFalse(current.permitsCapability("subagent"))
    }

    @Test fun migratingFromAWorkspacesFileKeepsTheSameCardScope() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val file = File(root, "dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/workspaces.json")
        val old = WorkspaceGrant.declaration.readEntriesStrict(file).getValue("实验室")

        val migrated = TicketGrant.legacy(old)

        assertEquals(old, migrated.workspace)
        assertTrue(migrated.permitsCard("edit", "实验室/报销/硬盘报销核对"))
        assertFalse(migrated.permitsCard("read", "别的/卡"))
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
            TicketGrant.legacy(WorkspaceGrant(card = setOf("read")))
        }
        assertEquals(setOf(TicketGrant.LEGACY_ALL), migrated.capabilities)
        assertEquals(migrated, store.ensure("old-ticket") { grant() })
        assertEquals(migrated, store.read("old-ticket"))
    }

    @Test fun aRevokedGrantIsSeenOnTheNextReadAndAnUnchangedFileIsParsedOnce() {
        val file = File(temporary.root, "ticket-grants.json")
        val store = TicketGrantStore(file)
        val parses = java.util.concurrent.atomic.AtomicInteger()
        com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe.sink = { stage, _ ->
            if (stage == "grant.parse") parses.incrementAndGet()
        }
        try {
            val granted = store.ensure("ticket-a") { grant() }
            repeat(5) { assertEquals(granted, store.read("ticket-a")) }
            assertEquals(1, parses.get())

            val revoked = TicketGrant.readOnly()
            store.write("ticket-a", revoked)
            assertEquals(revoked, store.read("ticket-a"))

            // Another writer of the same file, such as a second process, changes it underneath.
            TicketGrantStore(file).write("ticket-a", granted)
            assertEquals(granted, store.read("ticket-a"))
        } finally {
            com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe.sink = null
        }
    }
}
