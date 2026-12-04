package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.standard.settings.SettingsEdit

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels

import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.host.DesktopSettingsKey

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalModelSettings
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/** Actual SQLite storage, normal settings ports and the encrypted phone/desktop exchange. */
object SharedModelSettingsContract {
    private fun cipher(n: Int) = SettingsCipher(SecretKeySpec(ByteArray(32) { (it+n).toByte() }, "AES"))
    private fun row(event: String, state: String) = JSONObject().put("event",event).put("state",state).put("verified",true)
    private fun role(label: String) = RoleModelProfile("not-installed", mapOf("not-installed" to
        ModelApi("https://$label.invalid/v1", "$label-model", "$label-key",
            ModelPluginOptions("not-installed", JSONObject().put("futureOption", JSONObject().put("keep",true)))))).let { RoleModelProfile.read(it.toJson()) }
    private fun changed(base: AppSettings, name: String, value: RoleModelProfile) = base.copy(roleModels = when(name) {
        "assistant" -> base.roleModels.copy(assistant=value)
        "orchestrator" -> base.roleModels.copy(orchestrator=value)
        else -> base.roleModels.copy(worker=value)
    })
    private fun form(original: JSONObject, proposed: AppSettings) = JSONObject().put("original",original).put("settings",proposed.toJson()).toString()
    private fun fails(action: () -> Unit) { var failed=false; try { action() } catch (_: Exception) { failed=true }; check(failed) }
    private fun rejected(code: String, receipt: String) {
        val result=JSONObject(receipt)
        check(result.keySet()==setOf("version","ok","code","message"))
        check(result.getInt("version")==1&&!result.getBoolean("ok")&&result.getString("code")==code)
        check(!receipt.contains("-key")&&!receipt.contains(".invalid"))
    }
    private class Pair(root: File) {
        val pcStore=PersonalStore(JdbcLedger(File(root,"pc.sqlite3")))
        val phoneStore=PersonalStore(JdbcLedger(File(root,"phone.sqlite3")))
        val pcLibrary=LibrarySettings(pcStore)
        val phoneLibrary=LibrarySettings(phoneStore)
        val config=File(root,"config")
        val pc=DesktopSettings(config,pcLibrary)
        val phoneCipher=cipher(19)
        val pcCipher=DesktopSettingsKey.locked(config.toPath()) { DesktopSettingsKey.read(it) }
        val packets=mutableListOf<String>()
        init { phoneLibrary.load(phoneCipher) }
        val server=SealedPersonalExchange(pcStore)
        val client=SealedPersonalExchange(phoneStore)
        private val identity=BlobHash.of("shared-settings-fixture".toByteArray()).value
        val pairing=client.saveDirectPairing(server.pairDirect(
            JSONObject().put("phone",identity).put("library",pcStore.libraryId.value)),pcStore.libraryId,identity){true}
        fun phone()=phoneLibrary.load(phoneCipher)
        fun sync() { var rounds=0; do {
            val result=client.transfer(pairing,{true}) { packet, part ->
                packets+=packet.toString()
                server.acceptTransfer(packet,part).payload.also { packets+=it.toString() }
            }
            check(++rounds<=8)
        } while(result.more) }
    }
    @JvmStatic fun main(args: Array<String>) {
        val reportRoot=File(args.first()).apply { mkdirs() }
        val out=File(reportRoot,"run-"+java.util.UUID.randomUUID()).apply { mkdirs() }
        val traces=JSONArray()
        run {
            val p=Pair(File(out,"pair").apply { mkdirs() })
            check(p.pcStore.transaction { modelSettings.read("assistant")==null })
            val pcInitialUi=JSONObject(p.pc.loadForUi())
            val phoneInitialUi=JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher))
            check(pcInitialUi.getJSONObject("roleModels").similar(phoneInitialUi.getJSONObject("roleModels")))
            check(!pcInitialUi.getJSONObject("roleModels").toString().contains("shared-settings-environment-fixture"))
            check(p.pc.load().roleModels.assistant.apis.getValue("deepseek").key=="shared-settings-environment-fixture")
            val start=p.pc.loadForEdit()
            val all=start.copy(roleModels=RoleModels(role("assistant"),role("orchestrator"),role("worker")),pcHost="local-only")
            p.pc.save(all,start)
            check(p.pcLibrary.load(p.pcCipher).roleModels==all.roleModels)
            val trace=JSONArray().put(row("SC01","Local"))
            p.sync()
            check(p.phone().roleModels==all.roleModels)
            check(p.phone().pcHost!="local-only")
            for(name in listOf("assistant","orchestrator","worker")) check(p.phoneStore.transaction { modelSettings.status(name).syncState }=="synced")
            val public=PersonalWire.encode(p.pcStore.snapshot()).toString()
            for(secret in listOf("assistant-key","orchestrator-key","worker-key","assistant.invalid")) {
                check(!public.contains(secret));check(p.packets.none { it.contains(secret) })
            }
            val uiOriginal=JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher))
            val uiNext=changed(p.phone(),"worker",role("ui-worker"))
            val receipt=JSONObject(p.phoneLibrary.saveEdit(p.phoneCipher,form(uiOriginal,uiNext)))
            check(receipt.getInt("version")==1&&receipt.getBoolean("ok"))
            val actual=receipt.getJSONObject("settings")
            check(RoleModels.read(actual.getJSONObject("roleModels"))==p.phone().roleModels)
            check(actual.getJSONObject("settingsContext").getString("libraryId")==p.phoneStore.libraryId.value)
            check(actual.getJSONObject("modelSettings").getJSONObject("roles").getJSONObject("worker").getString("syncState")=="pending")
            check(p.pc.loadForEdit().roleModels.worker!=p.phone().roleModels.worker)
            p.sync()
            check(p.pc.loadForEdit().roleModels.worker==p.phone().roleModels.worker)
            check(p.phoneStore.transaction { modelSettings.status("worker").syncState }=="synced")
            trace.put(row("SC02","Synced"))
            val old=JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher))
            val oldSettings=p.phone()
            val next=changed(p.pc.loadForEdit(),"orchestrator",role("new-orchestrator"))
            p.pc.save(next,p.pc.loadForEdit());p.sync()
            val before=p.phone()
            rejected("revision_conflict",p.phoneLibrary.saveEdit(p.phoneCipher,form(old,changed(oldSettings,"orchestrator",role("stale-orchestrator")))))
            check(before==p.phone())
            val other=LibrarySettings(PersonalStore(JdbcLedger(File(out,"other.sqlite3"))))
            other.load(cipher(20))
            rejected("library_changed",other.saveEdit(cipher(20),form(JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher)),p.phone().copy(assistantName="wrong library"))))
            trace.put(row("SC03","Synced"))
            val phoneBefore=p.phone();val pcBefore=p.pc.loadForEdit()
            p.phoneLibrary.save(p.phoneCipher,changed(phoneBefore,"orchestrator",role("offline-phone")),phoneBefore)
            p.pc.save(changed(pcBefore,"orchestrator",role("offline-pc")),pcBefore);p.sync()
            check(p.phoneStore.transaction { modelSettings.status("orchestrator").syncState }=="conflict")
            check(p.pcStore.transaction { modelSettings.status("orchestrator").syncState }=="conflict")
            val candidates=listOf(role("offline-phone"),role("offline-pc"))
            check(p.phone().roleModels.orchestrator in candidates)
            check(p.phoneStore.transaction { modelSettings.conflicts("orchestrator").all { RoleModelProfile.read(it.configuration()) in candidates } })
            trace.put(row("SC04","Conflict"))
            val conflict=p.phone();val conflictRaw=p.phoneStore.transaction { meta(PersonalModelSettings.RECORD) }
            rejected("model_conflict",p.phoneLibrary.saveEdit(p.phoneCipher,form(JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher)),changed(conflict,"orchestrator",role("overwrite")))))
            check(conflictRaw==p.phoneStore.transaction { meta(PersonalModelSettings.RECORD) })
            p.phoneLibrary.save(p.phoneCipher,conflict.copy(assistantName="unrelated preference"),conflict)
            check(conflictRaw==p.phoneStore.transaction { meta(PersonalModelSettings.RECORD) })
            trace.put(row("SC05","Conflict"))
            fun request(mode: String, context: JSONObject, id: Any? = null) =
                JSONObject().put("mode",mode).put("role","orchestrator").put("settingsContext",context).apply {
                    if(mode=="resolve")put("candidateId",id ?: JSONObject.NULL)
                }
            fun phoneRead(): JSONObject = JSONObject(p.phoneLibrary.modelSettingsConflict(p.phoneCipher,
                request("read",JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher)).getJSONObject("settingsContext")).toString()))
            val selection=phoneRead()
            check(selection.getBoolean("ok")&&selection.getInt("version")==1&&selection.getString("role")=="orchestrator")
            check(RoleModelProfile.read(selection.getJSONObject("current").getJSONObject("configuration")) in candidates)
            check(selection.getJSONArray("candidates").length()>0)
            for(i in 0 until selection.getJSONArray("candidates").length())
                check(RoleModelProfile.read(selection.getJSONArray("candidates").getJSONObject(i).getJSONObject("configuration")) in candidates)
            check(!JSONObject(p.phoneLibrary.loadForUi(p.phoneCipher)).getJSONObject("modelSettings").toString().contains("-key"))
            rejected("library_changed",p.phoneLibrary.modelSettingsConflict(p.phoneCipher,
                request("read",JSONObject(selection.getJSONObject("settingsContext").toString()).put("libraryId",LibraryId.new().value)).toString()))
            rejected("candidate_unavailable",p.phoneLibrary.modelSettingsConflict(p.phoneCipher,
                request("resolve",selection.getJSONObject("settingsContext"),"missing-candidate").toString()))
            trace.put(row("SC12","Conflict"))
            // Explicitly keep the current configuration through the real desktop settings port.
            val desktopRead=JSONObject(p.pc.modelSettingsConflict(request("read",
                JSONObject(p.pc.loadForUi()).getJSONObject("settingsContext")).toString()))
            val kept=p.pc.loadForEdit().roleModels.orchestrator
            val keptReceipt=JSONObject(p.pc.modelSettingsConflict(request("resolve",desktopRead.getJSONObject("settingsContext")).toString()))
            check(keptReceipt.getBoolean("ok"))
            check(RoleModels.read(keptReceipt.getJSONObject("settings").getJSONObject("roleModels")).orchestrator==kept)
            p.sync()
            check(p.phone().roleModels==p.pc.loadForEdit().roleModels)
            check(p.pcStore.transaction { modelSettings.status("orchestrator").conflictIds.isEmpty() })
            trace.put(row("SC06","Synced"))
            val afterResolution=p.phoneStore.transaction { meta(PersonalModelSettings.RECORD) }
            rejected("revision_conflict",p.phoneLibrary.modelSettingsConflict(p.phoneCipher,
                request("resolve",selection.getJSONObject("settingsContext")).toString()))
            check(afterResolution==p.phoneStore.transaction { meta(PersonalModelSettings.RECORD) })
            trace.put(row("SC13","Synced"))
            // A second real offline conflict exercises selecting an alternative whole configuration.
            val beforePhone=p.phone();val beforePc=p.pc.loadForEdit()
            p.phoneLibrary.save(p.phoneCipher,changed(beforePhone,"orchestrator",role("choice-phone")),beforePhone)
            p.pc.save(changed(beforePc,"orchestrator",role("choice-pc")),beforePc);p.sync()
            trace.put(row("SC04","Conflict"))
            val alternatives=phoneRead()
            val options=alternatives.getJSONArray("candidates")
            val selected=(0 until options.length()).map { options.getJSONObject(it) }.first {
                !it.getJSONObject("configuration").similar(alternatives.getJSONObject("current").getJSONObject("configuration"))
            }
            trace.put(row("SC12","Conflict"))
            val afterRead=p.phone()
            p.phoneLibrary.save(p.phoneCipher,changed(afterRead,"worker",role("worker-after-conflict-read")),afterRead)
            val otherRoles=p.phone().roleModels
            val selectedReceipt=JSONObject(p.phoneLibrary.modelSettingsConflict(p.phoneCipher,
                request("resolve",alternatives.getJSONObject("settingsContext"),selected.getString("id")).toString()))
            check(selectedReceipt.getBoolean("ok"))
            val resolved=RoleModels.read(selectedReceipt.getJSONObject("settings").getJSONObject("roleModels"))
            check(resolved.orchestrator==RoleModelProfile.read(selected.getJSONObject("configuration")))
            check(resolved.assistant==otherRoles.assistant&&resolved.worker==otherRoles.worker)
            check(p.phoneStore.transaction { modelSettings.status("orchestrator").conflictIds.isEmpty() })
            p.sync();check(p.phone().roleModels==p.pc.loadForEdit().roleModels)
            trace.put(row("SC06","Synced"))
            traces.put(trace)
        }
        run {
            val store=PersonalStore(JdbcLedger(File(out,"migration.sqlite3")));val lib=LibrarySettings(store);val key=cipher(5)
            val saved=AppSettings().copy(pcHost="kept-host",roleModels=RoleModels(role("legacy-a"),role("legacy-c"),role("legacy-s")))
            val old=saved.toJson().apply {
                listOf("assistantName","wakePhrase","voice","autoSpeak","promptLibrary").forEach(::remove)
                put("pcProject","retired-path")
                val roles=getJSONObject("roleModels")
                for(name in listOf("assistant","orchestrator","worker")) roles.getJSONObject(name).apply {
                    remove("plugin");keys().asSequence().toList().forEach { getJSONObject(it).remove("model") }
                }
            }
            val oldCipher=key.seal(old.toString())
            val orchestrator=JSONObject().put("version",1).put("plugin","not-installed").put("models",JSONObject().put("not-installed","private-orchestrator-model"))
            val orchestratorCipher=key.seal(orchestrator.toString())
            store.transaction {
                setMeta("settings.device.v1",oldCipher);setMeta("settings.device.orchestrator-choices.v1",orchestratorCipher)
                val portable=preferences().portable.toMutableMap()
                for((name,profile) in listOf("assistant" to saved.roleModels.assistant,"orchestrator" to saved.roleModels.orchestrator,"worker" to saved.roleModels.worker)) {
                    portable["model.$name.profile"]=profile.plugin
                    for((id,api) in profile.apis)portable["model.$name.name.$id"]=api.model
                }
                setPreferences(preferences().copy(portable=portable))
            }
            val loaded=lib.load(key)
            check(loaded.pcHost=="kept-host"&&!loaded.toJson().has("pcProject"))
            check(loaded.roleModels.orchestrator.apis.getValue("not-installed").model=="private-orchestrator-model")
            check(loaded.roleModels.orchestrator.apis.getValue("not-installed").key=="legacy-c-key")
            check(store.transaction { meta("settings.device.v1") }==oldCipher)
            val changed=changed(loaded,"orchestrator",role("shared-replacement"))
            lib.save(key,changed,loaded)
            check(lib.load(key).roleModels.orchestrator==role("shared-replacement"))
            check(store.transaction { meta("settings.migration.device-models.v1") }==oldCipher)
            check(store.transaction { meta("settings.device.orchestrator-choices.v1") }==orchestratorCipher)
            check(!JSONObject(key.open(store.transaction { meta("settings.device.v1") }!!)).has("roleModels"))
            traces.put(JSONArray().put(row("SC07","Local")))
        }
        run {
            check(System.getenv("DEEPSEEK_API_KEY")=="shared-settings-environment-fixture")
            val store=PersonalStore(JdbcLedger(File(out,"environment.sqlite3")));val lib=LibrarySettings(store)
            val config=File(out,"environment-config")
            val desktop=DesktopSettings(config,lib)
            check(store.transaction { meta(PersonalModelSettings.RECORD) }==null)
            val original=desktop.load();check(original.apiKey=="shared-settings-environment-fixture")
            val plainUi=JSONObject(desktop.loadForUi())
            check(!plainUi.getJSONObject("roleModels").toString().contains("shared-settings-environment-fixture"))
            val uiEdit=SettingsEdit.read(form(plainUi,desktop.loadForEdit().copy(assistantName="unrelated edit")))
            val uiProposed=uiEdit.resolve(desktop.loadForEdit())
            val savedUi=JSONObject(desktop.save(uiProposed,desktop.loadForEdit(),uiEdit.context))
            check(!savedUi.getJSONObject("roleModels").toString().contains("shared-settings-environment-fixture"))
            check(store.transaction { meta(PersonalModelSettings.RECORD) }==null)
            val key=DesktopSettingsKey.locked(config.toPath()) { DesktopSettingsKey.read(it) }
            check(lib.load(key).apiKey.isEmpty())
            val edited=changed(desktop.loadForEdit(),"assistant",role("preserved-unknown"))
            desktop.save(edited,desktop.loadForEdit())
            val reopened=DesktopSettings(config,LibrarySettings(store))
            check(reopened.loadForEdit().roleModels.assistant==edited.roleModels.assistant)
            check(!store.transaction { modelSettings.read("assistant").toString() }.contains("shared-settings-environment-fixture"))
            traces.put(JSONArray().put(row("SC08","Local")))
        }
        run {
            val store=PersonalStore(JdbcLedger(File(out,"corrupt.sqlite3")));val lib=LibrarySettings(store);val key=cipher(8)
            val original=lib.load(key)
            lib.save(key,changed(original,"assistant",role("before-corruption")),original)
            val old=store.transaction { meta(PersonalModelSettings.RECORD) }!!
            val bad=old.dropLast(4)+"AAAA";store.transaction { setMeta(PersonalModelSettings.RECORD,bad) }
            fails { lib.load(key) }
            val trace=JSONArray().put(row("SC09","Unavailable"))
            fails { lib.save(key,original,original) }
            check(store.transaction { meta(PersonalModelSettings.RECORD) }==bad)
            trace.put(row("SC10","Unavailable"));traces.put(trace)
        }
        run {
            val store=PersonalStore(JdbcLedger(File(out,"adopt-on-commit.sqlite3")))
            val lib=LibrarySettings(store);val key=cipher(23)
            val original=lib.load(key)
            val uiOriginal=JSONObject(lib.loadForUi(key))
            val initialLibrary=store.libraryId
            val adopted=LibraryId.new()
            var observed=false
            val observer=store.observe {
                if(!observed) {
                    observed=true
                    store.transaction { adoptLibraryId(initialLibrary,adopted) }
                }
            }
            try {
                val receipt=lib.saveEdit(key,form(uiOriginal,changed(original,"assistant",role("committed-before-adopt"))))
                check(observed&&store.libraryId==adopted)
                rejected("library_changed",receipt)
                // The old-library commit existed, but never becomes a success snapshot for the adopted library.
                check(lib.load(key).roleModels.assistant==role("committed-before-adopt"))
                check(!JSONObject(receipt).has("settings"))
            } finally { observer.close() }
            traces.put(JSONArray().put(row("SC11","Switched")))
        }
        verifyDesktopSettingsMigration(File(out,"desktop-import").apply { mkdirs() })
        val report=File(reportRoot,"observed.json")
        report.writeText(JSONObject().put("actualEncryptedSync",true).put("traces",traces).toString(2))
        val process=ProcessBuilder("node",System.getProperty("reduction.sharedModelSettingsChecker"),report.path).inheritIO().start()
        check(process.waitFor()==0)
    }
}
