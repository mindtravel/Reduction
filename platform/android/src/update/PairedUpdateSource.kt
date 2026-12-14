package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.sync.ComputerGateway
import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.platform.android.sync.PhoneBackendSelection
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.pc.PcCommandFailed
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Reads manifests and update files from the paired computer's local service over SSH. */
class PairedUpdateSource private constructor(
    private val gateway: PcGateway,
    private val endpoint: PhoneBackendEndpoint,
    private val endpoints: PhoneBackendSelection?,
    private val profile: () -> PcProfile,
    private val pairing: () -> SealedPersonalExchange.Pairing?
) : UpdateSource {
    @Volatile private var signedFiles: Map<String, UpdateFile> = emptyMap()

    constructor(gateway: PcGateway, profile: () -> PcProfile, pairing: () -> SealedPersonalExchange.Pairing?) :
        this(gateway, PhoneBackendEndpoint.configured, null, profile, pairing)

    internal constructor(gateway: PcGateway, endpoint: PhoneBackendEndpoint, profile: () -> PcProfile,
                         pairing: () -> SealedPersonalExchange.Pairing? = { null }) :
        this(gateway, endpoint, null, profile, pairing)

    internal constructor(gateway: PcGateway, endpoints: PhoneBackendSelection, profile: () -> PcProfile,
                         pairing: () -> SealedPersonalExchange.Pairing? = { null }) :
        this(gateway, PhoneBackendEndpoint.configured, endpoints, profile, pairing)

    override fun available() = available(profile())

    private fun available(target: PcProfile): Boolean {
        if (target != ComputerGateway.PROFILE && (target.host.isBlank() || target.user.isBlank())) return false
        if (gateway.pairedHostKey(target) == null) return false
        return gateway.isConnectedTo(target) && pairing() != null
    }

    override fun fetch(): UpdateManifest? {
        val target = paired()
        val result = pinned(target) { key, route ->
            gateway.executePinned(target, key,
                route.updateManifestCommand(), byteArrayOf())
        }
        if (result.exitCode != 0) throw UpdateUnavailable("电脑更新服务不可用（退出码 ${result.exitCode}）")
        val split = result.stdout.lastIndexOf('\n')
        if (split < 0) throw ApiException("电脑更新清单响应格式错误")
        val code = result.stdout.substring(split + 1).trim().toIntOrNull()
            ?: throw ApiException("电脑更新清单响应格式错误")
        if (code == 404) return null
        if (code != 200) throw ApiException("更新检查失败（HTTP $code）")
        val body = result.stdout.substring(0, split)
        val key = pairing() ?: throw UpdateUnavailable("请先配对电脑")
        return try {
            UpdateManifest.decode(JSONObject(body), key).also { signedFiles = it.files }
        } catch (error: JSONException) {
            throw ApiException("电脑更新清单格式错误，无法读取版本信息", error)
        } catch (error: IllegalArgumentException) {
            throw ApiException("电脑更新清单签名或文件校验值无效", error)
        }
    }

    override fun downloadFile(
        name: String,
        expectedSha256: String,
        destination: File,
        onProgress: (Int) -> Unit,
        minBytes: Long
    ): File {
        if (name.isBlank() || !NAME.matches(name)) throw ApiException("下载地址为空")
        if (!SHA256.matches(expectedSha256)) throw ApiException("更新文件缺少有效的 SHA-256")
        val signed = signedFiles[name] ?: throw ApiException("更新文件不在已签名的清单中")
        require(signed.sha256 == expectedSha256.lowercase()) { "更新文件校验值与已签名的清单不符" }
        val target = paired()
        return synchronized(downloadLock) {
            val output = destination.absoluteFile
            output.parentFile?.mkdirs()
            val partial = File(output.parentFile, ".${output.name}.part")
            val digest = expectedSha256.lowercase()

            fun discard() {
                partial.delete()
            }

            fun finish(): File {
                if (partial.length() < minBytes || partial.length() != signed.size) throw ApiException("下载内容大小异常")
                if (!UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)) {
                    throw ApiException("更新文件 SHA-256 校验失败")
                }
                Files.move(partial.toPath(), output.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                onProgress(100)
                return destination
            }

            if (partial.isFile && partial.length() == signed.size &&
                UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)) {
                return@synchronized finish()
            }
            var offset = if (partial.isFile) partial.length() else 0L
            repeat(2) {
                val result = pinned(target) { key, route ->
                    gateway.receivePinned(target, key,
                        route.updateFileCommand(name, offset),
                        partial, append = offset > 0)
                }
                if (result.exitCode != 0) {
                    if (result.exitCode != 22) {
                        throw UpdateUnavailable("电脑更新服务不可用（退出码 ${result.exitCode}）")
                    }
                    discard()
                    if (offset == 0L) throw PcCommandFailed(result)
                    offset = 0L
                    return@repeat
                }
                if (UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)) {
                    return@synchronized finish()
                }
                // The computer ignored the range or its file changed: start over once from zero.
                discard()
                offset = 0
            }
            throw ApiException("更新文件 SHA-256 校验失败")
        }
    }

    private fun paired(): PcProfile {
        val target = profile()
        if (!available(target)) throw UpdateUnavailable("请先连接电脑")
        return target
    }

    private fun pinned(target: PcProfile, block: (String, PhoneBackendEndpoint) -> PcCommandResult): PcCommandResult {
        if (target != profile() || !gateway.isConnectedTo(target)) throw UpdateUnavailable("电脑连接已变化，请重试")
        val key = gateway.pairedHostKey(target) ?: throw UpdateUnavailable("请先连接电脑")
        return try {
            val selected = endpoints?.select(target, key)
            val result = block(key, selected?.endpoint ?: endpoint)
            if (target != profile() || !gateway.isConnectedTo(target) || gateway.pairedHostKey(target) != key ||
                (selected != null && endpoints?.current(selected) != true)) throw UpdateUnavailable("电脑连接或个人库已变化，请重试")
            if (result.exitCode != 0) {
                endpoints?.invalidate()
                if ((target.syncOnly || target == ComputerGateway.PROFILE) && result.exitCode != 22) throw UpdateUnavailable("更新中继不可用，请确认电脑和服务器已升级")
            }
            result
        } catch (error: PcTransportException) {
            endpoints?.invalidate()
            throw UpdateUnavailable(if (target.syncOnly || target == ComputerGateway.PROFILE) "更新中继连接中断，请重新连接电脑" else "电脑连接中断，请重试", error)
        }
    }

    private companion object {
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val SHA256 = Regex("[a-fA-F0-9]{64}")
        val downloadLock = Any()
    }
}
