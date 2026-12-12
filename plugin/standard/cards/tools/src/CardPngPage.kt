package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.model.ChatImage
import java.io.File
import java.util.Base64

/** Return one legible slice of the rendered artifact through the normal tool-image channel. */
fun cardPngPage(file: File, page: Int, slicer: CardPageSlicer): Pair<ChatImage,Int> {
    val height = 1600
    val count = slicer.pageCount(file)
    val bytes = requireNotNull(slicer.slice(file, page, height)) {
        "渲染结果共 $count 段，请指定有效 page"
    }
    return ChatImage("卡片渲染 · 第 ${page} 段", "image/png", Base64.getEncoder().encodeToString(bytes)) to count
}
