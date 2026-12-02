package com.mindtravel.reduction.hardware.update

import com.mindtravel.reduction.core.ApiException
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.utils.BoundedSeekableByteChannelInputStream
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object BsPatch {

    private const val MAGIC = "BSDIFF40"
    private const val HEADER_SIZE = 32
    private const val MAX_NEW_SIZE = 120L * 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    fun apply(oldApk: File, patch: File, output: File) {
        if (!oldApk.isFile) throw ApiException("找不到当前安装包")
        RandomAccessFile(patch, "r").use { source ->
            if (source.length() < HEADER_SIZE) throw ApiException("补丁文件不完整")
            val header = ByteArray(HEADER_SIZE)
            source.readFully(header)
            if (String(header, 0, 8, Charsets.US_ASCII) != MAGIC) throw ApiException("补丁格式错误")
            val controlSize = readLong(header, 8)
            val diffSize = readLong(header, 16)
            val newSize = readLong(header, 24)
            val payloadSize = source.length() - HEADER_SIZE
            if (controlSize !in 1..payloadSize || diffSize !in 0..(payloadSize - controlSize) || newSize !in 1..MAX_NEW_SIZE) {
                throw ApiException("补丁头异常")
            }
            val diffStart = HEADER_SIZE + controlSize
            val extraStart = diffStart + diffSize

            // Each decoder has its own bounded cursor in the same open patch file.
            fun block(start: Long, length: Long): DataInputStream {
                val slice = BoundedSeekableByteChannelInputStream(start, length, source.channel)
                return DataInputStream(BZip2CompressorInputStream(BufferedInputStream(slice)))
            }

            val staging = File.createTempFile("reduction-update-", ".part", output.absoluteFile.parentFile)
            try {
                RandomAccessFile(oldApk, "r").use { old ->
                    block(HEADER_SIZE.toLong(), controlSize).use { control ->
                        block(diffStart, diffSize).use { diff ->
                            block(extraStart, source.length() - extraStart).use { extra ->
                                staging.outputStream().buffered(BUFFER_SIZE).use { out ->
                                    reconstruct(old, control, diff, extra, out, newSize)
                                }
                            }
                        }
                    }
                }
                Files.move(staging.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: EOFException) {
                throw ApiException("补丁数据不完整", failure)
            } finally {
                staging.delete()
            }
        }
    }

    private fun reconstruct(old: RandomAccessFile, control: DataInputStream, diff: DataInputStream,
                            extra: DataInputStream, out: OutputStream, newSize: Long) {
        val triple = ByteArray(24)
        val original = ByteArray(BUFFER_SIZE)
        val data = ByteArray(BUFFER_SIZE)
        val oldSize = old.length()
        var oldPos = 0L
        var remaining = newSize
        while (remaining > 0) {
            control.readFully(triple)
            val add = readLong(triple, 0)
            val copy = readLong(triple, 8)
            val seek = readLong(triple, 16)
            if (add !in 0..remaining || copy !in 0..(remaining - add) || add > oldSize - oldPos) {
                throw ApiException("补丁控制数据异常")
            }
            val afterAdd = oldPos + add
            if (seek < -afterAdd || seek > oldSize - afterAdd) throw ApiException("补丁跳转越界")

            old.seek(oldPos)
            var left = add
            while (left > 0) {
                val count = minOf(left, BUFFER_SIZE.toLong()).toInt()
                old.readFully(original, 0, count)
                diff.readFully(data, 0, count)
                for (i in 0 until count) data[i] = (original[i] + data[i]).toByte()
                out.write(data, 0, count)
                left -= count
            }
            left = copy
            while (left > 0) {
                val count = minOf(left, BUFFER_SIZE.toLong()).toInt()
                extra.readFully(data, 0, count)
                out.write(data, 0, count)
                left -= count
            }
            remaining -= add + copy
            oldPos = afterAdd + seek
        }
        // Reading through the end also checks the final bzip2 block CRC before publishing the APK.
        if (control.read() != -1 || diff.read() != -1 || extra.read() != -1) throw ApiException("补丁数据长度异常")
    }

    // BSDIFF40 integers use little-endian signed magnitude.
    private fun readLong(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0..6) {
            value = value or ((bytes[offset + i].toLong() and 0xffL) shl (8 * i))
        }
        value = value or ((bytes[offset + 7].toLong() and 0x7fL) shl 56)
        return if (bytes[offset + 7].toInt() and 0x80 != 0) -value else value
    }
}
