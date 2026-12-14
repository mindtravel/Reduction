package com.mindtravel.reduction.app.desktophost.host

import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * One data directory belongs to one running desktop. The lock is taken before the personal
 * library is snapshotted or opened and is held for the life of the process; the operating system
 * releases it on exit, including a crash.
 *
 * A [FileLock] belongs to the whole JVM, so a second holder in this JVM is refused exactly like a
 * second process: the second `tryLock` throws [OverlappingFileLockException], which is reported as
 * "already running" rather than leaking through.
 */
class DataDirectoryLock private constructor(
    val directory: File,
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {
    @Volatile private var released = false

    /** True while this holder still owns the directory. */
    fun isValid(): Boolean = lock.isValid

    override fun close() {
        if (released) return
        released = true
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        const val FILE_NAME = ".reduction-desktop.lock"

        /** The one message both the entry point and the launcher show. */
        fun inUseMessage(directory: File): String =
            "Reduction 已经在运行（数据目录：${directory.path}）。"

        /**
         * Takes [directory]'s exclusive lock, creating the directory and lock file if needed.
         * Refuses when another process or another desktop in this JVM already holds it.
         */
        fun acquire(directory: File): DataDirectoryLock {
            require(directory.isDirectory || directory.mkdirs()) { "无法打开个人数据目录：$directory" }
            val channel = FileChannel.open(File(directory, FILE_NAME).toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                runCatching { channel.close() }
                throw AlreadyRunning(directory)
            }
            return DataDirectoryLock(directory, channel, lock)
        }
    }
}

/** Raised when a data directory already has a running desktop. */
class AlreadyRunning(val directory: File) : IllegalStateException(DataDirectoryLock.inUseMessage(directory)) {
    companion object {
        /**
         * The process exit code the Windows launcher reads. It is ASCII and localized text never
         * decides startup: a second launch exits with this code and the launcher shows stderr.
         */
        const val EXIT_CODE = 2
    }
}
