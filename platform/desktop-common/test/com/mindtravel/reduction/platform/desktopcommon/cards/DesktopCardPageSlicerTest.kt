package com.mindtravel.reduction.platform.desktopcommon.cards

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopCardPageSlicerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test fun slicesATallPngIntoPagesAndRejectsOutOfRangePages() {
        val file = temporary.newFile("card.png")
        file.writeBytes(png(8, 3200) { y -> if (y < 1600) Color.RED else Color.BLUE })
        val slicer = DesktopCardPageSlicer()

        assertEquals(2, slicer.pageCount(file))
        val first = requireNotNull(slicer.slice(file, 1, 1600)).image()
        val second = requireNotNull(slicer.slice(file, 2, 1600)).image()
        assertEquals(1600, first.height)
        assertEquals(1600, second.height)
        assertTrue(first.colorAt(0, 0) == Color.RED.rgb)
        assertTrue(second.colorAt(0, 0) == Color.BLUE.rgb)
        assertNull(slicer.slice(file, 3, 1600))
    }

    @Test fun zipEntriesAreSlicedInSortedOrder() {
        val file = temporary.newFile("card.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("b.png"))
            zip.write(png(4, 3200) { y -> if (y < 1600) Color.BLUE else Color.GREEN })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("a.png"))
            zip.write(png(4, 3200) { y -> if (y < 1600) Color.RED else Color.YELLOW })
            zip.closeEntry()
        }
        val slicer = DesktopCardPageSlicer()

        assertEquals(4, slicer.pageCount(file))
        assertTrue(requireNotNull(slicer.slice(file, 1, 1600)).image().colorAt(0, 0) == Color.RED.rgb)
        assertTrue(requireNotNull(slicer.slice(file, 2, 1600)).image().colorAt(0, 0) == Color.YELLOW.rgb)
        assertTrue(requireNotNull(slicer.slice(file, 3, 1600)).image().colorAt(0, 0) == Color.BLUE.rgb)
        assertTrue(requireNotNull(slicer.slice(file, 4, 1600)).image().colorAt(0, 0) == Color.GREEN.rgb)
    }

    private fun png(width: Int, height: Int, color: (Int) -> Color): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) {
            val value = color(y).rgb
            for (x in 0 until width) image.setRGB(x, y, value)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun ByteArray.image(): BufferedImage = ImageIO.read(inputStream())

    private fun BufferedImage.colorAt(x: Int, y: Int): Int = getRGB(x, y)
}
