package com.mindtravel.reduction.platform.android.ui.bridge

import com.mindtravel.reduction.runtime.api.events.NativeEvent

import android.webkit.WebView
import com.mindtravel.reduction.runtime.api.events.EventSink
import org.json.JSONObject

class JsEmitter(private val webView: WebView) : EventSink {

    override fun emit(event: NativeEvent) {
        val arguments = event.arguments.joinToString(",") { encode(it) }
        val script = "window.Native && window.Native.${event.wire}($arguments);"
        webView.post { webView.evaluateJavascript(script, null) }
    }

    private fun encode(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Number -> value.toString()
        else -> JSONObject.quote(value.toString())
    }
}
