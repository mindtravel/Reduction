package com.mindtravel.reduction.runtime.api.image

/** Encodes ARGB pixels without exposing a platform image type to plugins. */
interface RasterImageEncoder {
    fun png(width: Int, height: Int, pixels: IntArray): ByteArray
    fun jpeg(width: Int, height: Int, pixels: IntArray): ByteArray
}
