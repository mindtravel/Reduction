package com.mindtravel.reduction.plugin.standard.cards.format

import org.jsoup.nodes.Element

/** The single authored attachment identity. Resource URLs and legacy media: names are not identities. */
object CardAssetReferences {
    const val ELEMENTS = "img,audio,video,source,a"
    const val SELECTOR = "img[data-asset],audio[data-asset],video[data-asset],source[data-asset],a[data-asset]"

    fun storeId(element: Element): String? = CardAssetIds.storeId(element.attr("data-asset"))

    /** Internal compatibility for APIs that still address originals as media:<storeId>. */
    fun mediaAddress(element: Element): String? = storeId(element)?.let { "media:$it" }
}
