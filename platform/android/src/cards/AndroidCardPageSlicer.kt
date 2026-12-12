package com.mindtravel.reduction.platform.android.cards

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/** Android PNG slicing through BitmapFactory and Bitmap crops. */
class AndroidCardPageSlicer internal constructor(
    private val delegate: CardPageSlicer
) : CardPageSlicer {
    constructor() : this(StripCardPageSlicer(BitmapCardPageCodec))

    override fun pageCount(file: File): Int = delegate.pageCount(file)

    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = delegate.slice(file, page, heightPx)
}

internal interface CardPageCodec<T> {
    fun decode(input: InputStream): T?
    fun width(image: T): Int
    fun height(image: T): Int
    fun crop(image: T, y: Int, height: Int): T
    fun encode(image: T): ByteArray
    fun close(image: T)
}

internal class StripCardPageSlicer<T>(private val codec: CardPageCodec<T>) : CardPageSlicer {
    override fun pageCount(file: File): Int {
        var count = 0
        eachPng(file) { input ->
            val image = requireNotNull(codec.decode(input)) { "卡片分页图片无法解码" }
            try { count += pageCount(codec.height(image), PAGE_HEIGHT) } finally { codec.close(image) }
        }
        return count
    }

    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? {
        require(heightPx > 0) { "page height must be positive" }
        var count = 0
        var image: ByteArray? = null
        eachPng(file) { input ->
            val source = requireNotNull(codec.decode(input)) { "卡片分页图片无法解码" }
            try {
                val height = codec.height(source)
                val pages = pageCount(height, heightPx)
                if (page in (count + 1)..(count + pages)) {
                    val y = (page - count - 1) * heightPx
                    val part = codec.crop(source, y, minOf(heightPx, height - y))
                    try { image = codec.encode(part) } finally {
                        if (part !== source) codec.close(part)
                    }
                }
                count += pages
            } finally {
                codec.close(source)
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

    private fun pageCount(height: Int, heightPx: Int) = (height + heightPx - 1) / heightPx

    private companion object {
        const val PAGE_HEIGHT = 1600
    }
}

private object BitmapCardPageCodec : CardPageCodec<Bitmap> {
    override fun decode(input: InputStream): Bitmap? = BitmapFactory.decodeStream(input)

    override fun width(image: Bitmap): Int = image.width

    override fun height(image: Bitmap): Int = image.height

    override fun crop(image: Bitmap, y: Int, height: Int): Bitmap =
        Bitmap.createBitmap(image, 0, y, image.width, height)

    override fun encode(image: Bitmap): ByteArray =
        ByteArrayOutputStream().also { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()

    override fun close(image: Bitmap) = image.recycle()
}
