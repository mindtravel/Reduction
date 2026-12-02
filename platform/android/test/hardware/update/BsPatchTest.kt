package com.mindtravel.reduction.platform.android.hardware.update

import com.mindtravel.reduction.platform.android.update.BsPatch
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class BsPatchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reconstructsAcrossBuffersAndBackwardSeeks() {
        val bytes = ByteArray(150_000) { (it * 17).toByte() }
        val diff = ByteArray(135_003) { (it - 9).toByte() }
        val extra = ByteArray(130_003) { (it / 3).toByte() }
        val old = temp.newFile().apply { writeBytes(bytes) }
        val expected = ByteArrayOutputStream().apply {
            for (i in 0 until 135_000) write(bytes[i + 5] + diff[i])
            write(extra, 0, 1)
            for (i in 0 until 3) write(bytes[i + 2] + diff[i + 135_000])
            write(extra, 1, extra.size - 1)
        }.toByteArray()
        val delta = temp.newFile().apply { writeBytes(patch(expected.size.toLong(),
            listOf(0, 0, 5, 135_000, 1, -135_003, 3, 130_002, 0), diff, extra)) }
        val output = temp.newFile().apply { writeText("previous output") }
        BsPatch.apply(old, delta, output)
        assertArrayEquals(expected, output.readBytes())
    }

    @Test fun invalidPatchesNeverPublishPartialOutputs() {
        val old = temp.newFile().apply { writeBytes(ByteArray(100_000)) }
        val delta = temp.newFile()
        val destination = temp.newFolder()
        val output = File(destination, "update.apk")
        val empty = byteArrayOf()
        val good = patch(100_000, listOf(100_000, 0, 0), ByteArray(100_000), empty)
        val wrongDiffLength = good.copyOf().apply { integer(Long.MAX_VALUE).copyInto(this, 16) }
        val wrongControlLength = good.copyOf().apply { integer(1).copyInto(this, 8) }
        val cases = listOf(
            wrongDiffLength, wrongControlLength, good.copyOf(good.size - 1),
            patch(100_000, listOf(70_000, 0, 0, 30_000, 0, 0), ByteArray(90_000), empty),
            patch(8, listOf(1, 0, 0, 0, 8, 0), byteArrayOf(0), ByteArray(8)),
            patch(2, listOf(1, 0, Long.MAX_VALUE, 1, 0, 0), ByteArray(2), empty),
            patch(1, listOf(0, 0, -1, 1, 0, 0), byteArrayOf(0), empty),
            patch(1, listOf(1, 0, 0), ByteArray(2), empty)
        )
        for (bytes in cases) {
            delta.writeBytes(bytes)
            assertThrows(Exception::class.java) { BsPatch.apply(old, delta, output) }
            assertFalse(output.exists())
            val previous = byteArrayOf(5, 4, 3)
            output.writeBytes(previous)
            assertThrows(Exception::class.java) { BsPatch.apply(old, delta, output) }
            assertArrayEquals(previous, output.readBytes())
            assertFalse(destination.listFiles()!!.any { it.extension == "part" })
            check(output.delete())
        }
    }

    private fun integer(value: Long) = ByteArray(8) { i -> (kotlin.math.abs(value) ushr (8 * i)).toByte() }
        .apply { if (value < 0) this[7] = (this[7].toInt() or 0x80).toByte() }

    private fun compressed(bytes: ByteArray) = ByteArrayOutputStream().apply {
        BZip2CompressorOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    private fun patch(size: Long, controls: List<Long>, diff: ByteArray, extra: ByteArray): ByteArray {
        val control = compressed(ByteArrayOutputStream().apply { controls.forEach { write(integer(it)) } }.toByteArray())
        val differences = compressed(diff)
        return "BSDIFF40".toByteArray(Charsets.US_ASCII) + integer(control.size.toLong()) +
            integer(differences.size.toLong()) + integer(size) + control + differences + compressed(extra)
    }
}
