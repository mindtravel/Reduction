package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.api.image.RasterImageEncoder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class DesktopRasterImageEncoder : RasterImageEncoder {
    override fun png(width: Int, height: Int, pixels: IntArray): ByteArray = encode(width, height, pixels, "png")

    override fun jpeg(width: Int, height: Int, pixels: IntArray): ByteArray = encode(width, height, pixels, "jpeg")

    private fun encode(width: Int, height: Int, pixels: IntArray, format: String): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, width, height, pixels, 0, width)
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }
}
