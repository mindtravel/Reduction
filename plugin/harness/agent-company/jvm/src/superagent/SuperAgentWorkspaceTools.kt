package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.WorkspaceGrant
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.harness.loop.HarnessTools
import com.mindtravel.reduction.harness.loop.HarnessToolResult
import com.mindtravel.reduction.harness.loop.ToolPresentation
import com.mindtravel.reduction.model.chat.ToolCall
import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.model.chat.ToolSpec
import com.mindtravel.reduction.model.chat.ToolRequirement
import com.mindtravel.reduction.model.chat.validateModelCalls
import com.mindtravel.reduction.superagent.core.key
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Resolve the actual execution OS path, including a directory not prepared yet. */
fun CompanyPlatform.shellPath(path:String):String {
    val file=executionFile(path).canonicalFile
    return if(!windows)file.path else resolveWslPath("-u",file.path).also { check(it.startsWith('/')) { "WSL did not return an absolute execution path" } }
}

/** Core's POSIX execution root becomes backslash-separated when File joins it on Windows. */
internal fun CompanyPlatform.executionFile(path:String):File {
    val posix=windows && (path.startsWith('/') && !path.startsWith("//") || path.startsWith('\\') && !path.startsWith("\\\\"))
    if(!posix)return localPath(path)
    return File(resolveWslPath("-w",path.replace('\\','/'))).also { check(it.isAbsolute) { "WSL did not return an absolute host path" } }
}

private fun CompanyPlatform.resolveWslPath(direction:String,path:String):String {
    val process=ProcessBuilder(linuxCommand(listOf("/usr/bin/wslpath",direction,"-a",path),rootDirectory=true)).start()
    try {
        check(process.waitFor(10,TimeUnit.SECONDS)) { "WSL path conversion timed out" }
        val output=process.inputStream.bufferedReader(Charsets.UTF_8).readText().trimEnd('\r','\n')
        check(process.exitValue()==0 && output.isNotBlank() && output.length<=32768 && output.none{it=='\u0000'||it=='\r'||it=='\n'}) {
            "WSL path conversion failed"
        }
        return output
    } finally { if(process.isAlive){process.destroyForcibly();process.waitFor()} }
}

data class SuperAgentToolInvocation(val executionId: String, val requestId: String, val callId: String, val tool: String)
data class SuperAgentCardSnapshot(val id: String, val title: String, val sha256: String, val packageRevision: String)

/** Host-owned material snapshot. It contains original bytes' identities, never legacy lifecycle state. */
class SuperAgentShellMaterials(val objectDirectory: File, snapshot: JSONObject) {
    private val encoded: String
    init {
        require(snapshot.keySet().all { it in setOf("sources", "chatAttachments") }) { "Only original material fields may enter the SuperAgent Shell adapter" }
        encoded = snapshot.toString()
    }
    internal fun snapshot() = JSONObject(encoded)
}

/**
 * Actual native tools for one SuperAgent session. Caller persists its invocation before
 * execute; recordOutcome must persist the returned result before this method succeeds.
 * No ChiefTickets, legacy node, planning or approval state is consulted.
 */
class SuperAgentWorkspaceTools(
    private val project: String,
    private val root: File,
    private val executionDirectory: File,
    private val settings: () -> AppSettings,
    private val grants: () -> WorkspaceGrant,
    private val cancellation: CancelSignal,
    private val checkAssignment: () -> Unit,
    cards: CardRepository,
    files: CardFiles,
    sources: CardSources,
    protectedRoots: List<File>,
    materials: SuperAgentShellMaterials,
    private val recordOutcome: (SuperAgentToolInvocation, ToolExecution, List<SuperAgentCardSnapshot>, List<ChatImage>) -> Unit,
    private val privateToolDirectory: File = File(executionDirectory.absoluteFile.parentFile,".superagent-tools-"+key(executionDirectory.canonicalPath)),
    private val shellEnvironment: () -> Map<String,String> = { emptyMap() },
    registerNative: (CompanyToolCatalog) -> Unit = {}
) : HarnessTools {
    private data class CallState(val invocation: SuperAgentToolInvocation, var nested: Int = 0,
        val snapshots: MutableList<SuperAgentCardSnapshot> = mutableListOf())
    private val current = ThreadLocal<CallState>()
    private val toolProtectedRoots=protectedRoots+privateToolDirectory+materials.objectDirectory
    private val policy = WorkspaceCardPolicy(project,root,settings,sources,toolProtectedRoots,grants)
    private val initialGrant = grants()
    private val catalog = WorkspaceTools(grants, ::checkActive)
    private val cardTool = CardTool(cards,files,settings(),sources,libraryRoot=root)
    private lateinit var registry: ToolRegistry
    private val shell: WorkspaceBash

    init {
        require(project.isNotBlank())
        checkActive()
        val work=executionDirectory.canonicalFile.toPath();val privateState=privateToolDirectory.canonicalFile.toPath()
        require(!privateState.startsWith(work) && !work.startsWith(privateState)) { "Tool state and execution root must be separate" }
        require(!materials.objectDirectory.canonicalFile.toPath().startsWith(work)) { "Frozen original objects cannot be inside the execution root" }
        val originals=TaskOriginals(materials.objectDirectory,privateToolDirectory)
        val cli=ReductionCardCli { args, diagnostic ->
            val state=requireNotNull(current.get()) { "Nested card call has no owning model invocation" }
            val previous=state.invocation
            val nested=SuperAgentToolInvocation(key("nested-card",previous.executionId,(++state.nested).toString()),
                previous.requestId,previous.callId,"card")
            val child=CallState(nested)
            current.set(child)
            try {
                val result=registry.executeWithOutcome("card",args.toString(),executionCallId=nested.executionId,
                    parentDiagnostic=diagnostic,modelRequestId=nested.requestId)
                recordOutcome(nested,result,child.snapshots.toList(),registry.pictures("card"))
                result
            } finally { current.set(state) }
        }
        shell=WorkspaceBash(cancellation,{
            catalog.authorize("shell",JSONObject())
            if(grants()!=initialGrant)throw ToolProblem("permission","本次 Shell 的工作区授权已变化")
        },toolProtectedRoots+root,privateToolDirectory,WorkspaceShellInputs(root,policy,originals,materials.snapshot()),policy::enabled,cli,
            workingDirectory=executionDirectory,environmentVariables=shellEnvironment)
        val managed=cardTool.managed(policy)
        managed.register(catalog,cardTool, {
            key("superagent-card-operation",requireNotNull(current.get()).invocation.executionId)
        }, { id,snapshot ->
            val state=requireNotNull(current.get())
            if(snapshot!=null) {
                val packageRevision=WorkspaceCardExchange.freezeDelivery(privateToolDirectory,snapshot)
                state.snapshots.add(SuperAgentCardSnapshot(id,snapshot.title,snapshot.hash,packageRevision))
            }
        }, { _,_-> }, ::checkActive)
        catalog.register(shell,"workspace") { grants().permitsTool("shell")&&grants().permitsTool("bash") }
        val pages=WorkspaceSourcePages(root,policy::requireFile,::checkActive)
        catalog.register(WorkspaceReadTool(
            workspacePage={ ref,offset->pages.page(if(ref=="workspace/overview")WorkspaceSourcePages.ROOT else ref,offset) },
            attachment=if(policy.enabled()) { name,attachment->policy.requireRead(name);cardTool.pdfAttachment(name,attachment) } else null,
            filePdf={ ref,inspect->pages.inspectPdf(ref,inspect) }
        ),effect={WorkspaceToolEffect.REPEATABLE})
        registerNative(catalog)
        registry=ToolRegistry(catalog.tools,declaration={it})
    }
    private fun checkActive() { cancellation.ensureActive();checkAssignment();policy.requireBinding() }
    internal fun bindShellJob(started: () -> Unit, diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext) {
        shell.jobStarted = started
        shell.diagnostic = diagnostic
    }
    override fun declarations(): List<ToolSpec> { checkActive();return catalog.tools.map { it.spec } }
    override fun prepare(calls: List<ToolCall>) = validateModelCalls(calls,declarations(),ToolRequirement.AUTO)
    override fun presentation(call: ToolCall)=ToolPresentation(registry.summary(call.name,call.arguments),registry.announces(call.name,call.arguments))
    /** ModelLoop executes a session serially; synchronization also protects direct host calls. */
    @Synchronized override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        require(executionId.isNotBlank()&&requestId.isNotBlank())
        check(current.get()==null) { "A model tool invocation cannot recursively replace its owner" }
        val state=CallState(SuperAgentToolInvocation(executionId,requestId,call.id,call.name))
        current.set(state)
        try {
            checkActive()
            val result=registry.executeWithOutcome(call.name,call.arguments,call.id,executionId,modelRequestId=requestId)
            // Do not re-check cancellation here: a completed effect's receipt must survive a late cancel.
            val pictures=registry.pictures(call.name)
            recordOutcome(state.invocation,result,state.snapshots.toList(),pictures)
            return HarnessToolResult(result.text,result.status==ToolExecution.Status.SUCCEEDED,result.errorCode,pictures)
        } finally { current.remove() }
    }
}
