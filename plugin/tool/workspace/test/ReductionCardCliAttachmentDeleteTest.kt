package com.mindtravel.reduction.plugin.tool.workspace.cards

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ReductionCardCliAttachmentDeleteTest {
    @Test
    fun attachmentDeleteUsesTheSameCardOperationAsTheCardTool() {
        var request: JSONObject? = null
        val cli = ReductionCardCli { arguments, _ ->
            request = arguments
            ToolExecution("""{"status":"deleted"}""")
        }

        cli.execute(JSONObject().put("argv", JSONArray(listOf("card", "attachment", "delete", "卡片016", "abc123"))), null)

        val operation = requireNotNull(request).getJSONObject("do")
        assertEquals("卡片016", request!!.getString("card"))
        assertEquals("attachment.delete", operation.getString("action"))
        assertEquals("abc123", operation.getString("id"))
    }
}
