package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import java.io.File
import java.util.UUID

/**
 * Native registration of upstream Machine.stateDir. A machine belongs to a library
 * and workspace; changing its target or authority never creates another task store.
 * Authorization epochs remain device-local and are not Source/Session identities.
 */
internal class DesktopWorkspaceRegistry(file: File) : AutoCloseable {
    data class Registration(val workspace: AssistantWorkspaceRef, val stateDirectoryName: String, val authorizationId: String)
    private val database = JdbcSqliteDatabase(file)
    init {
        database.transaction { sql ->
            val tables=sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map{it.text(0)}.toSet()
            require(tables.all{it in setOf("native_workspace_binding","native_workspace_machine")}) { "工作区登记库格式不符" }
            sql.execute("CREATE TABLE IF NOT EXISTS native_workspace_binding(project TEXT PRIMARY KEY,fingerprint TEXT NOT NULL,binding TEXT NOT NULL,active INTEGER NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS native_workspace_machine(library TEXT NOT NULL,project TEXT NOT NULL,identity TEXT NOT NULL,state_directory TEXT NOT NULL UNIQUE,PRIMARY KEY(library,project))")
        }
    }
    fun resolve(library: String, project: String, root: File, fingerprint: String, legacyFingerprint:String=fingerprint): Registration = database.transaction { sql ->
        val previous=sql.query("SELECT fingerprint,binding,active FROM native_workspace_binding WHERE project=?",project).singleOrNull()
        val stored=sql.query("SELECT identity,state_directory FROM native_workspace_machine WHERE library=? AND project=?",library,project).singleOrNull()
        val machine=if(stored!=null) stored.text(0) to stored.text(1) else {
            val otherLibrary=sql.query("SELECT 1 FROM native_workspace_machine WHERE project=? LIMIT 1",project).isNotEmpty()
            val legacy=previous!=null && !otherLibrary
            // The earlier development format stored an epoch as the machine identity.
            // Reuse that exact, verifiable state location; never silently choose an
            // empty replacement when the original registration cannot be established.
            require(!legacy || previous!!.text(0)==legacyFingerprint) { "旧工作区登记与当前配置不符；原任务库保留，未创建空库" }
            val identity=if(legacy) previous!!.text(1) else UUID.randomUUID().toString()
            val directory=if(legacy) key("desktop-superagent",library,project,identity,root.canonicalPath)
                else key("desktop-superagent",library,project,identity)
            sql.execute("INSERT INTO native_workspace_machine(library,project,identity,state_directory) VALUES(?,?,?,?)",
                library,project,identity,directory)
            identity to directory
        }
        val sameAuthority=previous!=null && previous.text(0)==fingerprint && previous.long(2)==1L
        val authority=if(sameAuthority) previous!!.text(1)
            else UUID.randomUUID().toString()
        if(!sameAuthority) sql.execute("INSERT INTO native_workspace_binding VALUES(?,?,?,1) ON CONFLICT(project) DO UPDATE SET fingerprint=excluded.fingerprint,binding=excluded.binding,active=1",
            project,fingerprint,authority)
        Registration(AssistantWorkspaceRef(project,machine.first),machine.second,authority)
    }
    fun retain(projects: Set<String>) = database.transaction { sql ->
        sql.query("SELECT project FROM native_workspace_binding WHERE active=1").map{it.text(0)}.filter{it !in projects}
            .forEach{sql.execute("UPDATE native_workspace_binding SET active=0 WHERE project=?",it)}
    }
    override fun close() = database.close()
}
