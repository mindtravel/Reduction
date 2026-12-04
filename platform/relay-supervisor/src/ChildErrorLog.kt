package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.io.installFrom
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The bounded stderr log for one child role. The child appends to [file] itself, so this
 * class only trims it when no child can be writing (before a launch and after an exit).
 *
 * When the file passes [maxBytes] the oldest bytes are dropped and the last [keepBytes]
 * are kept, starting at a whole line.
 */
class ChildErrorLog(
    val file: Path,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val keepBytes: Long = DEFAULT_KEEP_BYTES,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(keepBytes > 0 && keepBytes < maxBytes) {
            "keepBytes must be positive and smaller than maxBytes"
        }
    }

    /** Create the parent directory and trim a log left big by an earlier run. */
    fun prepare() {
        file.parent?.let { Files.createDirectories(it) }
        bound()
    }

    @Synchronized
    fun bound() {
        try {
            if (!Files.isRegularFile(file)) return
            if (Files.size(file) <= maxBytes) return
            val tail = readTail()
            val parent = file.toAbsolutePath().parent
            val temp = Files.createTempFile(parent, "${file.fileName}.", ".tmp")
            try {
                Files.write(temp, tail)
                file.toFile().installFrom(temp.toFile())
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: Exception) {
            // A process that still holds the append handle blocks the atomic replace.
            // Leave the log alone; the next launch or observed exit tries again.
        }
    }

    /** Bytes already in the log; captured at launch so a silent child reports no error. */
    fun size(): Long = try {
        if (Files.isRegularFile(file)) Files.size(file) else 0L
    } catch (_: Exception) {
        0L
    }

    /**
     * The last non-empty line the child appended after [sinceBytes], or null when it wrote
     * nothing. Scoping by the launch offset keeps a silent restart from reporting the
     * previous child's error as its own.
     */
    @Synchronized
    fun lastNonEmptyLine(sinceBytes: Long = 0): String? {
        if (!Files.isRegularFile(file)) return null
        return try {
            val length = Files.size(file)
            if (length <= sinceBytes) return null
            val start = maxOf(sinceBytes, (length - keepBytes).coerceAtLeast(0))
            RandomAccessFile(file.toFile(), "r").use { handle ->
                handle.seek(start)
                val bytes = ByteArray((length - start).toInt())
                handle.readFully(bytes)
                String(bytes, StandardCharsets.UTF_8)
                    .lineSequence()
                    .lastOrNull(String::isNotBlank)
                    ?.trim()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readTail(): ByteArray {
        RandomAccessFile(file.toFile(), "r").use { handle ->
            val length = handle.length()
            val start = (length - keepBytes).coerceAtLeast(0)
            handle.seek(start)
            val bytes = ByteArray((length - start).toInt())
            handle.readFully(bytes)
            if (start == 0L) return bytes
            val newline = bytes.indexOf('\n'.code.toByte())
            return if (newline >= 0 && newline + 1 < bytes.size) {
                bytes.copyOfRange(newline + 1, bytes.size)
            } else {
                bytes
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 256L * 1024
        const val DEFAULT_KEEP_BYTES = 64L * 1024
        const val LISTENER_FILE_NAME = "listener.err.log"
        const val TUNNEL_FILE_NAME = "transport.err.log"
    }
}
