package com.mindtravel.reduction.platform.android.ui.bridge

internal object PairingQrPayload {
    private val format = Regex("reduction:pair:v1:([0-9a-f]{32})")

    fun code(value: String?): String? =
        value?.let { format.matchEntire(it)?.groupValues?.get(1) }
}
