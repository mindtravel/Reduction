package com.mindtravel.reduction.app.desktopsuperagent.work

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceRepository
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import java.io.File
import java.nio.file.Path

class DesktopWorkspaceRepository(
    private val platform: CompanyPlatform,
    private val project: String,
    private val root: File,
    private val settings: () -> AppSettings,
    private val grants: () -> WorkspaceGrant,
    private val cards: CardRepository,
    sources: CardSources,
    protectedRoots: List<File>,
    roots: () -> List<Pair<Path, Boolean>> = {
        settings().agentDirectories.filter { it.projectId.isNotBlank() }
            .map { platform.localPath(it.path).toPath() to it.writable }
    },
) : WorkspaceRepository {
    private val scope = cards.cardWriteScope()
    private val policy = WorkspaceCardPolicy(platform, project, root, settings, sources, protectedRoots, grants,
        roots = roots, allowBoundOverProtected = true)

    override fun current(): WorkspaceAccess {
        check(cards.cardWriteScope() == scope) { "Card library binding changed" }
        policy.requireBinding()
        return requireNotNull(WorkspaceAccess.read(project, settings(), platform::localPath))
    }

    override fun read(path: String, directory: Boolean, checkCurrent: () -> Unit): String {
        val pages = WorkspaceSourcePages(root, policy::requireFile, checkCurrent)
        val ref = when {
            path.isEmpty() || path == "." -> WorkspaceSourcePages.ROOT
            WorkspaceSourcePages.handles(path) -> path
            else -> WorkspaceSourcePages.ROOT + "/path/" + path
        }
        return pages.page(ref, 0, directoryOnly = directory).toString()
    }
}
