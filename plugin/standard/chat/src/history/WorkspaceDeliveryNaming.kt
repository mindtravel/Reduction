package com.mindtravel.reduction.plugin.standard.chat.history

import org.json.JSONObject

/**
 * Delivery identifiers written by the current workspace vocabulary, together with explicit
 * readers for the values persisted before the rename. Old rows stay readable; new writes use
 * only the current names.
 */
internal object WorkspaceDeliveryNaming {
    const val RESULT_PREFIX = "workspace-result-"
    const val LEGACY_RESULT_PREFIX = "chief-result-"
    const val RECEIPTS_KEY = "workspaceDeliveryReceipts"
    const val LEGACY_RECEIPTS_KEY = "chiefDeliveryReceipts"
    const val REPORT_HREF_PREFIX = "#workspace-report="
    const val LEGACY_REPORT_HREF_PREFIX = "#chief-report="

    fun resultLineId(deliveryId: String) = RESULT_PREFIX + deliveryId
    fun legacyResultLineId(deliveryId: String) = LEGACY_RESULT_PREFIX + deliveryId
    fun isResultLine(id: String) = id.startsWith(RESULT_PREFIX) || id.startsWith(LEGACY_RESULT_PREFIX)
    fun matches(deliveryId: String, lineId: String) = lineId == resultLineId(deliveryId) || lineId == legacyResultLineId(deliveryId)
    fun isReportHref(href: String) = href.startsWith(REPORT_HREF_PREFIX) || href.startsWith(LEGACY_REPORT_HREF_PREFIX)

    /** Reads both the current receipts key and the pre-rename key without dropping either set. */
    fun receipts(header: JSONObject): Set<String> {
        val values = linkedSetOf<String>()
        for (key in listOf(RECEIPTS_KEY, LEGACY_RECEIPTS_KEY)) {
            val rows = header.optJSONArray(key) ?: continue
            for (index in 0 until rows.length()) values += rows.getString(index)
        }
        return values
    }
}
