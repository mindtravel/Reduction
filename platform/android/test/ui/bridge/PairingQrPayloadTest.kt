package com.mindtravel.reduction.platform.android.ui.bridge

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class PairingQrPayloadTest {
    private val code = "0123456789abcdef".repeat(2)
    private fun payload(value: JSONObject) = "reduction:pair:v2:" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toString().toByteArray(StandardCharsets.UTF_8))

    @Test fun acceptsOnlyTheCurrentCloudPayload() {
        val cloud = payload(JSONObject().put("version", 2).put("code", code).put("transport", "cloud"))
        assertEquals(PairingQrPayload.Value(code, "cloud"), PairingQrPayload.parse(cloud))
        for (invalid in listOf<String?>(
            null, "", code, "https://example.test/#$code", "reduction:pair:v1:$code",
            "reduction:pair:v1:${code.uppercase()}", "${cloud}0", cloud.dropLast(1),
            " $cloud", "$cloud\n", "$cloud?name=computer", "$cloud#$code"
        )) assertNull(PairingQrPayload.parse(invalid))
    }

    @Test fun tailscaleCarriesTheRoute() {
        val encoded = payload(JSONObject().put("version", 2).put("code", code).put("transport", "tailscale")
            .put("host", "pc.example.test").put("port", 2222).put("user", "owner")
            .put("hostKey", "SHA256:" + "A".repeat(43) + "="))
        val parsed = PairingQrPayload.parse(encoded)
        assertEquals(code, parsed?.code)
        assertEquals("tailscale", parsed?.transport)
        assertEquals("pc.example.test", parsed?.route?.host)
        assertEquals(2222, parsed?.route?.port)
        assertEquals("owner", parsed?.route?.user)
    }

    @Test fun unknownOrExtraFieldsAreRejected() {
        val base = JSONObject().put("version", 2).put("code", code).put("transport", "cloud")
        assertNull(PairingQrPayload.parse(payload(JSONObject(base.toString()).put("hostKey", "x"))))
        assertNull(PairingQrPayload.parse(payload(JSONObject(base.toString()).put("transport", "ssh"))))
        assertNull(PairingQrPayload.parse(payload(JSONObject(base.toString()).put("version", 1))))
    }

    @Test fun bundledDecoderReadsAComputerQrCodeWithoutNetwork() {
        val cloud = payload(JSONObject().put("version", 2).put("code", code).put("transport", "cloud"))
        val matrix = QRCodeWriter().encode(cloud, BarcodeFormat.QR_CODE, 220, 220)
        val image = IntArray(matrix.width * matrix.height) { cell ->
            if (matrix[cell % matrix.width, cell / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width, matrix.height, image)))
        val decoded = QRCodeReader().decode(bitmap)
        assertEquals(code, PairingQrPayload.code(decoded.text))
    }
}
