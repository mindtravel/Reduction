package com.mindtravel.reduction.runtime.api.text

/** Fixed UTF-16 page offsets, adjusted forward together at a surrogate pair. */
class TextPages(private val text: String) {
    private fun boundary(page: Int): Int {
        val index = (page.toLong() * 4000).coerceAtMost(text.length.toLong()).toInt()
        return if (index in 1 until text.length && text[index].isLowSurrogate() && text[index-1].isHighSurrogate()) index+1 else index
    }
    val count: Int
        get() {
            val last = (text.length - 1).coerceAtLeast(0) / 4000
            return if (last > 0 && boundary(last) == text.length) last else last + 1
        }
    fun read(page: Int): String {
        require(page in 0 until count) { "页码超出范围" }
        return text.substring(boundary(page),boundary(page+1))
    }
}
