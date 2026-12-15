package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.*
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.*
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.*
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TaskProgressTest {
    @get:Rule val folder=TemporaryFolder()
    @Test fun actualWorkerToolBoundariesWithoutPayloadOrStaleState() {
        val inbox=SessionInbox(JdbcSqliteDatabase(folder.newFile("progress.db")))
        val control=Executors.newSingleThreadExecutor()
        val info=SessionInfo("worker-one","/isolated/workspace","Test",SessionRole.worker)
        val actor=ActorRef("fixture","user")
        val now=Instant.now().toString()
        val question=Trigger("q","fixture",listOf(ThreadRef("fixture","chat")),actor,true,now,"进度如何",emptyMap())
        val ticket=Ticket("one","Test","decision",Mandate("explicit","1",emptyMap(),actor,"test"),
            mutableListOf(),mutableListOf(Assignment("a","running",now)),mutableListOf(),mutableListOf(),now,now,Origin("t",listOf("t")))
        val stages=mutableListOf<JSONObject>()
        lateinit var sessions:NativeSessions
        var calls=0
        val host=object:NativeSessionsHost {
            override fun openModel(info:SessionInfo)=object:ModelSession {
                override val binding=ModelBinding("fixture","fixture","fixture")
                override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
                    if(calls<4) {
                        emit(ChatStreamEvent.ToolCallDelta(0,"tool-${++calls}","shell","{}"))
                        emit(ChatStreamEvent.Finished("tool_calls"))
                    } else {
                        emit(ChatStreamEvent.Content("done"))
                        emit(ChatStreamEvent.Finished("stop"))
                    }
                    emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value:ModelContinuation) {}
                override fun exportContinuation():ModelContinuation?=null
                override fun close() {}
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal)=object:HarnessTools {
                override fun declarations()=listOf(ToolSpec("shell","Test",emptyList()))
                override fun execute(call:ToolCall,executionId:String,requestId:String)=
                    HarnessToolResult("private payload",calls==4,when(calls){1,2->"invalid_arguments";3->"input_unreadable";else->null})
            }
            override fun systemPrompt(info:SessionInfo)="Test"
            override fun checkActive(info:SessionInfo) {}
            override fun recoverToolResult(info:SessionInfo,intent:SessionToolIntent):HarnessToolResult?=null
            override fun observe(info:SessionInfo,type:String,data:JSONObject) {
                if(type=="tool.started"||type=="tool.completed") {
                    val prompt=JSONObject(betaPrompt(question,listOf(ticket),progress=sessions::progress))
                    val step=prompt.getJSONArray("open_tickets").getJSONObject(0).getJSONObject("progress")
                    check(step.similar(sessions.progress(info.id)))
                    stages.add(step)
                }
            }
            override fun modelRequest(info:SessionInfo,input:ModelInput) {}
        }
        try {
            sessions=NativeSessions(inbox,host,control)
            sessions.use {
                it.ensure(info).get(5,TimeUnit.SECONDS)
                it.prompt(info.id,"test","test",DeliveryMode.Steer).get(5,TimeUnit.SECONDS)
                it.whenIdle(info.id).get(5,TimeUnit.SECONDS)
                assertEquals("task-progress.md TP04–06",listOf("started","failed","started","failed","started","failed","started","returned"),stages.map { s->s.getString("phase") })
                assertEquals("参数不符",stages[1].getString("reason"))
                assertEquals(2,stages[3].getInt("attempts"))
                assertEquals("上一步命令无法读取输入目录",stages[5].getString("reason"))
                assertEquals(1,stages[5].getInt("attempts"))
                assertFalse(stages.last().has("reason"))
                stages.forEach { s->Instant.parse(s.getString("at"));assertFalse(s.toString().contains("private")) }
                assertNull("TP07",it.progress(info.id))
            }
            NativeSessions(inbox,host,control).use {
                it.ensure(info).get(5,TimeUnit.SECONDS)
                assertNull("TP08",it.progress(info.id))
            }
        } finally { control.shutdownNow();inbox.close() }
    }
}
