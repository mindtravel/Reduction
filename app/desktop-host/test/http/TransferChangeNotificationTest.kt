package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferChangeNotificationTest {
    @Test fun sourceRecordFailureStillRefreshesTheCardsAndLeavesSourceEmpty() {
        var recorded = false
        var refreshed = 0
        val result = PersonalExchange.Result(JSONObject(), false, emptyList(), listOf("card-1"))
        notifyTransferChanges(result, { _, _ -> recorded = true; error("store unavailable") }) { refreshed++ }
        assertTrue(recorded)
        assertEquals(1, refreshed)
    }

    @Test fun changedCardsAreMarkedAsDeviceKindWithoutAnInventedLabelAndStillRefresh() {
        var source: CardChangeSource? = null
        var refreshed = 0
        val result = PersonalExchange.Result(JSONObject(), false, emptyList(), listOf("card-1"))
        notifyTransferChanges(result, { _, value -> source = value }) { refreshed++ }
        assertEquals(CardChangeSource.DEVICE, source?.kind)
        assertNull(source?.label)
        assertEquals(1, refreshed)
    }
}
