package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.pc.PcCommandFailed
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class UpdateSignatureException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Reads a signed manifest and its files from the paired computer. The transport underneath is
 * direct or relay; both return the same `{manifest, signature}` envelope and the same files.
 */
class PairedUpdateSource(
    private val gateway: PcGateway,
    private val profile: () -> PcProfile,
    private val signingKey: () -> ByteArray? = { null }
) : UpdateSource {
    override fun available(): Boolean {
        val target = profile()
        if (target.host.isBlank() || target.user.isBlank()) return false
        if (gateway.pairedHostKey(target) == null) return false
        return gateway.isConnectedTo(target)
    }

    override fun fetch(): UpdateManifest? {
        val target = paired()
        val result = pinned(target) { key ->
            gateway.executePinned(target, key,
                PhoneBackendEndpoint.configured.updateManifestCommand(), byteArrayOf())
        }
        if (result.exitCode != 0) throw UpdateUnavailable("电脑更新服务不可用（退出码 ${result.exitCode}）")
        val split = result.stdout.lastIndexOf('\n')
        if (split < 0) throw ApiException("电脑更新清单响应格式错误")
        val code = result.stdout.substring(split + 1).trim().toIntOrNull()
            ?: throw ApiException("电脑更新清单响应格式错误")
        if (code == 404) return null
        if (code != 200) throw ApiException("更新检查失败（HTTP $code）")
        val body = result.stdout.substring(0, split)
        val envelope = try {
            JSONObject(body)
        } catch (error: JSONException) {
            throw ApiException("电脑更新清单格式错误，无法读取版本信息", error)
        }
        val signature = envelope.opt("signature") as? String
            ?: throw UpdateSignatureException("更新清单缺少签名，已丢弃")
        val manifest = envelope.optJSONObject("manifest")
            ?: throw UpdateSignatureException("更新清单格式错误，已丢弃")
        val key = signingKey() ?: throw UpdateUnavailable("请先连接电脑")
        if (!UpdateManifestSignature.verify(key, manifest, signature)) {
            throw UpdateSignatureException("更新清单签名无效，已丢弃")
        }
        return try {
            UpdateManifest.decode(manifest)
        } catch (error: JSONException) {
            throw ApiException("电脑更新清单格式错误，无法读取版本信息", error)
        } catch (error: IllegalArgumentException) {
            throw ApiException("电脑更新清单中的版本、文件名或校验值无效", error)
        }
    }

    override fun downloadFile(
        name: String,
        expectedSha256: String,
        destination: File,
        onProgress: (Int) -> Unit,
        minBytes: Long,
        expectedSize: Long?
    ): File {
        if (name.isBlank() || !NAME.matches(name)) throw ApiException("下载地址为空")
        if (!SHA256.matches(expectedSha256)) throw ApiException("更新文件缺少有效的 SHA-256")
        val target = paired()
        return synchronized(downloadLock) {
            val output = destination.absoluteFile
            output.parentFile?.mkdirs()
            val partial = File(output.parentFile, ".${output.name}.part")
            val digest = expectedSha256.lowercase()

            fun reportProgress() {
                if (expectedSize != null && expectedSize > 0) {
                    val percent = (partial.length() * 100 / expectedSize).toInt().coerceIn(0, 99)
                    onProgress(percent)
                }
            }

            fun matches(): Boolean = partial.isFile &&
                (expectedSize == null || partial.length() == expectedSize) &&
                UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)

            fun finish(): File {
                if (partial.length() < minBytes) throw ApiException("下载内容大小异常")
                if (expectedSize != null && partial.length() != expectedSize) {
                    throw ApiException("下载内容大小异常")
                }
                if (!UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)) {
                    throw ApiException("更新文件 SHA-256 校验失败")
                }
                Files.move(partial.toPath(), output.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                onProgress(100)
                return destination
            }

            repeat(2) { attempt ->
                if (matches()) return@synchronized finish()
                if (partial.isFile && expectedSize != null && partial.length() > expectedSize) partial.delete()
                var offset = if (partial.isFile) partial.length() else 0L
                if (offset > 0 && expectedSize == null) {
                    // Without a stated size the only safe resume is a fully matching file.
                    partial.delete()
                    offset = 0
                }
                try {
                    while (expectedSize == null || offset < expectedSize) {
                        val key = gateway.pairedHostKey(target) ?: throw UpdateUnavailable("请先连接电脑")
                        if (!gateway.isConnectedTo(target)) throw UpdateUnavailable("电脑连接已断开")
                        val result = pinned(target) {
                            gateway.receivePinned(target, key,
                                PhoneBackendEndpoint.configured.updateFileCommand(name, offset),
                                partial, append = offset > 0)
                        }
                        if (result.exitCode != 0) {
                            if (result.exitCode != 22) {
                                throw UpdateUnavailable("电脑更新服务不可用（退出码 ${result.exitCode}）")
                            }
                            partial.delete()
                            offset = 0L
                            if (attempt == 1) throw PcCommandFailed(result)
                            return@repeat
                        }
                        reportProgress()
                        if (expectedSize == null) break
                        if (partial.length() > expectedSize) {
                            partial.delete()
                            offset = 0L
                            return@repeat
                        }
                        if (partial.length() == expectedSize) break
                        if (partial.length() <= offset) {
                            partial.delete()
                            offset = 0L
                            return@repeat
                        }
                        offset = partial.length()
                    }
                    if (matches()) return@synchronized finish()
                    partial.delete()
                } catch (error: UpdateUnavailable) {
                    throw error
                } catch (error: PcTransportException) {
                    throw UpdateUnavailable(error.message ?: "电脑连接不可用", error)
                } catch (error: Exception) {
                    throw error
                }
            }
            throw ApiException("更新文件 SHA-256 校验失败")
        }
    }

    private fun paired(): PcProfile {
        if (!available()) throw UpdateUnavailable("请先连接电脑")
        return profile()
    }

    private fun <T> pinned(target: PcProfile, block: (String) -> T): T {
        val key = gateway.pairedHostKey(target) ?: throw UpdateUnavailable("请先连接电脑")
        return try {
            block(key)
        } catch (error: PcTransportException) {
            throw UpdateUnavailable(error.message ?: "电脑连接不可用", error)
        }
    }

    private companion object {
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val SHA256 = Regex("[a-fA-F0-9]{64}")
        val downloadLock = Any()
    }
}
