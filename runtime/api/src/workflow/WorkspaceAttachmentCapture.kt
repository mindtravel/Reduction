package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import java.io.File

/** Freezes attachments of the saved source message under its live workspace authorization. */
fun interface WorkspaceAttachmentCapture {
    fun capture(origin: ChiefDispatchOrigin, objects: File, checkAccess: () -> Unit): JSONArray
}
