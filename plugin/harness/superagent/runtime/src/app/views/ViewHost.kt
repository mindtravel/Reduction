/* Port boundary for pinned SuperAgent app/views. MIT; see bundled upstream LICENSE. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.CoreRecord
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** UI declarations absent from the native Source I/O port; supplied by the installed Source adapter. */
data class SourcePolicyPresentation(
    val fields: List<NativeData>,
    val explicit: Any,
    val rows: ((NativeData) -> Any)? = null,
    val unnamedPerson: Localized? = null,
    val unnamedBot: Localized? = null,
    val syncLabel: Localized? = null
)
data class SourcePresentation(
    val policy: SourcePolicyPresentation? = null,
    val facts: ((NativeData?) -> NativeData)? = null
)
data class SetupState(val deployment: NativeData? = null, val problem: NativeData? = null, val feishuProblem: NativeData? = null)

interface ViewHost {
    val store: Store
    val sources: SourceRegistry
    fun links(channel: ChannelRef): ChannelLink
    fun sourcePresentation(id: String): SourcePresentation? = null
    fun now(): Instant = Instant.now()
}

/** Null omits an optional object member; JSONObject.NULL is an explicit wire null. */
internal fun obj(vararg fields: Pair<String, Any?>): JSONObject = JSONObject().apply {
    for ((name,value) in fields) if(value != null) put(name, wire(value))
}
internal fun wire(value: Any?): Any = when(value) {
    null, JSONObject.NULL -> JSONObject.NULL
    is CoreRecord -> value.toJson()
    is Localized -> obj("zh" to value.zh,"en" to value.en)
    is Health -> obj("state" to value.state,"detail" to value.detail,"at" to value.at,"code" to value.code,"values" to value.values)
    is PromptVariable -> obj("key" to value.key,"value" to value.value,"description" to value.description,"owner" to value.owner)
    is Map<*,*> -> JSONObject().apply { value.forEach { (key,item) -> put(key as String,wire(item)) } }
    is Iterable<*> -> JSONArray(value.map(::wire))
    is Array<*> -> JSONArray(value.map(::wire))
    else -> value
}
internal fun merge(target: JSONObject, extra: JSONObject): JSONObject = target.apply { extra.keys().forEach { put(it,extra.get(it)) } }
internal fun page(items: List<*>, offset: Int, limit: Int) = obj("items" to items.drop(offset).take(limit),"total" to items.size,
    "next_offset" to if(offset.toLong()+limit<items.size)offset+limit else JSONObject.NULL)
internal fun dayAgo(host: ViewHost) = instantTime(host.now().minusSeconds(86400))
