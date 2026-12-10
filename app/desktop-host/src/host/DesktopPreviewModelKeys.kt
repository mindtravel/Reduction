package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.main
import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Applies the preview's saved model keys to a new preview snapshot before the host opens it. */
object DesktopPreviewModelKeys {
    private fun checkedProfile(raw: String): Path {
        val root = Path.of(requireNotNull(System.getenv("LOCALAPPDATA")), "ReductionDevPreview").toRealPath()
        val path = Path.of(raw).toAbsolutePath().normalize()
        require(Files.isSameFile(root, path.parent) && path.toRealPath().parent == root &&
            Files.isDirectory(path, NOFOLLOW_LINKS)) { "Expected a dedicated preview profile" }
        val receipt = JSONObject(Files.readString(path.resolve("preview-profile.json")))
        require(receipt.getString("status") == "ready" && receipt.getString("profile") == path.fileName.toString())
        for (name in listOf("config", "data", "data/$PERSONAL_LIBRARY_FILE", "config/settings-key.v1")) {
            val child = path.resolve(name)
            require(!Files.isSymbolicLink(child) && child.toRealPath().startsWith(path.toRealPath()))
        }
        return path
    }

    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2)
        val previous = checkedProfile(args[0])
        val fresh = checkedProfile(args[1])
        require(!Files.isSameFile(previous, fresh))
        require(!Files.isSameFile(previous.resolve("data/$PERSONAL_LIBRARY_FILE"),fresh.resolve("data/$PERSONAL_LIBRARY_FILE")))
        fun settings(path: Path) = DesktopSettings.openExisting(path.resolve("config").toFile(), path.resolve("data").toFile())
        val preview = settings(previous).loadForEdit().roleModels
        val dest = settings(fresh)
        val original = dest.loadForEdit()
        val provider = checkNotNull(ModelPlugins.provider("deepseek")) { "模型插件目录缺少 deepseek 声明" }
        fun endpoint(api: ModelApi) = api.baseUrl.trimEnd('/').ifEmpty { provider.defaultBaseUrl }
        fun official(base: String) = base in provider.officialBaseUrls
        val assistant = preview.assistant.apis["deepseek"]
        fun replace(profile: RoleModelProfile, prior: RoleModelProfile): RoleModelProfile {
            val api = profile.apis["deepseek"] ?: return profile
            val base = endpoint(api)
            val old = prior.apis["deepseek"]
            val replacement = when {
                official(base) -> assistant?.takeIf { official(endpoint(it)) }?.key.orEmpty()
                old != null && endpoint(old) == base -> old.key
                else -> ""
            }
            return profile.copy(apis = profile.apis + ("deepseek" to api.copy(key = replacement)))
        }
        val source = original.roleModels
        val roles = RoleModels(replace(source.assistant, preview.assistant), replace(source.orchestrator, preview.orchestrator),
            replace(source.worker, preview.worker))
        dest.save(original.copy(roleModels = roles), original)
        check(settings(fresh).loadForEdit().roleModels == roles) { "Preview model settings did not persist" }
        println("Preview model settings verified")
    }
}
