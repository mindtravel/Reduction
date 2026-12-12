package com.mindtravel.reduction.plugin.standard.cards.format

/** Only self-contained drawing primitives belong in an authored diagram. */
fun cardSvg(source: String): org.jsoup.nodes.Element {
    val doc = org.jsoup.Jsoup.parse(source, "", org.jsoup.parser.Parser.xmlParser())
    val root = doc.children().singleOrNull()
    require(root != null && root.tagName() == "svg") { "需要单个 SVG 根元素" }
    val tags = setOf("svg","g","path","rect","circle","ellipse","line","polyline","polygon","text","tspan","title","desc")
    val attrs = "xmlns viewBox width height x y dx dy cx cy r rx ry x1 x2 y1 y2 points d fill stroke stroke-width stroke-linecap stroke-linejoin fill-rule opacity font-family font-size font-weight text-anchor letter-spacing dominant-baseline transform role aria-label".split(" ").toSet()
    for (el in root.getAllElements()) {
        require(el.tagName() in tags && el.attributes().all { it.key in attrs && !it.value.contains("url(", true) }) { "SVG 仅支持静态图形、文字和绘图属性" }
        for (key in listOf("fill","stroke")) if (el.hasAttr(key)) {
            require(Regex("#[a-fA-F0-9]{3,8}|[a-zA-Z]+").matches(el.attr(key))) { "颜色请使用色名或十六进制" }
        }
    }
    return root
}
