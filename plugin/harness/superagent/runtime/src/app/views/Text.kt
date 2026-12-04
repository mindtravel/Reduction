/* Pinned app/views/text.ts: HTML-free views, not a new content sanitizer policy. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson

private const val SPACE = "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"
private val entities=mapOf("amp" to "&","lt" to "<","gt" to ">","quot" to "\"","#39" to "'","nbsp" to " ")
private val html=Regex("<!--[\\s\\S]*?-->|</?[a-zA-Z][^>]*>")
private val images=Regex("!\\[[^\\]]*\\]\\([^)]*\\)|\\[Image: [^\\]]*\\]")
private fun withoutHtml(text:String)=html.replace(Regex("&(amp|lt|gt|quot|#39|nbsp);").replace(html.replace(text,"")){entities.getValue(it.groupValues[1])},"")
private fun trim(text:String)=text.replace(Regex("^$SPACE+|$SPACE+$"),"")
fun plain(text:String,lines:Boolean=false):String {
    val cleaned=withoutHtml(text).replace(images,"[image]").replace(Regex("\\[([^\\]]+)\\]\\((?:[^)]*)\\)"),"$1")
        .replace(Regex("(?m)^#{1,6}$SPACE+"),"").replace(Regex("(?m)^$SPACE*[-*]$SPACE+"),if(lines)"• " else "")
        .replace(Regex("(\\*\\*|__|\\u0060)"),"")
    return trim(if(lines)cleaned.replace(Regex("[ \\t]+")," ").replace(Regex("\\n{3,}"),"\n\n") else cleaned.replace(Regex("$SPACE+")," "))
}
fun markdown(text:String)=trim(withoutHtml(text).replace(images,"[image]"))
private fun scalar(value:Any?)=value !is Map<*,*> && value !is List<*>
private fun inline(value:Any?):String=when(value) {
    null -> ""
    is Map<*,*> -> value.values.map(::inline).filter(String::isNotEmpty).joinToString(" · ")
    is List<*> -> value.map(::inline).filter(String::isNotEmpty).joinToString(", ")
    is Double -> if(value==value.toLong().toDouble())value.toLong().toString() else value.toString()
    else -> value.toString()
}
private fun jsonLines(value:Any?):List<String> = when {
    value is List<*> && !value.all(::scalar) -> value.map{"- "+inline(it)}
    value is Map<*,*> -> value.flatMap{(name,item)->
        if(scalar(item)||item is List<*>&&item.all(::scalar))listOf("$name: "+inline(item))
        else listOf("$name:")+jsonLines(item)
    }
    else -> listOf(inline(value))
}
fun readable(text:String):String {
    val match=Regex("^(?:([^\\n\\{\\[]{1,200}): )?(\\{[\\s\\S]*\\}|\\[[\\s\\S]*\\])$").matchEntire(trim(text))?:return text
    return try {(listOfNotNull(match.groups[1]?.value)+jsonLines(PolicyJson.parse(match.groupValues[2]))).joinToString("\n")}
    catch(_:Exception){text}
}
fun preview(text:String,length:Int=160)=plain(readable(text)).take(length)
fun attribute(value:Any?):String?=(value as? String)?.takeIf(String::isNotEmpty)
