package com.mindtravel.reduction.plugin.standard.cards.tools

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TableOperationIdTest {
    @Test fun persistedTableOperationIdsSurviveModuleMigrationAndFieldReordering() {
        val oldOrder = JSONObject().put("action", "table.cell.replace").put("old", "one").put("text", "two")
        val newOrder = JSONObject().put("text", "two").put("old", "one").put("action", "table.cell.replace")
        val expected = "2dbb5068a05c55d2d13b2dd8ffbf7a2998a7cdd125cbe571e4e467f783c53bd6"
        assertEquals(expected, CardTableProtocol.operationId("card-id", oldOrder))
        assertEquals(expected, CardTableProtocol.operationId("card-id", newOrder))
        assertNotEquals(expected, CardTableProtocol.operationId("card-id", newOrder.put("text", "three")))
    }
}
