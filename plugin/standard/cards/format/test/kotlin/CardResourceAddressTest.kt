package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CardResourceAddressTest {
    @Test fun allRuntimesUseTheSameResourceIdentityCases() {
        val cases = JSONObject(requireNotNull(javaClass.getResourceAsStream(
            "/com/mindtravel/reduction/plugin/standard/cards/format/resource-address-cases.json")).bufferedReader().use { it.readText() }).getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val row = cases.getJSONObject(index)
            val expected = if (row.isNull("attachmentId")) null else row.getString("attachmentId")
            assertEquals(row.getString("id"), expected, CardResourceAddress.attachmentId(row.getString("address")))
        }
    }
}
