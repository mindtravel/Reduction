package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import org.json.JSONObject
import org.jsoup.nodes.Element

/** Authoring adapters for the CARD privacy component. Storage and authorization remain in the host. */
internal object CardPrivacyComponents {
    fun isContainer(element: Element): Boolean = element.normalName() == "card-private" ||
        element.normalName() == "span" && element.hasAttr("data-card-privacy")

    fun setPrivate(source: String, element: Element, enabled: Boolean): String {
        require(CardComponentCapabilities.supports(element, "privacy")) { "此节点不是可设置隐私的 CARD 组件" }
        val span = bounds(element)
        val output = if (enabled) {
            if (isContainer(element)) return source
            source.replaceRange(span.start, span.end,
                "<card-private>" + source.substring(span.start, span.end) + "</card-private>")
        } else {
            require(isContainer(element)) { "解除隐私需要选中隐私容器本身的 ref" }
            source.replaceRange(span.start, span.end, source.substring(span.opening, span.closing))
        }
        CardPrivacy.validateHtml(output)
        return output
    }

    fun build(change: JSONObject, files: JSONObject): Element {
        val components = change.getJSONArray("components")
        require(components.length() > 0) { "隐私容器至少需要一个子组件" }
        return Element("card-private").also { wrapper ->
            for (index in 0 until components.length()) wrapper.appendChild(buildCardComponent(components.getJSONObject(index), files))
            CardPrivacy.validateHtml(wrapper.outerHtml())
        }
    }
}
