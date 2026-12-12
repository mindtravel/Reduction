package com.mindtravel.reduction.runtime.api.cards

import java.io.File

/** Slices a rendered card PNG, or a zip of PNGs, into vertical pages for the card page tool. */
interface CardPageSlicer {
    fun pageCount(file: File): Int
    fun slice(file: File, page: Int, heightPx: Int): ByteArray?
}
