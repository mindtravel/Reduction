package com.mindtravel.reduction.platform.desktopcommon.cards

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import java.awt.Rectangle
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import javax.imageio.ImageIO

/** Desktop PNG slicing through ImageIO. The plugin keeps the 1600-pixel default page height. */
class DesktopCardPageSlicer : CardPageSlicer {
    override fun pageCount(file: File): Int {
        var count = 0
        eachPng(file) { input ->
            withReader(input) { reader -> count += pageCount(reader.getHeight(0), PAGE_HEIGHT) }
        }
        return count
    }

    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? {
        require(heightPx > 0) { "page height must be positive" }
        var count = 0
        var image: ByteArray? = null
        eachPng(file) { input ->
            withReader(input) { reader ->
                val height = reader.getHeight(0)
                val pages = pageCount(height, heightPx)
                if (page in (count + 1)..(count + pages)) {
                    val y = (page - count - 1) * heightPx
                    val param = reader.defaultReadParam
                    param.sourceRegion = Rectangle(0, y, reader.getWidth(0), minOf(heightPx, height - y))
                    val bytes = ByteArrayOutputStream()
                    ImageIO.write(reader.read(0, param), "png", bytes)
                    image = bytes.toByteArray()
                }
                count += pages
            }
        }
        return image
    }

    private fun eachPng(file: File, inspect: (InputStream) -> Unit) {
        if (file.extension == "zip") ZipFile(file).use { zip ->
            zip.entries().asSequence().filter { it.name.endsWith(".png") }.sortedBy { it.name }
                .forEach { zip.getInputStream(it).use(inspect) }
        } else file.inputStream().use(inspect)
    }

    private inline fun withReader(input: InputStream, inspect: (javax.imageio.ImageReader) -> Unit) {
        ImageIO.createImageInputStream(input).use { stream ->
            val reader = ImageIO.getImageReadersByFormatName("png").next()
            try {
                reader.input = stream
                inspect(reader)
            } finally {
                reader.dispose()
            }
        }
    }

    private fun pageCount(height: Int, heightPx: Int) = (height + heightPx - 1) / heightPx

    private companion object {
        const val PAGE_HEIGHT = 1600
    }
}
