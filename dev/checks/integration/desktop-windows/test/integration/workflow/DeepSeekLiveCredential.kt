package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.nio.file.Files
import java.nio.file.Path

/** Read the authorized test credential inside the process that sends the HTTPS request. */
internal object DeepSeekLiveCredential {
    fun fromEnvironment(): String = resolve(
        System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"),
        System.getenv("DEEPSEEK_API_KEY")
    )

    fun resolve(authFile: String?, environmentKey: String?): String {
        if (authFile.isNullOrBlank()) {
            return requireNotNull(environmentKey?.takeIf(String::isNotBlank)) {
                "DeepSeek live acceptance requires REDUCTION_TEST_DEEPSEEK_AUTH_FILE or DEEPSEEK_API_KEY"
            }
        }
        try {
            val path = Path.of(authFile)
            require(path.isAbsolute && Files.isRegularFile(path))
            return Files.newBufferedReader(path).use { input ->
                JsonReader(input).use { reader ->
                    var credential: String? = null
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "deepseek") {
                            require(credential == null)
                            credential = readDeepSeek(reader)
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                    require(reader.peek() == JsonToken.END_DOCUMENT)
                    requireNotNull(credential)
                }
            }
        } catch (_: Exception) {
            // Parser exceptions may include credential-bearing input. Keep the failure independent of its contents.
            throw IllegalArgumentException("The explicitly supplied OpenCode auth file needs a readable deepseek entry with type=api and a nonempty key")
        }
    }

    private fun readDeepSeek(reader: JsonReader): String {
        var kind: String? = null
        var key: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> {
                    require(kind == null && reader.peek() == JsonToken.STRING)
                    kind = reader.nextString()
                }
                "key" -> {
                    require(key == null && reader.peek() == JsonToken.STRING)
                    key = reader.nextString()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        require(kind == "api")
        return requireNotNull(key?.takeIf(String::isNotBlank))
    }
}
