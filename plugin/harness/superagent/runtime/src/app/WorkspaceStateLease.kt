package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native equivalent of Runtime's exclusive state-directory lock. The OS releases
 * this lock on process exit; it must remain held until all writers and DBs close.
 */
class WorkspaceStateLease private constructor(val directory: File, private val channel: FileChannel,
                                             private val lock: FileLock) : AutoCloseable {
    private val closed = AtomicBoolean()
    fun requireHeld() { check(!closed.get() && lock.isValid) { "SuperAgent workspace state lock was released" } }
    override fun close() = synchronized(owners) {
        if (!closed.get()) {
            if (lock.isValid) lock.release()
            channel.close()
            closed.set(true)
            owners.remove(directory.path)
        }
        Unit
    }
    companion object {
        private val owners = mutableSetOf<String>()
        fun acquire(directory: File): WorkspaceStateLease = synchronized(owners) {
            val root = directory.canonicalFile
            // On POSIX, closing any descriptor for this file releases this
            // process's fcntl locks. Reject local reentry before opening one.
            check(root.path !in owners) { "The SuperAgent workspace is already running: " + root.path }
            Files.createDirectories(root.toPath())
            val channel = FileChannel.open(root.resolve("superagent.lock").toPath(),StandardOpenOption.CREATE,StandardOpenOption.WRITE)
            try {
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                check(lock != null) { "The SuperAgent workspace is already running: " + root.path }
                WorkspaceStateLease(root,channel,lock).also { owners.add(root.path) }
            } catch (failure: Throwable) {
                try { channel.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
                throw failure
            }
        }
    }
}
