package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.runtime.api.ApiException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import okio.ByteString.Companion.encodeUtf8
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

class UpdateClient(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    private val transport = client.newBuilder().followRedirects(false).build()

    private fun https(url: HttpUrl?): HttpUrl {
        if (url == null || !url.isHttps) throw ApiException("更新地址必须使用 HTTPS")
        return url
    }

    private fun get(initial: HttpUrl, headers: (Request.Builder, HttpUrl) -> Unit = { _, _ -> }): Response {
        var url = https(initial)
        repeat(21) {
            val request = Request.Builder().url(url)
            headers(request, url)
            val response = transport.newCall(request.build()).execute()
            if (!response.isRedirect) return response
            response.use {
                val location = it.header("Location") ?: throw ApiException("更新重定向缺少地址")
                url = https(url.resolve(location))
            }
        }
        throw ApiException("更新重定向次数过多")
    }

    fun fetch(url: String): UpdateManifest {
        get(https(url.toHttpUrlOrNull())).use { response ->
            if (!response.isSuccessful) throw ApiException("更新检查失败（HTTP ${response.code}）")
            val body = response.body?.string().orEmpty()
            try {
                return UpdateManifest.decode(JSONObject(body))
            } catch (e: JSONException) {
                throw ApiException("服务器更新清单格式错误，无法读取版本信息", e)
            } catch (e: IllegalArgumentException) {
                throw ApiException("服务器更新清单中的版本、文件名或校验值无效", e)
            }
        }
    }

    fun download(
        manifestUrl: String,
        manifest: UpdateManifest,
        destination: File,
        onProgress: (Int) -> Unit = {}
    ): File = downloadFile(
        manifestUrl = manifestUrl,
        relativePath = manifest.apk,
        expectedSha256 = manifest.sha256,
        destination = destination,
        onProgress = onProgress,
        minBytes = 100_000
    )

    fun downloadFile(
        manifestUrl: String,
        relativePath: String,
        expectedSha256: String,
        destination: File,
        onProgress: (Int) -> Unit = {},
        minBytes: Long = 1
    ): File {
        val base = https(manifestUrl.toHttpUrlOrNull())
        if (relativePath.isBlank()) throw ApiException("下载地址为空")
        val url = https(base.resolve(relativePath))
        if (!SHA256.matches(expectedSha256)) throw ApiException("更新文件缺少有效的 SHA-256")
        return synchronized(downloadLock) {
            val target = destination.absoluteFile
            target.parentFile?.mkdirs()
            val partial = File(target.parentFile, ".${target.name}.part")
            val metadata = File(target.parentFile, ".${target.name}.resume")
            val staging = File(target.parentFile, ".${target.name}.resume.tmp")
            val digest = expectedSha256.lowercase()
            val source = url.key()

            fun discard() {
                metadata.delete()
                partial.delete()
                staging.delete()
            }

            fun saved(): Resume? {
                val offset = partial.length()
                if (!partial.isFile || offset <= 0 || metadata.length() !in 1L..4096L) return null
                return try {
                    val row = JSONObject(metadata.readText())
                    if (row.getString("sha256") != digest || row.getString("source") != source) return null
                    val tag = strongTag(row.getString("etag")) ?: return null
                    val effective = row.getString("effective")
                    val total = row.getLong("total")
                    if (!SHA256.matches(effective) || total < minBytes || offset > total) return null
                    Resume(effective, tag, total, offset)
                } catch (_: JSONException) {
                    null
                } catch (_: IOException) {
                    null
                }
            }

            fun finish(): File {
                if (partial.length() < minBytes) throw ApiException("下载内容大小异常")
                if (!UpdateInstaller.sha256(partial).equals(digest, ignoreCase = true)) {
                    throw ApiException("更新文件 SHA-256 校验失败")
                }
                Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                metadata.delete()
                staging.delete()
                onProgress(100)
                return destination
            }

            try {
                val cached = saved()
                var next = cached
                if (cached == null) discard()
                if (cached != null && cached.offset == cached.total) {
                    if (UpdateInstaller.sha256(partial) == digest) return@synchronized finish()
                    discard()
                    next = null
                }
                repeat(2) {
                    val checkpoint = next
                    val completed = get(url) { request, requested ->
                        request.header("Accept-Encoding", "identity")
                        if (checkpoint != null && checkpoint.effective == requested.key()) {
                            request.header("Range", "bytes=${checkpoint.offset}-")
                            request.header("If-Range", checkpoint.etag)
                        }
                    }.use { response ->
                        val encoding = response.header("Content-Encoding")
                        if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
                            throw ApiException("更新服务器返回了不支持的内容编码")
                        }
                        if (checkpoint != null && (response.code == 416 ||
                            response.code == 206 && !matchesRange(response, checkpoint))) return@use false
                        if (response.code == 408 || response.code == 429 || response.code in 500..599) {
                            throw IOException("下载暂时失败（HTTP ${response.code}）")
                        }
                        if (response.code != 200 && (response.code != 206 || checkpoint == null)) {
                            throw ApiException("下载失败（HTTP ${response.code}）")
                        }
                        val body = response.body ?: throw ApiException("下载内容为空")
                        val append = response.code == 206
                        val total = if (append) requireNotNull(checkpoint).total else body.contentLength()
                        var copied = if (append) requireNotNull(checkpoint).offset else 0L
                        if (!append) discard()
                        FileOutputStream(partial, append).use { output ->
                            if (!append) {
                                val tag = strongTag(response.headers.values("ETag").singleOrNull())
                                if (tag != null && total >= minBytes) {
                                    staging.writeText(JSONObject()
                                        .put("sha256", digest).put("source", source)
                                        .put("effective", response.request.url.key())
                                        .put("etag", tag).put("total", total).toString())
                                    Files.move(staging.toPath(), metadata.toPath(),
                                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                }
                            }
                            if (copied > 0) onProgress(progress(copied, total))
                            body.byteStream().use { input ->
                                val buffer = ByteArray(32 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    copied += count
                                    if (total >= 0 && copied > total) throw ApiException("下载内容长度异常")
                                    output.write(buffer, 0, count)
                                    if (total > 0) onProgress(progress(copied, total))
                                }
                            }
                            output.fd.sync()
                        }
                        if (total >= 0 && copied != total) throw IOException("更新下载中断")
                        true
                    }
                    if (completed) return@synchronized finish()
                    discard()
                    next = null
                }
                throw ApiException("服务器返回了不一致的下载区段")
            } catch (failure: IOException) {
                staging.delete()
                if (saved() == null) discard()
                throw failure
            } catch (failure: Exception) {
                discard()
                throw failure
            }
        }
    }

    private data class Resume(val effective: String, val etag: String, val total: Long, val offset: Long)

    private fun matchesRange(response: Response, resume: Resume): Boolean {
        if (response.request.url.key() != resume.effective ||
            response.headers.values("ETag").singleOrNull() != resume.etag) return false
        val range = response.headers.values("Content-Range").singleOrNull() ?: return false
        if (range != "bytes ${resume.offset}-${resume.total - 1}/${resume.total}") return false
        val size = response.body?.contentLength() ?: return false
        return size == -1L || size == resume.total - resume.offset
    }

    private fun HttpUrl.key(): String = toString().encodeUtf8().sha256().hex()

    private fun strongTag(value: String?): String? = value?.takeIf {
        it.length in 2..512 && it.first() == '"' && it.last() == '"' &&
            it.substring(1, it.length - 1).all { char -> char == '!' || char in '#'..'~' }
    }

    private fun progress(copied: Long, total: Long): Int =
        (copied.toDouble() * 100 / total).toInt().coerceAtMost(99)

    private companion object {
        val SHA256 = Regex("[a-fA-F0-9]{64}")
        val downloadLock = Any()
    }
}
