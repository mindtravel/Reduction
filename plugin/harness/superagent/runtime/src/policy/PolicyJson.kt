/* Kotlin port support for ECMAScript JSON serialization in pinned SuperAgent policy.ts.
 * MIT, Copyright (c) 2026 DeepSeek Harness Team; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.policy

import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.jsTrim
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** Preserves insertion order; JSON.stringify orders integer property keys before other keys. */
internal object PolicyJson {
    fun fromJson(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWithTo(linkedMapOf()) { fromJson(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { fromJson(value.get(it)) }
        is Map<*, *> -> value.entries.associateTo(linkedMapOf()) { (k,v) -> require(k is String); k to fromJson(v) }
        is List<*> -> value.map(::fromJson)
        else -> value
    }
    fun stringify(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> quote(value)
        is Boolean -> value.toString()
        is Number -> number(value.toDouble())
        is Map<*, *> -> {
            val keys = value.keys.map { require(it is String); it }
            val integers = keys.mapNotNull { k -> k.toLongOrNull()?.takeIf { it in 0..4294967294L && it.toString()==k }?.let { it to k } }
            val indexed = integers.map { it.second }.toSet()
            (integers.sortedBy { it.first }.map { it.second } + keys.filter { it !in indexed })
                .joinToString(",", "{", "}") { quote(it)+":"+stringify(value[it]) }
        }
        is Iterable<*> -> value.joinToString(",", "[", "]", transform=::stringify)
        is JSONObject, is JSONArray -> stringify(fromJson(value))
        else -> error("Unsupported policy JSON value: "+value.javaClass.name)
    }
    private fun number(value: Double): String {
        if (!value.isFinite()) return "null"
        if (value==0.0) return "0"
        val negative=value<0; val magnitude=kotlin.math.abs(value)
        val exact=BigDecimal(magnitude)
        val shortest=(1..17).asSequence().map { exact.round(MathContext(it,RoundingMode.HALF_EVEN)) }
            .first { it.toDouble()==magnitude }.stripTrailingZeros()
        val digits=shortest.unscaledValue().toString()
        val exponent=digits.length-shortest.scale()-1
        val body=if (exponent in -6..20) shortest.toPlainString() else
            digits.first()+(if(digits.length>1) "."+digits.drop(1) else "")+"e"+(if(exponent>=0) "+" else "")+exponent
        return (if(negative) "-" else "")+body
    }
    private fun quote(value: String): String = buildString {
        append('"')
        for(i in value.indices) {
            val c=value[i]
            when(c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    val lone=c.isHighSurrogate()&&(i+1==value.length||!value[i+1].isLowSurrogate()) ||
                        c.isLowSurrogate()&&(i==0||!value[i-1].isHighSurrogate())
                    if(c.code<32||lone)append("\\u").append(c.code.toString(16).padStart(4,'0')) else append(c)
                }
            }
        }
        append('"')
    }
    fun parse(raw: String): Any? = Reader(raw).parse()
    private class Reader(private val source: String) {
        private var at=0
        fun parse(): Any? { val value=value();space();require(at==source.length){"Trailing JSON content"};return value }
        private fun space(){while(at<source.length&&source[at] in " \t\r\n")at++}
        private fun take(c:Char){space();require(at<source.length&&source[at++]==c){"Invalid JSON at $at"}}
        private fun value():Any? {
            space();require(at<source.length){"Missing JSON value"}
            return when(source[at]) {
                '"'->string()
                '{'->{at++;val map=linkedMapOf<String,Any?>();space();if(at<source.length&&source[at]=='}'){at++;map}else{
                    while(true){space();val k=string();take(':');map[k]=value();space();if(at<source.length&&source[at]=='}'){at++;break};take(',')};map}}
                '['->{at++;val list=mutableListOf<Any?>();space();if(at<source.length&&source[at]==']'){at++;list}else{
                    while(true){list.add(value());space();if(at<source.length&&source[at]==']'){at++;break};take(',')};list}}
                't'->{literal("true");true};'f'->{literal("false");false};'n'->{literal("null");null}
                else->{val match=Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?").find(source,at)
                    require(match!=null&&match.range.first==at){"Invalid JSON number at $at"};at=match.range.last+1;match.value.toDouble()}
            }
        }
        private fun literal(value:String){require(source.startsWith(value,at)){"Invalid JSON literal"};at+=value.length}
        private fun string():String {
            require(at<source.length&&source[at++]=='"'){"JSON object keys must be strings"}
            return buildString {
                while(true){require(at<source.length){"Unclosed JSON string"};val c=source[at++]
                    if(c=='"')break
                    require(c.code>=32){"Control character in JSON string"}
                    if(c!='\\'){append(c);continue}
                    require(at<source.length);when(val escaped=source[at++]){
                        '"','\\','/'->append(escaped);'b'->append('\b');'f'->append('\u000c');'n'->append('\n');'r'->append('\r');'t'->append('\t')
                        'u'->{require(at+4<=source.length);val hex=source.substring(at,at+4);require(hex.all{it in "0123456789abcdefABCDEF"});append(hex.toInt(16).toChar());at+=4}
                        else->throw IllegalArgumentException("Invalid JSON escape")}
                }
            }
        }
    }
}

internal fun obj(value:Any?,label:String):Map<String,Any?> {
    val normalized=PolicyJson.fromJson(value)
    require(normalized is Map<*,*>){"$label must be an object"}
    @Suppress("UNCHECKED_CAST") return normalized as Map<String,Any?>
}
internal fun Map<String,Any?>.strict(vararg fields:String){require(keys.all{it in fields}){"Unknown fields: "+(keys-fields.toSet()).joinToString()}}
internal fun string(value:Any?,label:String,trim:Boolean=false,min:Int=0,max:Int=Int.MAX_VALUE):String {
    require(value is String){"$label must be a string"};val text=if(trim)jsTrim(value)else value
    require(text.length in min..max){"$label length must be $min..$max"};return text
}
internal fun boolean(value:Any?,label:String):Boolean {require(value is Boolean){"$label must be boolean"};return value}
internal fun integer(value:Any?,label:String,min:Int,max:Int):Int {
    require(value is Number&&value.toDouble().isFinite()&&value.toDouble()%1.0==0.0&&value.toDouble() in min.toDouble()..max.toDouble()){"$label must be an integer in $min..$max"}
    return value.toInt()
}
internal fun array(value:Any?,label:String):List<*> {require(value is List<*>){"$label must be an array"};return value}
internal fun Map<String,Any?>.default(key:String,value:Any?):Any? = if(containsKey(key))get(key)else value
