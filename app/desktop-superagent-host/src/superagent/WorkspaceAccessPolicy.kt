package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.workspace.WorkspaceRepository

import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executor as IoExecutor

internal class WorkspaceAccessPolicy(
    private val binding: DesktopWorkspaceBinding,
    private val originalStore: PersonalStore,
    private val repository: WorkspaceRepository,
    private val checkCurrent: (DesktopWorkspaceBinding) -> Unit,
    private val io: IoExecutor
) {
    val root = binding.root.toPath().toRealPath().toFile()

    fun checkWorkspace(workspace: AssistantWorkspaceRef) {
        require(workspace == binding.workspace) { "Workspace identity does not match this host" }
        checkCurrent(binding)
        check(originalStore.libraryId.value == binding.libraryId) { "Original conversation library changed" }
        check(File(repository.current().root).toPath().toRealPath() == root.toPath() &&
            binding.root.toPath().toRealPath() == root.toPath()) { "Workspace path changed" }
    }

    fun readRepository(path: String, directory: Boolean, signal: CancelSignal): CompletionStage<String> =
        CompletableFuture.supplyAsync({
            val check = { signal.ensureActive(); checkWorkspace(binding.workspace) }
            check()
            repository.read(path, directory, check)
        }, io)
}
