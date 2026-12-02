package com.mindtravel.reduction.plugin.harness.legacy.core

import com.mindtravel.reduction.runtime.api.workflow.StaffExecutionReceipt
import com.mindtravel.reduction.runtime.api.workflow.StaffExecutorRoute
import com.mindtravel.reduction.runtime.api.workflow.StaffExecutor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentHarness.Companion.quote
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import org.json.JSONObject
import java.util.Base64
import java.util.Locale
import com.mindtravel.reduction.runtime.api.services.ArticleRenderer
import com.mindtravel.reduction.runtime.api.services.ArticleRenderOutput

/** Reads and stops existing shell runs on the original local or paired host. */
class SshStaffExecutor(
    private val gateway: PcGateway,
    private val profile: PcProfile,
    private val localScope: String? = null,
    private val launcherScript: () -> String
) : StaffExecutor, ArticleRenderer {
    private val hostKey by lazy { if (localScope == null && isConfigured) gateway.pairedHostKey(profile) else null }
    override val isConfigured get() = profile.host.isNotBlank() && profile.user.isNotBlank()
    override val route by lazy {
        if (localScope != null) StaffExecutorRoute.bind("local-shell", localScope, profile.user,
            System.getProperty("user.home").orEmpty(), System.getenv("WSL_DISTRO_NAME").orEmpty())
        else StaffExecutorRoute.bind("ssh", profile.host.lowercase(Locale.ROOT), profile.port.toString(),
            profile.user, hostKey.orEmpty())
    }

    override fun checkReady() {
        check(!gateway.requiresPairedHostKey || hostKey != null) { "执行主机尚未配对" }
    }

    private fun send(command: String, input: ByteArray): String {
        checkReady()
        val pin = hostKey
        return if (pin == null) gateway.send(profile, command, input)
            else gateway.sendToPinnedHost(profile, pin, command, input)
    }

    fun exec(command: String): String {
        checkReady()
        val pin = hostKey
        return if (pin == null) gateway.exec(profile, command)
            else gateway.sendToPinnedHost(profile, pin, command, byteArrayOf())
    }

    fun runScript(interpreter: String, script: String, vararg args: String, environment: String = ""): String {
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val command = "echo $encoded | base64 -d | $environment$interpreter " + args.joinToString(" ") { quote(it) }
        return exec(command)
    }

    fun runScript(interpreter: String, script: String, vararg args: String, input: ByteArray): String {
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val command = "f=\$(mktemp) && echo $encoded | base64 -d > \"\$f\" && " +
            "${interpreter.replace(" -s --", "")} \"\$f\" " + args.joinToString(" ") { quote(it) } + "; s=\$?; rm -f \"\$f\"; exit \$s"
        return send(command, input)
    }

    override fun render(script: String, filename: String, page: ByteArray): ArticleRenderOutput {
        val output = runScript("sh -s --", script, filename, input = page)
        return ArticleRenderOutput(output, StaffExecutionReceipt.parse("STATE done 0\n$output").images)
    }

    override fun projectWorkspace(script: String, request: JSONObject): String =
        runScript("python3 -I", script, input = request.toString().toByteArray(Charsets.UTF_8))

    override fun progress(folder: String, id: String): StaffExecutionReceipt.Progress = StaffExecutionReceipt.parse(launcher("status", folder, id))

    override fun stop(folder: String, id: String): Boolean {
        val reply = launcher("stop", folder, id).trim()
        check(reply in listOf("ALREADY_ENDED", "STOPPED")) { reply.ifBlank { "执行器尚未确认停止" } }
        return reply == "STOPPED"
    }

    override fun changes(folder: String): String = launcher("changes", folder)

    private fun launcher(vararg args: String) = runScript("sh -s --", launcherScript(), *args)
}
