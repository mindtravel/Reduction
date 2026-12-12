package com.mindtravel.reduction.platform.android.cards

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidCardPageSlicerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test fun slicesATwoPagePngAndRejectsOutOfRangePages() {
        val file = temporary.newFile("card.png")
        file.writeBytes(png(8, 3200) { y -> if (y < 1600) RED else BLUE })
        val slicer = AndroidCardPageSlicer(StripCardPageSlicer(PngCodec))

        assertEquals(2, slicer.pageCount(file))
        val first = requireNotNull(slicer.slice(file, 1, 1600)).image()
        val second = requireNotNull(slicer.slice(file, 2, 1600)).image()
        assertEquals(1600, first.height)
        assertEquals(1600, second.height)
        assertTrue(first.colorAt(0, 0) == RED)
        assertTrue(second.colorAt(0, 0) == BLUE)
        assertNull(slicer.slice(file, 3, 1600))
    }

    @Test fun zipEntriesKeepTheSortedPageOrder() {
        val file = temporary.newFile("card.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("b.png"))
            zip.write(png(4, 1600) { BLUE })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("a.png"))
            zip.write(png(4, 1600) { RED })
            zip.closeEntry()
        }
        val slicer = AndroidCardPageSlicer(StripCardPageSlicer(PngCodec))

        assertEquals(2, slicer.pageCount(file))
        assertTrue(requireNotNull(slicer.slice(file, 1, 1600)).image().colorAt(0, 0) == RED)
        assertTrue(requireNotNull(slicer.slice(file, 2, 1600)).image().colorAt(0, 0) == BLUE)
    }

    private data class TestImage(val width: Int, val height: Int, val pixels: IntArray) {
        fun colorAt(x: Int, y: Int) = pixels[y * width + x]
    }

    private object PngCodec : CardPageCodec<TestImage> {
        override fun decode(input: InputStream): TestImage = readPng(input.readBytes())

        override fun width(image: TestImage): Int = image.width

        override fun height(image: TestImage): Int = image.height

        override fun crop(image: TestImage, y: Int, height: Int): TestImage {
            val pixels = IntArray(image.width * height)
            image.pixels.copyInto(pixels, 0, y * image.width, (y + height) * image.width)
            return TestImage(image.width, height, pixels)
        }

        override fun encode(image: TestImage): ByteArray = png(image)

        override fun close(image: TestImage) = Unit
    }

    private companion object {
        const val RED = 0xff0000
        const val BLUE = 0x0000ff

        fun png(width: Int, height: Int, color: (Int) -> Int): ByteArray =
            png(TestImage(width, height, IntArray(width * height) { index -> color(index / width) }))

        fun png(image: TestImage): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
            fun chunk(type: String, data: ByteArray) {
                out.write(intBytes(data.size))
                val name = type.toByteArray(Charsets.US_ASCII)
                out.write(name)
                out.write(data)
                val crc = CRC32().apply { update(name); update(data) }
                out.write(intBytes(crc.value.toInt()))
            }
            val header = ByteBuffer.allocate(13)
            header.putInt(image.width).putInt(image.height).put(8).put(2).put(0).put(0).put(0)
            chunk("IHDR", header.array())
            val raw = ByteArray(image.height * (1 + image.width * 3))
            var offset = 0
            for (y in 0 until image.height) {
                raw[offset++] = 0
                for (x in 0 until image.width) {
                    val pixel = image.pixels[y * image.width + x]
                    raw[offset++] = (pixel shr 16).toByte()
                    raw[offset++] = (pixel shr 8).toByte()
                    raw[offset++] = pixel.toByte()
                }
            }
            val deflater = Deflater()
            deflater.setInput(raw)
            deflater.finish()
            val compressed = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))
            deflater.end()
            chunk("IDAT", compressed.toByteArray())
            chunk("IEND", ByteArray(0))
            return out.toByteArray()
        }

        fun readPng(bytes: ByteArray): TestImage {
            require(bytes.size > 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)))
            var offset = 8
            var width = 0
            var height = 0
            val compressed = ByteArrayOutputStream()
            while (offset < bytes.size) {
                val length = intAt(bytes, offset)
                offset += 4
                val type = String(bytes, offset, 4, Charsets.US_ASCII)
                offset += 4
                val data = bytes.copyOfRange(offset, offset + length)
                offset += length + 4
                when (type) {
                    "IHDR" -> {
                        width = intAt(data, 0)
                        height = intAt(data, 4)
                    }
                    "IDAT" -> compressed.write(data)
                    "IEND" -> break
                }
            }
            val inflater = Inflater()
            inflater.setInput(compressed.toByteArray())
            val raw = ByteArray(height * (1 + width * 3))
            var total = 0
            while (!inflater.finished() && total < raw.size) {
                val read = inflater.inflate(raw, total, raw.size - total)
                if (read == 0) break
                total += read
            }
            inflater.end()
            require(total == raw.size)
            val pixels = IntArray(width * height)
            var source = 0
            for (y in 0 until height) {
                require(raw[source++].toInt() == 0)
                for (x in 0 until width) {
                    val r = raw[source++].toInt() and 0xff
                    val g = raw[source++].toInt() and 0xff
                    val b = raw[source++].toInt() and 0xff
                    pixels[y * width + x] = (r shl 16) or (g shl 8) or b
                }
            }
            return TestImage(width, height, pixels)
        }

        fun intAt(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
                ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)

        fun intBytes(value: Int) = byteArrayOf(
            (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte()
        )

        fun ByteArray.image(): TestImage = readPng(this)
    }
}
