package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import org.json.JSONObject
import java.time.Instant

/** One serialized turn. Never keep arguments, tool output or diagnostic messages here. */
internal class WorkerProgress {
    private var lastFailure:Pair<String,String>?=null
    private var attempts=0
    @Volatile private var latest:Step?=null

    private data class Step(val label:String,val phase:String,val reason:String?,val attempts:Int,
                            val at:String=Instant.now().toString())

    fun snapshot()=latest?.let {
        JSONObject().put("step",it.label).put("phase",it.phase).put("at",it.at)
            .put("reason",it.reason).put("attempts",it.attempts.takeIf { n->n>0 })
    }

    fun record(name:String,result:HarnessToolResult?=null) {
        val label=when(name) {
            "shell" -> "运行命令"
            "card" -> "处理卡片"
            "read_card" -> "读取卡片"
            "workspace_summary" -> "查看工作区"
            "web_search" -> "联网搜索"
            "job_output" -> "查看后台输出"
            "local_agent" -> "调用本机助手"
            "read_file" -> "读取文件"
            "write_file" -> "写入文件"
            "edit_file" -> "修改文件"
            else -> "调用工具"
        }
        if(result==null) {
            latest=Step(label,"started",null,0)
        } else if(result.succeeded) {
            lastFailure=null
            attempts=0
            latest=Step(label,"returned",null,0)
        } else {
            val reason=when(result.errorCode) {
                "invalid_arguments","invalid_params" -> "参数不符"
                "permission","permission_denied" -> "权限不足"
                "timeout" -> "等待超时"
                "not_found" -> "未找到目标"
                "input_unreadable" -> "上一步命令无法读取输入目录"
                else -> if(name=="shell") "上一步命令未成功" else "执行失败"
            }
            val failure=name to reason
            attempts=if(failure==lastFailure) attempts+1 else 1
            lastFailure=failure
            latest=Step(label,"failed",reason,attempts)
        }
    }
}
