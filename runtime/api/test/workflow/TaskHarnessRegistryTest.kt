package com.mindtravel.reduction.runtime.api.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class TaskHarnessRegistryTest {
    @Test fun settingsRoundTripProviderIdsAndRejectMalformedStoredSelections() {
        var stored: String? = null
        val settings = TaskHarnessSettings("default-provider", { stored }, { stored = it })
        assertEquals("default-provider", settings.load())
        settings.save("third-party")
        assertEquals("third-party", settings.load())
        stored = """{"kind":"legacy"}"""
        assertEquals("legacy", settings.load())
        stored = """{"kind":"legacy","unknown":true}"""
        assertThrows(IllegalArgumentException::class.java) { settings.load() }
        assertThrows(IllegalArgumentException::class.java) { settings.save("") }
    }

    @Test fun unlistedProviderCanBeSelectedWithoutOpeningOthers() {
        val events = mutableListOf<String>()
        fun provider(id: String) = TaskHarnessProvider(id, id) {
            events += "open $id"
            AutoCloseable { events += "close $id" }
        }
        val installed = listOf(provider("first"), provider("third-party"))
        val registry = TaskHarnessRegistry(installed)
        assertThrows(IllegalArgumentException::class.java) { TaskHarnessRegistry(installed + installed.first()) }
        assertThrows(IllegalArgumentException::class.java) { registry.provider("unknown") }
        TaskHarnessOwner<String, AutoCloseable>({ events += "refresh" }) { registry.provider(it).create() }.use { owner ->
            val first = owner.start { "third-party" }
            assertSame(first, owner.select("third-party"))
            owner.select("first")
        }
        assertEquals(listOf("open third-party", "refresh", "close third-party", "open first", "refresh", "close first"), events)
    }
}
