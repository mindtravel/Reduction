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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class PairingQrPayloadTest {
    private val code = "0123456789abcdef".repeat(2)
    private val library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
    private val relay = "https://ai.example.test/Reduction/account/api"
    private fun payload(value: JSONObject, version: Int = 3) = "reduction:pair:v$version:" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toString().toByteArray(StandardCharsets.UTF_8))

    @Test fun acceptsTheVersionThreeRelayPayload() {
        val qr = payload(JSONObject().put("version", 3).put("code", code)
            .put("library", library).put("relay", relay))
        val parsed = PairingQrPayload.parse(qr)
        assertEquals(code, parsed?.code)
        assertEquals(library, parsed?.library)
        assertEquals(relay, parsed?.relay)
        assertNull(parsed?.direct)
        assertEquals(PairingQrPayload.Result.Invalid, PairingQrPayload.parseResult("$qr?x"))
        assertNull(PairingQrPayload.parse(null))
    }

    @Test fun directRouteIsOptionalAndValidated() {
        val encoded = payload(JSONObject().put("version", 3).put("code", code)
            .put("library", library).put("relay", relay)
            .put("direct", JSONObject().put("host", "pc.example.test").put("port", 2222)
                .put("user", "owner").put("hostKey", "SHA256:" + "A".repeat(43) + "=")))
        val parsed = PairingQrPayload.parse(encoded)
        assertEquals("pc.example.test", parsed?.direct?.host)
        assertEquals(2222, parsed?.direct?.port)
        assertEquals("owner", parsed?.direct?.user)
        val unsafe = payload(JSONObject().put("version", 3).put("code", code)
            .put("library", library).put("relay", relay)
            .put("direct", JSONObject().put("host", "pc.example.test").put("port", 0)
                .put("user", "owner").put("hostKey", "SHA256:" + "A".repeat(43) + "=")))
        assertNull(PairingQrPayload.parse(unsafe))
    }

    @Test fun oldCodesAskForANewDesktopCode() {
        for (version in listOf(1, 2)) {
            val old = payload(JSONObject().put("version", version).put("code", code).put("transport", "cloud"), version)
            assertEquals(PairingQrPayload.Result.Outdated, PairingQrPayload.parseResult(old))
        }
        assertNull(PairingQrPayload.parse(payload(JSONObject().put("version", 2).put("code", code), 2)))
        assertEquals(PairingQrPayload.Result.Invalid,
            PairingQrPayload.parseResult(payload(JSONObject().put("version", 3).put("code", code)
                .put("library", library).put("relay", relay).put("extra", true))))
    }

    @Test fun bundledDecoderReadsAComputerQrCodeWithoutNetwork() {
        val encoded = payload(JSONObject().put("version", 3).put("code", code)
            .put("library", library).put("relay", relay))
        val matrix = QRCodeWriter().encode(encoded, BarcodeFormat.QR_CODE, 220, 220)
        val image = IntArray(matrix.width * matrix.height) { cell ->
            if (matrix[cell % matrix.width, cell / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width, matrix.height, image)))
        val decoded = QRCodeReader().decode(bitmap)
        assertEquals(code, PairingQrPayload.code(decoded.text))
        assertTrue(PairingQrPayload.parseResult(decoded.text) is PairingQrPayload.Result.Parsed)
    }
}
