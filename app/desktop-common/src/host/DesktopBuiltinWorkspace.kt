package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import java.io.File

/**
 * The synthetic workspace a harness adds to the person's directory list. The personal harness
 * injects one folder; the beta harness uses one internal folder for the whole app. Everything a
 * harness needs to differ lives here, so the desktop host never branches on a harness id.
 */
interface DesktopBuiltinWorkspace {
    val id: String

    /** Whether the folder appears in the person's folder list. */
    val listed: Boolean get() = true

    /** Whether the file tools receive every authorized root instead of only the bound one. */
    val multiRoot: Boolean get() = false

    /** Whether the bound root may live under an otherwise protected application directory. */
    val allowBoundOverProtected: Boolean get() = false

    fun effectiveSettings(settings: AppSettings): AppSettings
    fun defaultGrant(project: String, settings: AppSettings): WorkspaceGrant
    fun prepare(project: String, settings: AppSettings)

    /** The projects whose runtimes this harness keeps open. */
    fun managedProjects(settings: AppSettings): List<String> =
        effectiveSettings(settings).agentDirectories.map { it.projectId }.filter(String::isNotBlank).distinct()

    /**
     * The folders the person sees, which is not always the same list as [managedProjects]. A
     * harness with one hidden global runtime keeps that runtime open but still shows the person's
     * saved folders; every other harness shows the same folders it keeps open.
     */
    fun listedProjects(settings: AppSettings): List<String> =
        effectiveSettings(settings).agentDirectories.map { it.projectId }.filter(String::isNotBlank).distinct()

    fun protectedRoots(data: File, config: File): List<File> = listOf(data, config)
}
