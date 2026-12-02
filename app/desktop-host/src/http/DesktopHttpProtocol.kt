package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

/** The native bridge contract transports strings, booleans and signed 32-bit integers. */
internal fun bridgeArguments(body: ByteArray): JSONArray =
    JsonReader(java.io.InputStreamReader(body.inputStream(), Charsets.UTF_8.newDecoder())).use { reader ->
        reader.beginArray()
        val args = JSONArray()
        while (reader.hasNext()) {
            when (reader.peek()) {
                JsonToken.STRING -> args.put(reader.nextString())
                JsonToken.BOOLEAN -> args.put(reader.nextBoolean())
                JsonToken.NUMBER -> args.put(reader.nextInt())
                else -> throw IllegalArgumentException("Invalid bridge argument")
            }
        }
        reader.endArray()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        args
    }

internal fun replyJson(exchange: HttpExchange, status: Int, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
}
