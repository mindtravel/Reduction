package com.mindtravel.reduction.platform.android.pc

import com.mindtravel.reduction.runtime.api.pc.PcProfile

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchAlgoNegoFailException
import com.jcraft.jsch.Session
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.io.installFrom
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Immutable verifier for a single SSH handshake. Unknown and changed keys fail closed. */
internal class PinnedHostKeyRepository(val expected: String) : HostKeyRepository {
    var mismatchType: String? = null
        private set

    override fun check(host: String?, key: ByteArray?): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        if (fingerprint(key) == expected) return HostKeyRepository.OK
        mismatchType = HostKey(host.orEmpty(), key).type
        return HostKeyRepository.CHANGED
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "Reduction"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()

    companion object {
        fun fingerprint(key: ByteArray): String = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
    }
}

/** Trust belongs to the exact host and port; an unscoped old pin cannot authenticate an endpoint. */
internal class HostPins(private val directory: File) {
    private val files = File(directory, "hosts")

    private fun file(profile: PcProfile): File {
        val host = profile.host.trim().removeSurrounding("[", "]").lowercase(Locale.ROOT).trimEnd('.')
        require(host.isNotEmpty() && host.none { it.isWhitespace() || it.isISOControl() } && profile.port in 1..65535) {
            "请填写有效的 SSH 主机和端口"
        }
        val identity = "[$host]:${profile.port}".toByteArray(Charsets.UTF_8)
        val name = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(identity))
        return File(files, name)
    }

    private fun normalize(raw: String): String {
        val input = raw.trim().removeSuffix("=")
        require(Regex("SHA256:[A-Za-z0-9+/]{43}").matches(input)) { "请输入可信来源提供的完整 SHA256 指纹" }
        val bytes = Base64.getDecoder().decode(input.removePrefix("SHA256:"))
        require(bytes.size == 32 && Base64.getEncoder().withoutPadding().encodeToString(bytes) == input.substring(7)) {
            "SSH 主机指纹格式无效"
        }
        return input
    }

    @Synchronized
    fun stored(profile: PcProfile): String? {
        val scoped = file(profile)
        return if (scoped.exists()) scoped.readText().trim() else null
    }

    fun expected(previous: String?, supplied: String?): String = (supplied ?: previous)?.let(::normalize)
        ?: error("尚未核对该 SSH 主机，请在电脑面板输入可信 SHA256 指纹并配对")

    /** Restores the pin an interrupted pairing started with; null removes a new pin. */
    @Synchronized
    fun restore(profile: PcProfile, key: String?) {
        val out = file(profile)
        if (key == null) {
            out.delete()
            return
        }
        val normalized = normalize(key)
        if (out.isFile && out.readText().trim() == normalized) return
        check(files.isDirectory || files.mkdirs()) { "无法创建 SSH 配对目录" }
        val tmp = File.createTempFile("host-", ".tmp", files)
        try {
            tmp.outputStream().use { stream -> stream.write(normalized.toByteArray(Charsets.US_ASCII)); stream.fd.sync() }
            out.installFrom(tmp)
        } finally { tmp.delete() }
    }

    @Synchronized
    fun recordVerified(profile: PcProfile, previous: String?, expected: String, key: ByteArray) {
        require(PinnedHostKeyRepository.fingerprint(key) == expected) { "服务器主机密钥与可信指纹不符" }
        val current = stored(profile)
        check(current == previous || current == expected) { "配对记录已变更，请重新核对" }
        val out = file(profile)
        if (out.isFile && current == expected) return
        check(files.isDirectory || files.mkdirs()) { "无法创建 SSH 配对目录" }
        val tmp = File.createTempFile("host-", ".tmp", files)
        try {
            tmp.outputStream().use { stream -> stream.write(expected.toByteArray(Charsets.US_ASCII)); stream.fd.sync() }
            out.installFrom(tmp)
        } finally { tmp.delete() }
    }
}

/** Establish and authenticate a session before promoting a newly supplied trust pin. */
internal fun verifySshSession(jsch: JSch, hostKeys: HostPins, profile: PcProfile, supplied: String?,
                              cancellation: CancelSignal? = null): Session {
    cancellation?.ensureActive()
    require(profile.user.isNotBlank()) { "请填写 SSH 用户" }
    val previous = hostKeys.stored(profile)
    val expected = hostKeys.expected(previous, supplied)
    var algorithms = JSch.getConfig("server_host_key").split(',')
    var mismatched = false
    while (algorithms.isNotEmpty()) {
        cancellation?.ensureActive()
        val verifier = PinnedHostKeyRepository(expected)
        jsch.hostKeyRepository = verifier
        val session = jsch.getSession(profile.user, profile.host, profile.port)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("server_host_key", algorithms.joinToString(","))
        session.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("ServerAliveInterval", "30")
        session.setConfig("ServerAliveCountMax", "3")
        val subscription = cancellation?.onCancel { session.disconnect() }
        try {
            cancellation?.ensureActive()
            session.connect(10_000)
            cancellation?.ensureActive()
            hostKeys.recordVerified(profile, previous, expected, Base64.getDecoder().decode(session.hostKey.key))
            return session
        } catch (error: Exception) {
            session.disconnect()
            cancellation?.ensureActive()
            if (mismatched && error is JSchAlgoNegoFailException) break
            val type = verifier.mismatchType ?: throw error
            mismatched = true
            // Servers may have several keys. Only try other algorithms already permitted by JSch.
            val remaining = algorithms.filterNot { it == type || (type == "ssh-rsa" && it.startsWith("rsa-sha2-")) }
            if (remaining.size == algorithms.size) break
            algorithms = remaining
        } finally {
            subscription?.close()
        }
    }
    throw ApiException("SSH 主机指纹不匹配，请通过独立可信渠道核对主机、端口与指纹")
}
