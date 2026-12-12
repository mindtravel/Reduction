package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.tableOperationId

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.model.ToolArguments
import com.mindtravel.reduction.runtime.api.model.ToolParam
import org.json.JSONArray
import org.json.JSONObject

object CardTableProtocol {
    val single = CardAction.TABLE_CELL.field
    val batch = CardAction.TABLE_BATCH.field
    val query = CardAction.TABLE_RECONCILE.field
    val describe=CardAction.TABLE_DESCRIBE.field
    val actions = listOf(single,batch,query,describe,CardAction.TABLE_MERGE.field,CardAction.TABLE_UNMERGE.field)
    private val text = JSONObject().put("type","string")
    private val reference = JSONObject().put("type","string").put("minLength",1)
    private val index = JSONObject().put("type","integer").put("minimum",1)
    private fun required(vararg keys: String) = JSONObject().put("required",JSONArray(keys.toList()))
    private val address = JSONArray().put(required("cellRef").put("not",JSONObject().put("anyOf",
        JSONArray().put(required("row")).put(required("column"))))).put(required("row","column").put("not",required("cellRef")))
    private val edit = JSONObject().put("cellRef",reference).put("row",index)
        .put("column",JSONObject().put("anyOf",JSONArray().put(index).put(text))).put("old",text).put("text",text)

    private fun objectSchema(fields: JSONObject,vararg keys: String) =
        required(*keys).put("type","object").put("additionalProperties",false).put("properties",fields)

    private fun branch(action: String): JSONObject {
        val fields = JSONObject().put("action",JSONObject().put("const",action))
        if (action == query) return objectSchema(fields.put("operationId",JSONObject().put("type","string")
            .put("pattern","^[0-9a-f]{64}$")),"action","operationId")
        fields.put("tableRef",reference).put("revision",JSONObject().put("type","string").put("pattern","^[0-9a-f]{64}$"))
        if(action !in listOf(single,batch)) {
            val point=objectSchema(JSONObject().put("row",index).put("column",index).put("cellRef",reference)).put("oneOf",address)
            fields.put("selection",objectSchema(JSONObject().put("start",point).put("end",point),"start","end"))
            if(action==CardAction.TABLE_MERGE.field) fields.put("text",text)
            return objectSchema(fields,"action","revision","tableRef","selection")
        }
        if (action == single) {
            edit.keys().forEach { fields.put(it,edit.get(it)) }
            return objectSchema(fields,"action","revision","tableRef","old","text").put("oneOf",address)
        }
        val item = objectSchema(edit,"old","text").put("oneOf",address)
        return objectSchema(fields.put("changes",JSONObject().put("type","array").put("items",item)
            .put("minItems",1).put("maxItems",128)),"action","revision","tableRef","changes")
    }

    fun project(param: ToolParam, allowed: List<String>): ToolParam {
        val choices = param.fields.find { it.name=="action" }?.choices.orEmpty().filter { it in allowed }
        val fields = param.fields.map { if (it.name=="action") it.copy(choices=choices) else it }
        val branches = choices.filter { it in actions }.map { branch(it).toString() }
        if (branches.isEmpty()) return param.copy(fields=fields,alternatives=emptyList())
        val explicitOnly = JSONArray().put(required("action").put("properties",JSONObject().put("action",
            JSONObject().put("enum",JSONArray(actions)))))
        for (key in listOf("tableRef","cellRef","changes","operationId","selection")) explicitOnly.put(required(key))
        val legacy = JSONObject().put("not",JSONObject().put("anyOf",explicitOnly))
        return param.copy(fields=fields,alternatives=listOf(legacy.toString()) + branches)
    }

    fun validate(op: JSONObject) {
        val action = op.getString("action")
        try {
            ToolArguments.validate(branch(action),op,"card.do")
        } catch (_: com.mindtravel.reduction.runtime.api.model.ModelFailure) {
            val hint = when (action) {
                query -> "需要失败提示或写入回执中的 operationId。"
                batch -> "需要 blocks 的 tableRef、revision 和 1 至 128 项 changes；每项用 cellRef 或 row+column，加上 old 和 text。"
                else -> "需要 blocks 的 tableRef、revision、old 和 text；cellRef 与 row+column 只选一种。"
            }
            throw ToolProblem("invalid_arguments","$action 参数不符。$hint")
        }
    }

    fun operationId(id: String, op: JSONObject): String = tableOperationId(id, op)
}
