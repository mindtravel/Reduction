package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.*

import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase



import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptOverride
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelProvider
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsAuthority
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SuperAgentWorkspaceManagementTest {
    @get:Rule val folder=TemporaryFolder()
    private fun <T> await(stage:CompletionStage<T>)=stage.toCompletableFuture().get(8,TimeUnit.SECONDS)
    private fun success(value:JSONObject):JSONObject {assertFalse(value.toString(),value.has("error"));return value}
    private fun code(value:JSONObject)=value.getJSONObject("error").getString("code")
    private fun step(event:String,state:String,proof:JSONObject)=JSONObject().put("event",event).put("state",state).put("proof",proof)
    private fun evidence(name:String,vararg trace:JSONObject) {
        System.getProperty("superagentManagementEvidence")?.let{dir->File(dir).mkdirs();File(dir,"$name.json").writeText(JSONObject().put("trace",JSONArray(trace.toList())).toString(2))}
    }

    @Test fun snapshotReadsActualBlocksAndOnlyPublicInstalledCapabilities() {
        Fixture(folder.newFolder(),"read").use { h->
            val old=h.runtime.store.settings()
            h.runtime.store.saveSettings(old.copy(policy=old.policy.copy(sources=mapOf("historical" to SourcePolicy(allowed=listOf(AllowedSender("previous-user")))))))
            val value=success(h.call("read"))
            val settings=value.getJSONObject("settings")
            assertEquals(h.runtime.store.blockRevision("executor"),settings.getJSONObject("blocks").getJSONObject("executor").getLong("revision"))
            val sources=settings.getJSONArray("sources")
            assertEquals(1,sources.length());assertEquals("assistant",sources.getJSONObject(0).getString("id"))
            assertFalse(value.toString().contains("fixture-api-secret"));assertFalse(value.toString().contains("private.invalid"))
            assertEquals("fixture",value.getJSONObject("models").getJSONArray("groups").getJSONObject(0).getString("id"))
            assertEquals(16384,value.getJSONObject("models").getJSONArray("groups").getJSONObject(0).getJSONArray("models").getJSONObject(0).getInt("contextWindow"))
            assertEquals(0,value.getJSONObject("prompts").getJSONObject("status").getJSONArray("sessions").length())
            assertEquals(h.scope.bindingId,value.getString("workspaceBinding"))
            evidence("read",step("MA01","Read",JSONObject().put("readback",value).put("storedExecutorRevision",h.runtime.store.blockRevision("executor"))))
            val policy=settings.getJSONObject("blocks").getJSONObject("policy")
            val edited=JSONObject(policy.getJSONObject("value").toString())
            assertTrue("Policy is a complete block even when its historical Source is not installed",edited.getJSONObject("sources").has("historical"))
            edited.getJSONObject("sources").remove("historical")
            edited.getJSONObject("sources").put("assistant",JSONObject().put("allowed",JSONArray().put(JSONObject().put("id","person"))).put("admission",JSONObject()))
            success(h.call("settings_save",JSONObject().put("block","policy").put("revision",policy.getLong("revision")).put("value",edited)))
            assertFalse("The adapter must not silently merge removed Policy content back",h.runtime.store.settings().policy.sources.containsKey("historical"))
            assertEquals(listOf(AllowedSender("person")),h.runtime.store.settings().policy.sources.getValue("assistant").allowed)
        }
    }
    @Test fun panelSaveUsesRealSettingsBlocksAndDoesNotChangeOtherBlocks() {
        Fixture(folder.newFolder(),"settings").use { h->
            success(h.call("read"))
            val before=h.runtime.store.settings()
            val revision=h.runtime.store.blockRevision("executor")
            val executor=before.executor.copy(directory=File(h.root,"execution").path,prepare="prepare fixture",blockedCommands=listOf("git-push"))
            val saved=success(h.call("settings_save",JSONObject().put("block","executor").put("revision",revision).put("value",JSONObject(executor.toValue()))))
            assertEquals(executor,h.runtime.store.settings().executor);assertEquals(before.eval,h.runtime.store.settings().eval)
            assertEquals(revision+1,saved.getJSONObject("block").getLong("revision"))
            assertEquals("git-push",File(h.root,"blocked-commands.txt").readText())
            assertEquals("panel",h.runtime.store.settingsHistory().first().source)
            val storedExecutor = h.runtime.store.settings().toJson().getJSONObject("executor")
            evidence("settings",step("MA03","Saved",JSONObject().put("stored",storedExecutor).put("readback",saved).put("origin",h.runtime.store.settingsHistory().first().source)))
            val repeated=success(h.call("settings_save",JSONObject().put("block","executor").put("revision",revision+1).put("value",JSONObject(executor.toValue()))))
            assertEquals(revision+1,h.runtime.store.blockRevision("executor"))
            evidence("unchanged",step("MA10","Unchanged",JSONObject().put("before",revision+1).put("after",repeated.getJSONObject("block").getLong("revision"))))
            val paused=success(h.call("pause",JSONObject().put("paused",false)))
            assertFalse(h.runtime.store.settings().paused);assertFalse(paused.getBoolean("paused"))
            assertEquals("panel",h.runtime.store.settingsHistory().first().source)
        }
    }
    @Test fun staleBlockAndPromptVersionsDoNotOverwriteCurrentData() {
        Fixture(folder.newFolder(),"conflict").use { h->
            success(h.call("read"))
            val old=h.runtime.store.blockRevision("eval")
            success(h.call("settings_save",JSONObject().put("block","eval").put("revision",old).put("value",JSONObject(h.runtime.store.settings().eval.copy(timeoutSeconds=121).toValue()))))
            val conflict=h.call("settings_save",JSONObject().put("block","eval").put("revision",old).put("value",JSONObject(h.runtime.store.settings().eval.copy(timeoutSeconds=122).toValue())))
            assertEquals("conflict",code(conflict));assertEquals(121,h.runtime.store.settings().eval.timeoutSeconds)
            assertEquals(121,conflict.getJSONObject("block").getJSONObject("value").getInt("timeoutSeconds"))
            val config=h.services.prompts.current().config.copy(communication="First saved version")
            success(h.call("prompts_save",JSONObject().put("baseRevision",0).put("config",config.toJson())))
            val promptConflict=h.call("prompts_save",JSONObject().put("baseRevision",0).put("config",config.copy(communication="Stale edit").toJson()))
            assertEquals("conflict",code(promptConflict));assertEquals(config,h.services.prompts.current().config)
            evidence("conflict",step("MA05","Refused",JSONObject().put("error",code(conflict)).put("storedTimeout",h.runtime.store.settings().eval.timeoutSeconds).put("promptError",code(promptConflict)).put("storedCommunication",h.services.prompts.current().config.communication)))
        }
    }
    @Test fun previewDoesNotWriteAndOnlyTheNextNativeRequestAdoptsTheSavedPrompt() {
        Fixture(folder.newFolder(),"prompts").use { h->
            h.request("before")
            success(h.call("read"))
            val before=h.promptRows();val config=h.services.prompts.current().config.copy(communication="Management next request marker")
            val preview=success(h.call("prompts_preview",JSONObject().put("config",config.toJson())))
            assertTrue(preview.getJSONObject("preview").getString("orchestrator").contains(config.communication))
            assertEquals(before,h.promptRows())
            evidence("preview",step("MA02","Previewed",JSONObject().put("unchanged",before==h.promptRows()).put("orchestrator",preview.getJSONObject("preview").getString("orchestrator"))))
            val saved=success(h.call("prompts_save",JSONObject().put("baseRevision",0).put("config",config.toJson())))
            assertEquals("next-request",saved.getString("effect"));assertEquals("injected",saved.getString("context_delivery"))
            assertEquals(1,h.inputs.size);assertEquals(0L,h.services.promptVersion(h.runtime.masterId).revision)
            val first=step("MA03","Saved",JSONObject().put("revision",h.services.prompts.current().revision).put("boundRevision",h.services.promptVersion(h.runtime.masterId).revision).put("requests",h.inputs.size))
            h.request("after");assertEquals(2,h.inputs.size)
            assertTrue(h.inputs.last().messages.first().content!!.contains(config.communication))
            val view=success(h.call("prompts_read")).getJSONObject("prompts")
            assertEquals(1L,view.getJSONObject("status").getJSONArray("sessions").getJSONObject(0).getLong("revision"))
            val historic=success(h.call("prompts_read",JSONObject().put("revision",0))).getJSONObject("prompts")
            assertEquals(1L,historic.getJSONObject("current").getLong("revision"));assertEquals(0L,historic.getJSONObject("selected").getLong("revision"))
            evidence("prompt-bind",first,step("MA09","Bound",JSONObject().put("boundRevision",h.services.promptVersion(h.runtime.masterId).revision).put("systemPrompt",h.inputs.last().messages.first().content).put("requests",h.inputs.size)))
        }
    }
    @Test fun forgedScopeOriginAndUnavailableSourcesNeverWrite() {
        Fixture(folder.newFolder()).use { h->
            val before=h.runtime.store.settings().encode()
            val cases=listOf(
                h.requestJson("read").put("workspaceBinding","stale"),
                h.requestJson("read").put("origin","panel"),
                h.requestJson("settings_save").put("block","source:github").put("revision",0).put("value",JSONObject().put("enabled",true).put("config",JSONObject())),
                h.requestJson("settings_save").put("block","eval").put("revision",1.5).put("value",JSONObject()),
                h.requestJson("pause").put("paused","false"),
                h.requestJson("unknown"))
            val errors=cases.map{await(h.api.execute(it,CancelSignal(),h.authority))}
            assertTrue(errors.all{it.has("error")});assertEquals(before,h.runtime.store.settings().encode())
            assertTrue(errors.none{it.has("settings")||it.has("models")})
            evidence("invalid",step("MA04","Refused",JSONObject().put("cases",errors.size).put("allRefused",errors.all{it.has("error")}).put("unchanged",before==h.runtime.store.settings().encode())))
        }
    }
    @Test fun asynchronousModelChecksReleaseAuthorityAndRejectRevokedWrites() {
        Fixture(folder.newFolder()).use { h->
            h.modelGate=CompletableFuture();val old=h.runtime.store.blockRevision("eval")
            val pending=h.api.execute(h.requestJson("settings_save").put("block","eval").put("revision",old)
                .put("value",JSONObject(h.runtime.store.settings().eval.copy(model=RoleModel("fixture","model-two")).toValue())),CancelSignal(),h.authority)
            assertTrue(h.modelEntered.await(5,TimeUnit.SECONDS))
            val revoke=CompletableFuture.runAsync{h.authorityLock.withLock{h.authorized=false}}
            revoke.get(3,TimeUnit.SECONDS);assertFalse(pending.toCompletableFuture().isDone)
            h.modelGate!!.complete(Unit)
            val refused=await(pending);assertEquals("forbidden",code(refused));assertEquals(old,h.runtime.store.blockRevision("eval"))
            evidence("async-save-revoked",step("MA06","Refused",JSONObject().put("error",code(refused)).put("before",old).put("after",h.runtime.store.blockRevision("eval")).put("lockReleasedDuringIo",revoke.isDone)))
        }
    }
    @Test fun asynchronousCatalogDoesNotReturnDataAfterRevocation() {
        Fixture(folder.newFolder()).use { h->
            h.catalogGate=CompletableFuture()
            val pending=h.api.execute(h.requestJson("read"),CancelSignal(),h.authority)
            assertTrue(h.catalogEntered.await(5,TimeUnit.SECONDS));h.authorityLock.withLock{h.authorized=false}
            h.catalogGate!!.complete(h.catalog())
            val refused=await(pending);assertEquals("forbidden",code(refused));assertFalse(refused.has("settings"));assertFalse(refused.has("models"))
            evidence("async-read-revoked",step("MA06","Refused",JSONObject().put("error",code(refused)).put("dataAbsent",!refused.has("settings")&&!refused.has("models"))))
        }
    }
    @Test fun pendingNoticesAndPostCommitFailuresRemainHonest() {
        Fixture(folder.newFolder(),"effects").use { h->
            success(h.call("read"))
            h.noticeRefused=true
            val config=h.services.prompts.current().config.copy(communication="Pending notice")
            val pending=success(h.call("prompts_save",JSONObject().put("baseRevision",0).put("config",config.toJson())))
            assertEquals("pending",pending.getString("context_delivery"));assertTrue(h.runtime.effects.pending(EffectKind.notice,"prompts"))
            evidence("pending",step("MA07","Pending",JSONObject().put("revision",h.services.prompts.current().revision).put("noticePending",h.runtime.effects.pending(EffectKind.notice,"prompts")).put("receipt",pending)))
            h.noticeRefused=false;h.configured=false
            val restart=success(h.call("settings_save",JSONObject().put("block","eval").put("revision",h.runtime.store.blockRevision("eval")).put("value",JSONObject(h.runtime.store.settings().eval.copy(timeoutSeconds=123).toValue()))))
            assertTrue(restart.getBoolean("restarting"));assertEquals(1,h.restarts.get())
            evidence("restart",step("MA07","Pending",JSONObject().put("restarting",restart.getBoolean("restarting")).put("restartRequests",h.restarts.get()).put("storedTimeout",h.runtime.store.settings().eval.timeoutSeconds)))
            h.configured=true;h.failBlocked=true;val old=h.runtime.store.blockRevision("executor")
            val failed=h.call("settings_save",JSONObject().put("block","executor").put("revision",old).put("value",JSONObject(h.runtime.store.settings().executor.copy(blockedCommands=listOf("failed-command")).toValue())))
            assertEquals("operation_failed",code(failed));assertTrue(failed.getJSONObject("error").getBoolean("operationMayHaveCommitted"))
            assertEquals(old+1,h.runtime.store.blockRevision("executor"));assertEquals(listOf("failed-command"),h.runtime.store.settings().executor.blockedCommands)
            assertEquals(old+1,failed.getJSONObject("block").getLong("revision"));assertFalse(failed.toString().contains("fixture-api-secret"))
            evidence("post-commit-failed",step("MA08","Unconfirmed",JSONObject().put("before",old).put("after",h.runtime.store.blockRevision("executor")).put("receipt",failed)))
        }
    }
    @Test fun coreValidationDetailsSurviveWhileModelHostSecretsDoNot() {
        Fixture(folder.newFolder(),"errors").use { h->
            val before=h.promptRows()
            val invalid=h.services.prompts.current().config.copy(overrides=mapOf("runtime/environment" to PromptOverride("Missing template variable")))
            val refused=h.call("prompts_save",JSONObject().put("config",invalid.toJson()).put("baseRevision",0))
            assertEquals("promptPlaceholders",code(refused))
            assertEquals("runtime/environment",refused.getJSONObject("error").getJSONObject("values").getString("part"))
            assertEquals(before,h.promptRows())
            h.modelGate=CompletableFuture.failedFuture(IllegalStateException("fixture-api-secret at https://private.invalid"))
            val revision=h.runtime.store.blockRevision("eval")
            val model=h.call("settings_save",JSONObject().put("block","eval").put("revision",revision)
                .put("value",JSONObject(h.runtime.store.settings().eval.copy(model=RoleModel("fixture","unavailable")).toValue())))
            assertEquals("modelUnavailable",code(model));assertEquals(revision,h.runtime.store.blockRevision("eval"))
            assertFalse(model.toString().contains("fixture-api-secret"));assertFalse(model.toString().contains("private.invalid"));assertTrue(h.inputs.isEmpty())
        }
    }
    @Test fun settingsCommitAndPermissionRevocationShareTheActualShortGate() { mutationRace(false) }
    @Test fun promptCommitAndPermissionRevocationShareTheActualShortGate() { mutationRace(true) }
    private fun mutationRace(prompt:Boolean) {
        Fixture(folder.newFolder(),if(prompt)"prompt-gate" else "settings-gate").use { h->
            val revokedBeforeWrite=AtomicBoolean();val observed=AtomicReference<Boolean>()
            h.watchedPrefix=if(prompt)"prompt-version:" else "settings-version:"
            h.mutationHook.set {
                val contender=CompletableFuture.runAsync {
                    if(h.authorityLock.tryLock())try{h.authorized=false;revokedBeforeWrite.set(true)}finally{h.authorityLock.unlock()}
                }
                contender.get(3,TimeUnit.SECONDS)
                observed.set(h.authorized)
            }
            val invocation=SettingsInvocation(CancelSignal(),h.authority){if(!h.authorized)throw SecurityException("Revoked")}
            val work=if(prompt)h.services.savePrompts(h.services.prompts.current().config.copy(communication="Gate mutation").toValue(),0,"panel",invocation)
                else h.services.settings.save("eval",h.runtime.store.settings().eval.copy(timeoutSeconds=125).toValue(),h.runtime.store.blockRevision("eval"),"panel",invocation)
            val outcome=runCatching{await(work)}
            assertNotNull("The contender must run at a real SQLite mutation; operation="+outcome.exceptionOrNull(),observed.get())
            assertEquals("Permission changed after check but before actual SQLite write",true,observed.get())
            assertFalse(revokedBeforeWrite.get())
            assertTrue("A locked but failed operation is not a successful commit: "+outcome.exceptionOrNull(),outcome.isSuccess)
            val result=outcome.getOrThrow()
            val persisted=h.independentSaved(prompt)
            assertEquals(result.getLong("revision"),persisted.getLong("revision"))
            assertEquals(if(prompt)"Gate mutation" else "125",persisted.getString("value"))
            h.authorityLock.withLock {h.authorized=false}
            val denied=h.call("read");assertEquals("forbidden",code(denied))
            evidence(if(prompt)"prompt-commit-gate" else "settings-commit-gate",step("MA11","Saved",JSONObject()
                .put("writeObserved",observed.get()!=null).put("authorizedAtWrite",observed.get()).put("revokedBeforeWrite",revokedBeforeWrite.get())
                .put("returned",result).put("persisted",persisted).put("operationSucceeded",outcome.isSuccess).put("subsequentReadRefused",code(denied)=="forbidden")))
        }
    }

    private class Fixture(val root:File,val label:String=root.name):WorkspaceRuntimeHost,AutoCloseable {
        val scope=AssistantWorkspaceRef("management","binding-one")
        val authorityLock=ReentrantLock()
        @Volatile var authorized=true
        @Volatile var configured=true
        @Volatile var noticeRefused=false
        @Volatile var failBlocked=false
        val authority=object:SettingsAuthority {override fun<T> withCurrent(action:()->T):T=authorityLock.withLock {if(!authorized)throw SecurityException("Revoked");action()}}
        val inputs=CopyOnWriteArrayList<ModelInput>()
        val modelEntered=CountDownLatch(1);val catalogEntered=CountDownLatch(1);val restarts=AtomicInteger()
        var modelGate:CompletableFuture<Unit>?=null
        var catalogGate:CompletableFuture<ResourceModelCatalog>?=null
        @Volatile var watchedPrefix=""
        val mutationHook=AtomicReference<(() -> Unit)?>(null)
        val runtime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(scope,File(root,"runtime"),SuperAgentSettings(paused=true)),this)
        val host=object:RuntimeServicesHost {
            override val githubLogin=""
            override fun configured()=configured
            override fun checkWorkspace(){if(!authorized)throw SecurityException("Revoked")}
            override fun environment(ticket:Ticket?)=listOf(PromptVariable("DSH_SUPERAGENT_BLOCKED_COMMANDS",runtime.store.settings().executor.blockedCommands.joinToString(" "),Localized("禁用命令","Blocked commands"),"executor"))
            override fun workerSystemPrompt(info:SessionInfo)="Management fixture repository instructions"
            override fun modelRetry(sessionId:String?)=emptyMap<String,Any?>()
            override fun modelCatalog(signal:CancelSignal):CompletionStage<ResourceModelCatalog>{catalogEntered.countDown();return catalogGate?:done(catalog())}
            override fun validateRoleModel(role:SessionRole,candidate:RoleModel,signal:CancelSignal):CompletionStage<Unit>{modelEntered.countDown();return modelGate?:done(Unit)}
            override fun checkAccounts(block:String,candidate:SuperAgentSettings,signal:CancelSignal)=done(Unit)
            override fun blockCommands(blocked:List<String>,signal:CancelSignal):CompletionStage<Unit> {
                if(failBlocked)throw IllegalStateException("fixture-api-secret must not leak")
                File(root,"blocked-commands.txt").writeText(blocked.joinToString(" "));return done(Unit)
            }
            override fun restart(){restarts.incrementAndGet()}
            override fun compareLabels(first:String,second:String)=first.compareTo(second)
            override fun feishuPageSize():Int=error("Feishu is not installed")
            override fun sourceLink(trigger:Trigger,signal:CancelSignal)=done(emptyMap<String,String>())
            override fun readGithub(resource:String,signal:CancelSignal):CompletionStage<Any?> = error("GitHub is not installed")
            override fun readFeishu(ref:ResourceFeishuRef,resource:String,pageSize:Int,signal:CancelSignal):CompletionStage<Any?> = error("Feishu is not installed")
            override fun readPull(number:Long,signal:CancelSignal):CompletionStage<Any> = error("GitHub is not installed")
            override fun claimPull(ticketId:String,pull:Any):String?=error("GitHub is not installed")
            override fun warn(message:String){}
        }
        val services=RuntimeServices(runtime,host)
        val api=SuperAgentWorkspaceManagement(runtime,services,host)
        private val exchanges=JSONArray()
        init {runtime.ready.get(5,TimeUnit.SECONDS);runtime.sessions.ensure(SessionInfo(runtime.masterId,root.path,"Main",SessionRole.orchestrator)).get(5,TimeUnit.SECONDS);runtime.effects.start()}
        fun requestJson(action:String)=JSONObject().put("workspaceId",scope.id).put("workspaceBinding",scope.bindingId).put("action",action)
        fun call(action:String,extra:JSONObject=JSONObject()):JSONObject {
            val request=requestJson(action);extra.keys().forEach{request.put(it,extra.get(it))}
            val response=api.execute(request,CancelSignal(),authority).toCompletableFuture().get(8,TimeUnit.SECONDS)
            exchanges.put(JSONObject().put("request",JSONObject(request.toString())).put("response",JSONObject(response.toString())))
            System.getProperty("superagentManagementEvidence")?.let{dir->File(dir).mkdirs();File(dir,"exchanges-$label.json").writeText(exchanges.toString(2))}
            return response
        }
        fun catalog():ResourceModelCatalog {
            fun row(role:String):NativeData=mapOf("id" to "model-one","model" to "model-one","name" to "Model one","provider" to "fixture",
                "profile" to "fixture","role" to role,"localReady" to true,"roleDefault" to true,"contextWindow" to 16384,
                "reason" to "","source" to "saved_role_configuration")
            val orchestrator=row("orchestrator");val worker=row("worker")
            return ResourceModelCatalog(mapOf("scope" to "installed_profiles_and_saved_role_models","probed" to false,"exhaustive" to false,
                "availabilityMeaning" to "local_configuration_only","orchestrator" to orchestrator,"worker" to worker),
                listOf(ResourceModelProvider("fixture","Fixture",listOf(orchestrator,worker))),emptyList())
        }
        fun promptRows()=runtime.store.keys("prompt").sorted().associateWith{runtime.store.get(it).toString()}
        fun independentSaved(prompt:Boolean):JSONObject=JdbcSqliteDatabase(File(runtime.config.stateDirectory,"orchestrator.sqlite")).use { independent->
            independent.withSession { sql->
                fun value(key:String)=sql.query("SELECT value FROM kv WHERE key=?",key).single().text(0)
                val revision=value(if(prompt)"prompt-revision" else "settings-block-revision:eval").toLong()
                val text=if(prompt)JSONObject(value("prompt-version:$revision")).getJSONObject("config").getString("communication")
                    else JSONObject(value("settings-version:"+value("settings-revision"))).getJSONObject("settings").getJSONObject("eval").getInt("timeoutSeconds").toString()
                JSONObject().put("revision",revision).put("value",text)
            }
        }
        fun request(id:String){runtime.sessions.prompt(runtime.masterId,id,"Check current prompt",DeliveryMode.Steer).toCompletableFuture().get(5,TimeUnit.SECONDS);runtime.sessions.whenIdle(runtime.masterId).get(5,TimeUnit.SECONDS)}
        override fun openDatabase(file:File):SqliteDatabase {
            val db=JdbcSqliteDatabase(file)
            fun wrap(sql:SqlSession)=object:SqlSession by sql {
                override fun execute(statement:String,vararg parameters:Any?)=execute(statement,parameters.map(SqlValue::of))
                override fun execute(statement:String,parameters:List<SqlValue>){
                    val key=(parameters.firstOrNull() as? SqlValue.Text)?.value.orEmpty()
                    if(watchedPrefix.isNotEmpty()&&statement.startsWith("INSERT INTO kv")&&key.startsWith(watchedPrefix))mutationHook.getAndSet(null)?.invoke()
                    sql.execute(statement,parameters)
                }
            }
            return object:SqliteDatabase {
                override fun<T> withSession(work:(SqlSession)->T)=db.withSession{work(wrap(it))}
                override fun<T> transaction(work:(SqlSession)->T)=db.transaction{work(wrap(it))}
                override fun afterCommit(action:()->Unit)=db.afterCommit(action)
                override fun close()=db.close()
            }
        }
        override fun configured()=false
        override fun checkWorkspace(workspace:AssistantWorkspaceRef){if(workspace!=scope||!authorized)throw SecurityException("Workspace changed")}
        override fun modelHost(runtime:WorkspaceRuntime)=object:NativeSessionsHost {
            override fun openModel(info:SessionInfo)=object:ModelSession {
                override val binding=ModelBinding("fixture","model-one","fixed")
                override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit){inputs.add(input);emit(ChatStreamEvent.Content("Done"));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)}
                override fun importContinuation(value:ModelContinuation){}
                override fun exportContinuation():ModelContinuation?=null
                override fun close(){}
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal)=services.tools(info,cancellation)
            override fun systemPrompt(info:SessionInfo)=services.systemPrompt(info)
            override fun checkActive(info:SessionInfo){if(!authorized)throw SecurityException("Revoked");check(!noticeRefused){"Native notice unavailable"}}
        }
        override fun sourceKinds(runtime:WorkspaceRuntime)=listOf(SourceKind("assistant",Localized("Assistant","Assistant"),Localized("已保存用户消息","Persisted user messages"),{require(it.isEmpty());it},scope={_,_->ScopeResult(true)}))
        override fun directories(runtime:WorkspaceRuntime)=object:WorkspaceDirectories{
            override fun exists(directory:String)=done(false)
            override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> = error("No automatic dispatch")
        }
        override fun background(runtime:WorkspaceRuntime)=NativeWorkerBackground(runtime.sessions,null,null,runtime.control)
        override fun environment(ticket:Ticket)=emptyMap<String,String>()
        override fun sourceLink(trigger:Trigger)=done(emptyMap<String,String>())
        override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> = error("No repository access")
        override fun checkedImText(text:String)=text
        override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
        override fun observe(type:String,data:JSONObject){}
        override fun close(){authorized=true;noticeRefused=false;modelGate?.complete(Unit);catalogGate?.complete(catalog());services.settings.close();runtime.close()}
        companion object {fun<T> done(value:T):CompletableFuture<T> = CompletableFuture.completedFuture(value)}
    }
}
