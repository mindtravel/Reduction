package com.mindtravel.reduction.platform.android.ui.bridge

import android.content.pm.PackageManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mindtravel.reduction.platform.android.web.AppAssets
import org.json.JSONObject

/** The scanner is available only on Reduction's own top-level page. It never returns a scanned URI. */
internal object PairingScanWebMessages {
    private const val ORIGIN = AppAssets.ORIGIN
    private const val PAGE = AppAssets.INDEX_PAGE
    private val requestId = Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private data class Request(val id: String, val reply: JavaScriptReplyProxy)

    fun install(activity: ComponentActivity, web: WebView) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return

        var pending: Request? = null
        fun send(request: Request, result: String, parsed: PairingQrPayload.Value? = null) {
            if (web.url?.substringBefore('#')?.substringBefore('?') != PAGE) return
            val reply = JSONObject().put("id", request.id).put("result", result)
            parsed?.let { value ->
                reply.put("code", value.code).put("library", value.library).put("relay", value.relay)
                value.direct?.let { route ->
                    reply.put("direct", JSONObject().put("host", route.host)
                        .put("port", route.port).put("user", route.user).put("hostKey", route.hostKey))
                }
            }
            runCatching { request.reply.postMessage(reply.toString()) }
        }
        val scanner = activity.registerForActivityResult(ScanContract()) { result ->
            val request = pending ?: return@registerForActivityResult
            pending = null
            val raw = result.contents
            when (val parsed = PairingQrPayload.parseResult(raw)) {
                is PairingQrPayload.Result.Parsed -> send(request, "ok", parsed.value)
                PairingQrPayload.Result.Outdated -> send(request, "outdated")
                PairingQrPayload.Result.Invalid -> {
                    if (raw == null) send(request, "cancelled") else send(request, "invalid")
                }
            }
        }

        WebViewCompat.addWebMessageListener(web, "ReductionPairScanner", setOf(ORIGIN)) { view, message, origin, frame, reply ->
            if (!frame || origin.toString() != ORIGIN || view.url?.substringBefore('#')?.substringBefore('?') != PAGE) {
                return@addWebMessageListener
            }
            val id = message.data?.takeIf(requestId::matches) ?: return@addWebMessageListener
            val request = Request(id, reply)
            if (pending != null || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                send(request, "unavailable")
                return@addWebMessageListener
            }
            pending = request
            val options = ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setBeepEnabled(false)
                .setBarcodeImageEnabled(false)
                .setOrientationLocked(false)
                .setPrompt(activity.getString(com.mindtravel.reduction.R.string.scan_computer_pairing_prompt))
            if (runCatching { scanner.launch(options) }.isFailure) {
                pending = null
                send(request, "unavailable")
            }
        }
    }
}
