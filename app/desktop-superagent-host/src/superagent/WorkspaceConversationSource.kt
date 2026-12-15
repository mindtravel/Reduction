package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentImageMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentPart
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentThreadContext
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import org.json.JSONArray
import org.json.JSONObject

internal class WorkspaceConversationSource(
    private val binding: DesktopWorkspaceBinding,
    private val originalStore: PersonalStore,
    private val ingress: AssistantIngressHost,
    private val attachments: WorkspaceAttachmentCapture,
    private val checkWorkspace: (AssistantWorkspaceRef) -> Unit,
) {
    val assistantIngress:AssistantIngressHost=object:AssistantIngressHost {
        override fun <T> withAuthorizedMessage(workspace:AssistantWorkspaceRef,reference:AssistantMessageRef,accept:(PersistedAssistantMessage)->T):T {
            checkWorkspace(workspace)
            require(reference.libraryId==binding.libraryId && reference.conversationId==DesktopSuperAgentWorkspaceHost.CONVERSATION) { "Original conversation identity mismatch" }
            return ingress.withAuthorizedMessage(workspace,reference) { saved->
                checkWorkspace(workspace)
                originalStore.transaction {
                    check(libraryId.value==reference.libraryId) { "Original library changed" }
                    val actual=requireNotNull(message(MessageId(reference.messageId))) { "Original user message is missing" }
                    require(saved.ref==reference && saved.role==AssistantMessageRole.USER && actual.role=="user" &&
                        actual.at==saved.atMillis && actual.content==saved.text &&
                        actual.attachments.map { AssistantOriginal(it.id.value,it.filename,it.mediaType,it.content.value) }==saved.originals) {
                        "Authenticated source snapshot differs from the persisted user message"
                    }
                    accept(saved).also { checkWorkspace(workspace) }
                }
            }
        }
    }

    private fun attachmentManifest(trigger: Trigger): List<OriginAttachment> {
        val raw = trigger.meta["attachments"]
        require(raw is List<*>) { "Material attachment manifest is invalid" }
        val manifest = raw.map { item ->
            require(item is Map<*, *>) { "Material attachment manifest is invalid" }
            val id = item["id"] as? String ?: error("Material attachment manifest is invalid")
            val name = item["name"] as? String ?: error("Material attachment manifest is invalid")
            val mediaType = item["mediaType"] as? String ?: error("Material attachment manifest is invalid")
            val sha256 = item["sha256"] as? String ?: error("Material attachment manifest is invalid")
            runCatching { OriginAttachment(id, name, mediaType, sha256) }.getOrElse { error("Material attachment manifest is invalid") }
        }
        require(manifest.size <= OriginAttachment.MAX_FILES && manifest.map { it.id }.distinct().size == manifest.size) {
            "Material attachment manifest changed"
        }
        return manifest
    }

    fun captureOriginal(runtime:WorkspaceRuntime,trigger:Trigger,objects:File,active:()->Unit,required:Boolean):List<JSONObject> {
        require(validMeta(trigger.meta)) { "Material Trigger belongs to another workspace" }
        val declared = attachmentManifest(trigger)
        val reference=AssistantMessageRef(binding.libraryId,DesktopSuperAgentWorkspaceHost.CONVERSATION,trigger.meta["originMessageId"] as String)
        active()
        // Checking absence and validating the immutable cache share a personal-store snapshot.
        // A present message always goes through the authenticated source path below.
        val frozen=originalStore.transaction {
            check(libraryId.value==binding.libraryId) { "Original conversation library changed" }
            if(message(MessageId(reference.messageId))!=null)null else {
                val saved=runtime.store.get("native-material:"+trigger.id)
                if(saved==null) {
                    check(!required) { "Required chat material was cleared before its original was frozen" }
                    emptyList<JSONObject>()
                } else {
                    require(saved is JSONObject) { "Frozen material snapshot is invalid" }
                    verifiedFrozenOriginal(trigger,reference,saved,objects)
                }
            }
        }
        if(frozen!=null) {
            active()
            return frozen
        }
        return assistantIngress.withAuthorizedMessage(binding.workspace,reference) { original->
            // The request's words are the brief its sender wrote; the saved message fixes when and where it was asked.
            require(trigger.at==instantTime(java.time.Instant.ofEpochMilli(original.atMillis))) { "Material source message changed" }
            // Only the files the sender named are frozen; an unnamed user file is not sent along.
            val named=declared.map { item ->
                val actual=requireNotNull(original.originals.singleOrNull { it.id==item.id }) { "Material attachment manifest changed" }
                require(item.name==actual.name && item.mediaType==actual.mediaType && item.sha256==actual.sha256) {
                    "Material attachment manifest changed"
                }
                OriginAttachment(actual.id,actual.name,actual.mediaType,actual.sha256)
            }
            val origin=DispatchOrigin(reference.messageId,original.atMillis,named,
                libraryId=reference.libraryId,conversationId=reference.conversationId)
            val array=if(named.isEmpty())JSONArray() else attachments.capture(origin,objects,active)
            val snapshot=JSONObject().put("libraryId",binding.libraryId).put("workspaceId",binding.workspace.id)
                .put("workspaceBinding",binding.workspace.bindingId).put("triggerId",trigger.id).put("messageId",reference.messageId)
                .put("at",original.atMillis).put("textDigest",key(trigger.text)).put("chatAttachments",array)
            runtime.store.atomic {
                active()
                val saved=runtime.store.get("native-material:"+trigger.id)
                require(saved==null || saved is JSONObject && saved.similar(snapshot)) { "Persisted material snapshot differs from its original message" }
                if(saved==null)runtime.store.set("native-material:"+trigger.id,snapshot)
            }
            (0 until array.length()).map{array.getJSONObject(it)}
        }
    }

    internal fun verifiedFrozenOriginal(trigger:Trigger,reference:AssistantMessageRef,saved:JSONObject,objects:File):List<JSONObject> {
        fun integer(value:JSONObject,name:String):Long {
            val raw=value.get(name)
            require(raw is Int || raw is Long) { "Frozen material $name is not an integer" }
            return (raw as Number).toLong()
        }
        val channel=trigger.channel
        require(trigger.source==AssistantIngress.SOURCE && trigger.id==AssistantIngress.triggerId(reference) &&
            trigger.threads.size==1 && trigger.threads.single().source==AssistantIngress.SOURCE &&
            AssistantIngress.acceptsTopic(reference,trigger.threads.single().id) &&
            (channel==null || channel.source==AssistantIngress.SOURCE &&
                AssistantIngress.acceptsTopic(reference,channel.thread) &&
                trigger.threads.single().id==channel.thread)) {
            "Frozen material Trigger identity mismatch"
        }
        require(saved.getString("libraryId")==binding.libraryId && saved.getString("workspaceId")==binding.workspace.id &&
            saved.getString("workspaceBinding")==binding.workspace.bindingId && saved.getString("triggerId")==trigger.id &&
            saved.getString("messageId")==reference.messageId && saved.getString("textDigest")==key(trigger.text)) { "Frozen material source identity mismatch" }
        val at=integer(saved,"at")
        require((channel==null || channel.address["libraryId"]==reference.libraryId && channel.address["conversationId"]==reference.conversationId &&
                channel.address["originMessageId"]==reference.messageId && channel.address["originAt"]==at.toString()) &&
            trigger.at==instantTime(java.time.Instant.ofEpochMilli(at))) { "Frozen material source time or conversation mismatch" }
        val expected=attachmentManifest(trigger)
        val attachments=saved.getJSONArray("chatAttachments")
        require(attachments.length()==expected.size && attachments.length()<=OriginAttachment.MAX_FILES) { "Frozen material attachment count mismatch" }
        var total=0L
        val identities=mutableSetOf<String>()
        for(index in 0 until attachments.length()) {
            val row=attachments.getJSONObject(index)
            val identity=TaskOriginals.attachmentIdentity(row)
            require(identity==expected[index] && identities.add(identity.id) &&
                row.getString("messageId")==reference.messageId && integer(row,"messageAt")==at &&
                row.getString("path")==TaskOriginals.attachmentPath(reference.messageId,identity)) { "Frozen material attachment identity mismatch" }
            val size=integer(row,"originalSize")
            require(size>=0 && size<=OriginAttachment.MAX_BYTES-total) { "Frozen material attachment size is invalid" }
            total+=size
        }
        if(attachments.length()>0) {
            val path=objects.toPath().toAbsolutePath().normalize()
            require(Files.isDirectory(path,NOFOLLOW_LINKS) && path.toRealPath()==path) { "Frozen material object directory changed" }
            val originals=TaskOriginals(objects,objects)
            originals.inputReferences(JSONObject().put("chatAttachments",attachments)).forEach(originals::verify)
            require(path.toRealPath()==path) { "Frozen material object directory changed" }
        }
        return (0 until attachments.length()).map{JSONObject(attachments.getJSONObject(it).toString())}
    }

    /** The one source identity beta messages arrive under; results answer through the relay, not a channel. */
    fun sourceKinds(runtime: WorkspaceRuntime): List<SourceKind> =
        listOf(SourceKind(AssistantIngress.SOURCE, Localized("Assistant","Assistant"),
            Localized("已保存的用户消息","Persisted user messages"),parseConfig={ value->require(value.isEmpty());value },
            scope={ meta,_->ScopeResult(validMeta(meta),reason=if(validMeta(meta))null else "workspaceBindingChanged") },
            context={ trigger,_->object:AssessmentThreadContext {
                override val messageId=trigger.id
                override fun read(part:String,cursor:String?,signal:CancelSignal):CompletionStage<AssessmentPart> {
                    signal.ensureActive();checkWorkspace(binding.workspace)
                    val values=runtime.store.read.threadTriggers(threadKey(trigger.threads.first()),limit=50).filter{validMeta(it.meta)}
                    return CompletableFuture.completedFuture(AssessmentPart(values.map{AssessmentMessage(it.id,it.actor.id,it.at,it.text,!it.human)},
                        JSONObject().put("messages",JSONArray(values.map{it.toJson()}))))
                }
                override fun image(recipient:Any,message:AssessmentImageMessage,key:String,signal:CancelSignal)=CompletableFuture.completedFuture<Any?>(null)
            }}))

    private fun validMeta(meta:NativeData)=meta["libraryId"]==binding.libraryId && meta["conversationId"]==DesktopSuperAgentWorkspaceHost.CONVERSATION &&
        meta["workspaceId"]==binding.workspace.id && meta["workspaceBinding"]==binding.workspace.bindingId

}
