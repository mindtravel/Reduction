package com.mindtravel.reduction.platform.android.ui.bridge

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrPayloadTest {
    private val code = "0123456789abcdef".repeat(2)
    private val payload = "reduction:pair:v1:$code"

    @Test fun acceptsOnlyTheExactVersionedPayload() {
        assertEquals(code, PairingQrPayload.code(payload))
        for (invalid in listOf<String?>(
            null, "", code, "https://example.test/#$code", "reduction:pair:v2:$code",
            "reduction:pair:v1:${code.uppercase()}", "${payload}0", payload.dropLast(1),
            " $payload", "$payload\n", "$payload?name=computer", "$payload#$code"
        )) assertNull(PairingQrPayload.code(invalid))
    }

    @Test fun bundledDecoderReadsAComputerQrCodeWithoutNetwork() {
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 220, 220)
        val image = IntArray(matrix.width * matrix.height) { cell ->
            if (matrix[cell % matrix.width, cell / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width, matrix.height, image)))
        val decoded = QRCodeReader().decode(bitmap)
        assertEquals(code, PairingQrPayload.code(decoded.text))
    }
}
