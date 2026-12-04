package com.mindtravel.reduction.logging.diagnostics

/**
 * Incremental redaction with bounded lookahead. Credential values are consumed in a state (without
 * buffering them), so a newline-free output or an arbitrarily long secret cannot grow the line buffer.
 * Exact registered secrets are matched before syntax rules. No unredacted temporary file is created.
 */
internal class DiagnosticStreamRedactor(private val redactor: DiagnosticRedactor) {
    private val pending = StringBuilder()
    private var mode = Mode.PLAIN
    private var escaped = false
    private var quoteEscapeDepth = 0
    private var encodedSlashRun = 0
    private var waitingHeader = false
    private var previous: Char? = null
    private enum class Mode { PLAIN, LINE, TOKEN, SINGLE, DOUBLE, ENCODED, KEY, PRIVATE, SEPARATOR, VALUE }
    val bufferedCharacters: Int get() = pending.length

    fun append(chunk: String, emit: (String) -> Unit) {
        for (piece in chunk.chunked(4096)) {
            pending.append(piece)
            drain(false, emit)
        }
    }
    fun finish(emit: (String) -> Unit) = drain(true, emit)

    private fun drain(final: Boolean, emit: (String) -> Unit) {
        val out = StringBuilder()
        fun flush() { if (out.isNotEmpty()) { emit(out.toString()); out.setLength(0) } }
        fun remove(size: Int) { previous = pending[size - 1]; pending.delete(0, size) }
        val registered = redactor.registeredSecrets()
        val keep = maxOf(256, (registered.maxOfOrNull(String::length) ?: 0) + 1)
        while (pending.isNotEmpty()) {
            if (!final && pending.length < keep) break
            when (mode) {
                Mode.SEPARATOR -> {
                    val c = pending[0]
                    if (c.isWhitespace()) { out.append(c); remove(1) }
                    else if (c == ':' || c == '=') { out.append(c); remove(1); mode = Mode.VALUE }
                    else mode = Mode.PLAIN
                }
                Mode.VALUE -> {
                    if (pending[0].isWhitespace()) { out.append(pending[0]); remove(1) }
                    else if (waitingHeader) { out.append("[redacted]"); mode = Mode.LINE }
                    else {
                        val slashes = pending.takeWhile { it == '\\' }.length
                        if (slashes > 0 && pending.getOrNull(slashes) == '"') {
                            quoteEscapeDepth = slashes; encodedSlashRun = 0
                            out.append(pending.substring(0, slashes + 1)); remove(slashes + 1); mode = Mode.ENCODED
                        } else if (pending[0] in "'\"") {
                            val quote = pending[0]; out.append(quote); remove(1)
                            mode = if (quote == '\'') Mode.SINGLE else Mode.DOUBLE; escaped = false
                        } else mode = Mode.TOKEN
                        out.append("[redacted]")
                    }
                }
                Mode.LINE -> {
                    val c = pending[0]
                    if (c == '\r' || c == '\n') { mode = Mode.PLAIN; out.append(c) }
                    remove(1)
                }
                Mode.PRIVATE -> {
                    val match = privateEnd.find(pending)
                    if (match != null && match.range.first == 0) { remove(match.value.length); mode = Mode.PLAIN }
                    else {
                        if (pending[0] == '\r' || pending[0] == '\n') out.append(pending[0])
                        remove(1)
                    }
                }
                Mode.SINGLE, Mode.DOUBLE -> {
                    val c = pending[0]
                    val quote = if (mode == Mode.SINGLE) '\'' else '"'
                    if (c == quote && !escaped) { out.append(c); mode = Mode.PLAIN }
                    escaped = if (mode == Mode.DOUBLE && c == '\\') !escaped else false
                    remove(1)
                }
                Mode.ENCODED -> {
                    val c = pending[0]
                    if (c == '\\') encodedSlashRun++
                    else {
                        if (c == '"' && encodedSlashRun == quoteEscapeDepth) {
                            out.append("\\".repeat(quoteEscapeDepth)).append('"')
                            mode = Mode.PLAIN
                        }
                        encodedSlashRun = 0
                    }
                    remove(1)
                }
                Mode.TOKEN, Mode.KEY -> {
                    val c = pending[0]
                    val end = if (mode == Mode.KEY) !(c.isLetterOrDigit() || c == '_' || c == '-')
                        else c.isWhitespace() || c in ",;}\""
                    if (end) mode = Mode.PLAIN else remove(1)
                }
                Mode.PLAIN -> {
                    val secret = registered.firstOrNull { pending.startsWith(it) }
                    if (secret != null) { out.append("[redacted]"); remove(secret.length); continue }
                    val keyStart = privateBegin.find(pending)?.takeIf { it.range.first == 0 }
                    if (keyStart != null) { out.append("[redacted private key]"); remove(keyStart.value.length); mode = Mode.PRIVATE; continue }
                    val boundary = previous == null || !(previous!!.isLetterOrDigit() || previous == '_' || previous == '.' || previous == '-')
                    if (boundary) {
                        val h = header.find(pending)?.takeIf { it.range.first == 0 }
                        if (h != null) { out.append("[redacted header]"); remove(h.value.length); mode = Mode.LINE; continue }
                        val a = assignment.find(pending)?.takeIf { it.range.first == 0 }
                        if (a != null) {
                            out.append(a.value); remove(a.value.length)
                            waitingHeader = false; mode = Mode.VALUE; continue
                        }
                        val label = separatedLabel.find(pending)?.takeIf { it.range.first == 0 }
                        if (label != null) {
                            waitingHeader = label.value.lowercase().trim('\\', '"', '\'') in setOf("authorization", "proxy-authorization", "cookie", "set-cookie")
                            out.append(label.value); remove(label.value.length); mode = Mode.SEPARATOR; continue
                        }
                        val b = bearer.find(pending)?.takeIf { it.range.first == 0 }
                        if (b != null) { out.append(b.value); remove(b.value.length); waitingHeader = false; mode = Mode.VALUE; continue }
                        val k = key.find(pending)?.takeIf { it.range.first == 0 }
                        if (k != null) { out.append("[redacted key]"); remove(k.value.length); mode = Mode.KEY; continue }
                    }
                    out.append(pending[0]); remove(1)
                }
            }
            if (out.length >= 4096) flush()
        }
        flush()
    }

    companion object {
        private val privateBegin = Regex("^-----BEGIN [^-]{0,80}PRIVATE KEY-----")
        private val privateEnd = Regex("^-----END [^-]{0,80}PRIVATE KEY-----")
        private val header = Regex("(?i)^(?:authorization|proxy-authorization|cookie|set-cookie)[ \\t]*:")
        private val assignment = Regex("""(?i)^(?:\\*["'])?(?:[\w.-]{1,80}[_-])?(?:api[_-]?key|password|passwd|secret|access[_-]?token|refresh[_-]?token|authorization|cookie|private[_-]?key|clientSecret|accessToken|refreshToken|token)(?:\\*["'])?\s*[:=]\s*""")
        private val separatedLabel = Regex(assignment.pattern.substringBefore("""\s*[:=]""") + """(?=\s)""")
        private val bearer = Regex("(?i)^Bearer\\s+")
        private val key = Regex("^(?:sk-|gh[pousr]_|github_pat_|AKIA)(?=[A-Za-z0-9_-])")
    }
}
