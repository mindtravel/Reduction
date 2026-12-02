package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.settings.storage.SettingsEdit
import com.mindtravel.reduction.settings.storage.SettingsSaveReceipt

import com.mindtravel.reduction.personal.ModelSettingsException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SettingsSaveReceiptTest {
    @Test fun parserAndStorageErrorsCannotDiscloseInputsOrMasqueradeAsSavedSettings() {
        for (failure in listOf(
            IllegalArgumentException("api_key=private-input-secret"),
            ModelSettingsException("storage_failed", "private-input-secret in SQL"),
            IllegalStateException("private-input-secret"),
            SettingsEdit.WrongLibrary(),
            SettingsEdit.Conflict()
        )) {
            val raw=SettingsSaveReceipt.capture { throw failure }
            val receipt=JSONObject(raw)
            assertEquals(setOf("version","ok","code","message"),receipt.keySet())
            assertFalse(receipt.getBoolean("ok"))
            assertEquals(1,receipt.getInt("version"))
            assertFalse(raw.contains("private-input-secret"))
            assertFalse(receipt.has("settings"))
        }
    }
}
