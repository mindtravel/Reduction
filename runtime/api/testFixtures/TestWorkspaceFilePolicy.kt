package com.mindtravel.reduction.runtime.api.workflow

import java.io.File

/** The one file-policy double: every file is allowed and no mount is bound. */
open class TestWorkspaceFilePolicy : WorkspaceFilePolicy {
    override fun requireBinding() = Unit
    override fun requireFile(file: File) = file
    override fun requireWritable(file: File) = file
    override fun requireSnapshotFile(file: File) = Unit
    override fun shellBinding() = WorkspaceShellBinding({})
}
